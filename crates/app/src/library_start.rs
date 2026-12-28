//! Starting with a saved account: hold an early Play press until YouTube Music
//! accepts the session, and load a large library after that, not before.
use super::*;
use tide_provider::{LibraryRest, Request, Response};

/// The playlists still missing after a `LibraryStart` reply.
#[derive(Default)]
pub(super) struct Rest {
    next: Option<LibraryRest>,
    failed: bool,
    job: Option<Job>,
}
struct Job {
    rx: mpsc::Receiver<LibraryResult>,
    cancel: Arc<AtomicBool>,
    worker: std::thread::JoinHandle<()>,
}
impl Rest {
    pub fn loading(&self) -> bool {
        self.next.is_some() || self.job.is_some()
    }
    /// Forget the missing pages, for example because the account changed.
    pub fn stop(&mut self) -> Option<std::thread::JoinHandle<()>> {
        self.next = None;
        self.failed = false;
        self.job.take().map(|job| {
            job.cancel.store(true, Ordering::Release);
            job.worker
        })
    }
    pub fn continue_from(&mut self, next: Option<LibraryRest>) {
        self.stop();
        self.next = next;
    }
}

/// Only an unverified account needs the quick answer. A later refresh replaces
/// the whole list at once.
pub(super) fn request(s: &State) -> Request {
    if s.account_verified {
        Request::Library
    } else {
        Request::LibraryStart
    }
}

fn verifying(s: &State) -> bool {
    s.library_worker.is_some()
        && s.pending_saved_connection.is_none()
        && !s.library_cancel.load(Ordering::Acquire)
        && matches!(s.library_action, LibraryAction::Replace)
        && matches!(
            s.library_request,
            Some(Request::Library | Request::LibraryStart)
        )
}

/// Remember this press if the account check it needs is still running. It never
/// replaces a song that is playing or being restored.
pub(super) fn hold_play(s: &mut State, u: &AppWindow, source: &str, position: f64) -> bool {
    if !verifying(s) || s.active_playback || s.connection_resume.is_some() || s.engine.is_none() {
        return false;
    }
    s.waiting_play = Some(source.to_owned());
    s.command_error = None;
    if position == 0.0 {
        s.settings.playback_bookmark = None;
    }
    refresh(u, s);
    u.set_status_text("Connecting to YouTube Music…".into());
    u.set_playback_hint("Connecting to YouTube Music…".into());
    u.set_position(position as f32);
    u.set_duration(0.0);
    u.set_paused(false);
    save(&s.settings);
    true
}

/// Give up a held press. Returns whether there was one.
pub(super) fn drop_play(s: &mut State, u: &AppWindow) -> bool {
    if s.waiting_play.take().is_none() {
        return false;
    }
    let duration = s
        .settings
        .queue
        .current
        .and_then(|index| s.settings.queue.tracks.get(index))
        .and_then(|track| track.duration_seconds)
        .unwrap_or_default();
    u.set_paused(true);
    u.set_position(saved_position(&s.settings).unwrap_or_default() as f32);
    u.set_duration(duration as f32);
    u.set_playback_hint("".into());
    u.set_status_text("Ready".into());
    true
}

/// Start the held song now that the account is verified.
pub(super) fn play_held(s: &mut State, u: &AppWindow) {
    let Some(source) = s.waiting_play.clone() else {
        return;
    };
    drop_play(s, u);
    let current = s
        .settings
        .queue
        .current
        .and_then(|index| s.settings.queue.tracks.get(index));
    if current.is_some_and(|track| track.source == source) {
        let position = saved_position(&s.settings).unwrap_or_default();
        play_at(s, u, position);
    }
}

pub(super) fn report_unverified(s: &mut State, u: &AppWindow) {
    s.account_error = true;
    u.set_error_is_account(true);
    report_error(
        s,
        u,
        "Open Account settings to verify or reconnect YouTube Music".into(),
    );
}

/// Load the missing playlists once nothing more important is being fetched.
pub(super) fn tick(s: &mut State, u: &AppWindow) {
    if let Some(job) = &s.library_rest.job {
        let result = match job.rx.try_recv() {
            Ok(result) => result,
            Err(mpsc::TryRecvError::Empty) => return,
            Err(mpsc::TryRecvError::Disconnected) => Err(String::new()),
        };
        if let Some(worker) = s.library_rest.stop() {
            let _ = worker.join();
        }
        receive(s, u, result);
        return;
    }
    if s.library_worker.is_some() || s.pending_saved_connection.is_some() || !s.account_verified {
        return;
    }
    let (Some(provider), Some(next)) = (s.provider.clone(), s.library_rest.next.take()) else {
        return;
    };
    let cancel = Arc::new(AtomicBool::new(false));
    let (tx, rx) = mpsc::sync_channel(1);
    let stop = cancel.clone();
    let worker = std::thread::spawn(move || {
        let _ = tx.try_send(provider.execute(Request::LibraryMore(next), stop));
    });
    s.library_rest.job = Some(Job { rx, cancel, worker });
}

fn receive(s: &mut State, u: &AppWindow, result: LibraryResult) {
    let saved = s
        .provider
        .as_ref()
        .and_then(|provider| provider.saved_connection().ok())
        .flatten();
    if s.pending_saved_connection.is_some() || saved.is_none() || saved != s.saved_connection {
        return; // The connection monitor adopts the newer account.
    }
    match result {
        Ok(Response::Playlists {
            playlists,
            truncated,
        }) => {
            if let (Some(provider), Some(lease), Some(connection)) =
                (&s.provider, &s.cookie_lease, &s.saved_connection)
            {
                // The next library request retries a lease that is busy now.
                let _ = provider.refresh_cookie_lease_for_connection(lease, connection);
            }
            let shown = std::mem::take(&mut s.library_playlists);
            s.library_playlists = append(shown, playlists);
            refresh_library_models(s, u);
            if s.library_worker.is_none() {
                u.set_account_status(library_status(truncated, false).into());
            }
        }
        Ok(Response::Error { code }) if code == "session" => require_reconnect(s, u),
        _ => {
            let message = "Couldn't load all your playlists. Retry to load the rest.";
            s.library_rest.failed = true;
            u.set_account_status(message.into());
            if u.get_error_message().is_empty() {
                s.library_retry = Some((Request::Library, None));
                u.set_error_is_account(false);
                u.set_error_retryable(true);
                u.set_error_message(message.into());
            }
        }
    }
    update_savable(s, u);
    show_note(s, u);
}

/// Say on the Library page that its playlists are not all there.
pub(super) fn show_note(s: &State, u: &AppWindow) {
    if s.library_browse.section.is_some() || u.get_library_section() != 0 {
        u.set_library_note("".into());
        return;
    }
    u.set_library_note(
        if s.library_rest.loading() {
            "Loading the rest of your playlists…"
        } else if s.library_rest.failed {
            "Some playlists didn’t load. Refresh to load them all."
        } else {
            ""
        }
        .into(),
    );
}

/// Playlists the listener created or saved meanwhile are already shown.
fn append(
    mut shown: Vec<tide_provider::Playlist>,
    more: Vec<tide_provider::Playlist>,
) -> Vec<tide_provider::Playlist> {
    let known: std::collections::HashSet<_> = shown.iter().map(|p| p.id.clone()).collect();
    shown.extend(more.into_iter().filter(|p| !known.contains(&p.id)));
    shown.truncate(tide_core::MAX_LIBRARY_ITEMS);
    order_library(shown)
}

pub(super) fn library_status(truncated: bool, more: bool) -> &'static str {
    if more {
        "Signed-in account verified · loading the rest of your playlists"
    } else if truncated {
        "Signed-in account verified · showing the first 1,000 playlists"
    } else {
        "Signed-in account verified · playlists refreshed"
    }
}

/// Playlists already in the library (own or saved) need no Save button. Until
/// the whole library is known, Tide cannot tell.
pub(super) fn update_savable(s: &State, u: &AppWindow) {
    u.set_detail_savable(s.detail_save_target.as_ref().is_some_and(|id| {
        !s.library_rest.loading() && !s.library_playlists.iter().any(|p| &p.id == id)
    }));
}

/// Checks held presses against the real window, player and queue code.
pub(super) fn smoke(state: &RefCell<State>, u: &AppWindow) {
    let source = state.borrow().settings.queue.tracks[0].source.clone();
    let generation = state.borrow().generation;
    let verified = state.borrow().account_verified;
    let (status, account) = (u.get_status_text(), u.get_account_status());
    assert!(
        !hold_play(&mut state.borrow_mut(), u, &source, 0.0),
        "a press was held without an account check in flight"
    );
    let press = || {
        let s = &mut *state.borrow_mut();
        u.set_error_message("".into());
        s.library_worker = Some(std::thread::spawn(|| {}));
        s.library_action = LibraryAction::Replace;
        s.library_request = Some(Request::LibraryStart);
        s.library_cancel.store(false, Ordering::Release);
        assert!(hold_play(s, u, &source, 0.0));
        assert!(!u.get_paused() && u.get_error_message().is_empty());
        assert!(u.get_playback_hint().starts_with("Connecting"));
    };
    let gone = |why: &str| {
        let s = state.borrow();
        assert!(s.waiting_play.is_none(), "{why} kept a held press");
        assert!(u.get_paused() && u.get_playback_hint().is_empty(), "{why}");
        assert!(s.generation == generation && !s.active_playback, "{why}");
    };
    // The same path as media keys and global shortcuts.
    for (action, why) in [(1, "Pause key"), (2, "Play/Pause key"), (5, "Stop key")] {
        press();
        u.invoke_media_command(action, 0.0);
        gone(why);
    }
    press();
    u.invoke_toggle_repeat();
    u.invoke_toggle_repeat();
    assert!(state.borrow().waiting_play.is_some(), "Repeat dropped it");
    advance_playback_intent(&mut state.borrow_mut(), u);
    gone("a queue change");
    press();
    library_failure(&mut state.borrow_mut(), u, false);
    gone("a failed check");
    assert!(u.get_error_message().starts_with("Open Account settings"));
    press();
    library_failure(&mut state.borrow_mut(), u, true);
    gone("a rejected session");
    assert!(u.get_error_message().starts_with("Reconnect"));
    // Another song took the held one's place without a transport command.
    press();
    state.borrow_mut().waiting_play = Some("another song".into());
    play_held(&mut state.borrow_mut(), u);
    gone("a different current song");
    let s = &mut *state.borrow_mut();
    s.library_worker.take();
    s.library_request = None;
    s.account_error = false;
    s.command_error = None;
    s.account_verified = verified;
    u.set_account_verified(verified);
    u.set_account_status(account);
    u.set_status_text(status);
    u.set_error_is_account(false);
    u.set_error_message("".into());
}

#[cfg(test)]
mod tests {
    use super::*;

    fn playlist(id: &str, owned: bool) -> tide_provider::Playlist {
        serde_json::from_value(serde_json::json!({
            "id": id, "title": id, "subtitle": "", "artwork_url": null, "owned": owned
        }))
        .unwrap()
    }

    #[test]
    fn later_pages_join_the_library_once_and_keep_its_order() {
        let shown = vec![playlist("PLnew", true), playlist("PLsaved", false)];
        let more = vec![playlist("PLsaved", false), playlist("PLown", true)];
        let ids: Vec<_> = append(shown, more).into_iter().map(|p| p.id).collect();
        assert_eq!(ids, ["PLnew", "PLown", "PLsaved"]);
        let many = (0..1500).map(|i| playlist(&format!("PL{i}"), false));
        assert_eq!(
            append(Vec::new(), many.collect()).len(),
            tide_core::MAX_LIBRARY_ITEMS
        );
    }

    #[test]
    fn stopping_forgets_missing_pages_and_cancels_their_request() {
        let next: LibraryRest =
            serde_json::from_value(serde_json::json!({"token":"t","loaded":25})).unwrap();
        let mut rest = Rest::default();
        assert!(!rest.loading());
        rest.continue_from(Some(next));
        assert!(rest.loading());
        let cancel = Arc::new(AtomicBool::new(false));
        let (_tx, rx) = mpsc::sync_channel(1);
        rest.job = Some(Job {
            rx,
            cancel: cancel.clone(),
            worker: std::thread::spawn(|| {}),
        });
        rest.stop().unwrap().join().unwrap();
        assert!(!rest.loading() && cancel.load(Ordering::Acquire));
    }
}
