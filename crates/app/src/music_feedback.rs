//! Collection operations are independent of browsing and playback workers.
use super::*;
use sha2::{Digest, Sha256};
use std::collections::VecDeque;
use tide_provider::{FeedbackOperation, FeedbackRequest, PlaylistDetails, Rating, SavedConnection};

const MAX_DISLIKED: usize = 512;

#[derive(Default, Serialize, Deserialize)]
#[serde(transparent)]
pub(super) struct SavedDislikes(Option<(String, VecDeque<String>)>);

fn dislike_profile(connection: &SavedConnection) -> Option<String> {
    let revision = connection.revision.as_deref()?;
    let mut hash = Sha256::new();
    hash.update(connection.account_index.to_be_bytes());
    hash.update((revision.len() as u64).to_be_bytes());
    hash.update(revision.as_bytes());
    hash.update([u8::from(connection.page_id.is_some())]);
    if let Some(page) = &connection.page_id {
        hash.update(page.as_bytes());
    }
    Some(format!("{:x}", hash.finalize()))
}

impl SavedDislikes {
    pub(super) fn sanitize(&mut self) {
        let Some((key, videos)) = &mut self.0 else {
            return;
        };
        if key.len() != 64 || !key.bytes().all(|b| b.is_ascii_hexdigit()) {
            self.0 = None;
            return;
        }
        videos.retain(|id| {
            id.len() == 11
                && id
                    .bytes()
                    .all(|b| b.is_ascii_alphanumeric() || b == b'-' || b == b'_')
        });
        while videos.len() > MAX_DISLIKED {
            videos.pop_front();
        }
    }

    fn for_connection(&self, connection: Option<&SavedConnection>) -> VecDeque<String> {
        let Some((key, videos)) = &self.0 else {
            return VecDeque::new();
        };
        if connection.and_then(dislike_profile).as_ref() == Some(key) {
            videos.clone()
        } else {
            VecDeque::new()
        }
    }

    fn store(&mut self, connection: &SavedConnection, videos: &VecDeque<String>) -> bool {
        let Some(key) = dislike_profile(connection) else {
            return false;
        };
        self.0 = (!videos.is_empty()).then(|| (key, videos.clone()));
        true
    }
}

struct Work {
    handle: std::thread::JoinHandle<()>,
    cancel: Arc<AtomicBool>,
    receiver: mpsc::Receiver<LibraryResult>,
    request: FeedbackRequest,
    expected: SavedConnection,
    detail_revision: u64,
    label: String,
}
struct Picker {
    video: String,
    expected: SavedConnection,
    choices: Vec<tide_provider::Playlist>,
    refreshing: bool,
    /// The user asked to create a playlist from this picker; once YouTube
    /// Music confirms it, the song is saved there.
    create_then_add: bool,
    /// A choice made while a background account sync was running.
    pending: Option<usize>,
}
pub struct Music {
    worker: Option<Work>,
    identity: Option<SavedConnection>,
    listening: history_feedback::Listening,
    synthetic: bool,
    current_video: Option<String>,
    disliked: VecDeque<String>,
    inspected: bool,
    notice_until: Option<Instant>,
    playlist: Option<PlaylistDetails>,
    detail_revision: u64,
    picker: Option<Picker>,
    /// The rating to restore if the user presses Undo on the confirmation,
    /// and the one recorded when the request was sent.
    undo: Option<(String, Rating)>,
    undo_candidate: Option<(String, Rating)>,
}
impl Music {
    pub fn new(synthetic: bool) -> Self {
        Self {
            worker: None,
            identity: None,
            listening: Default::default(),
            synthetic,
            current_video: None,
            disliked: Default::default(),
            inspected: false,
            notice_until: None,
            playlist: None,
            detail_revision: 0,
            picker: None,
            undo: None,
            undo_candidate: None,
        }
    }
    pub fn skips(&self, source: &str, identity: Option<&SavedConnection>) -> bool {
        !self.disliked.is_empty()
            && self.identity.as_ref() == identity
            && source_video_id(source).is_some_and(|id| self.disliked.contains(&id))
    }
    pub fn shutdown(&mut self) {
        if let Some(work) = self.worker.take() {
            work.cancel.store(true, Ordering::Release);
            let _ = work.handle.join();
        }
    }
}
impl Drop for Music {
    fn drop(&mut self) {
        self.shutdown();
    }
}

/// Work Tide starts on its own during playback. It must not lock the user out
/// of collection actions; their choice waits for it instead.
fn background(request: &FeedbackRequest) -> bool {
    matches!(
        request,
        FeedbackRequest::Rating { .. } | FeedbackRequest::History { .. }
    )
}

/// Whether a user-started account action is running.
fn user_busy(s: &State) -> bool {
    s.music_feedback
        .worker
        .as_ref()
        .is_some_and(|w| !background(&w.request))
}

fn begin(s: &mut State, request: FeedbackRequest) -> bool {
    if s.music_feedback.synthetic
        || s.music_feedback.worker.is_some()
        || s.pending_saved_connection.is_some()
        || !s.account_verified
        || !request.valid()
    {
        return false;
    }
    let (Some(provider), Some(expected)) = (s.provider.clone(), s.saved_connection.clone()) else {
        return false;
    };
    let cancel = Arc::new(AtomicBool::new(false));
    let (tx, receiver) = mpsc::sync_channel(1);
    let input = tide_provider::Request::Feedback {
        request: request.clone(),
        expected: expected.clone(),
    };
    let cancelled = cancel.clone();
    let Ok(handle) = std::thread::Builder::new()
        .name("tide-feedback".into())
        .spawn(move || {
            let _ = tx.try_send(provider.execute(input, cancelled));
        })
    else {
        return false;
    };
    s.music_feedback.worker = Some(Work {
        handle,
        cancel,
        receiver,
        request,
        expected,
        detail_revision: s.music_feedback.detail_revision,
        label: String::new(),
    });
    true
}

/// Save the open picker's song to choice `index`. While a background sync
/// runs, the choice is kept and `tick` submits it as soon as the sync ends.
fn pick(s: &mut State, u: &AppWindow, index: i32) {
    let Some(picker) = s.music_feedback.picker.as_ref() else {
        return;
    };
    if picker.refreshing || s.saved_connection.as_ref() != Some(&picker.expected) {
        return;
    }
    let Some(target) = usize::try_from(index)
        .ok()
        .and_then(|i| picker.choices.get(i))
        .cloned()
    else {
        return;
    };
    if s.music_feedback.worker.is_some() && !user_busy(s) {
        if let Some(picker) = s.music_feedback.picker.as_mut() {
            picker.pending = Some(index as usize);
        }
        u.set_playlist_choices_busy(true);
        notice(s, u, "Saving song to the playlist…");
        return;
    }
    let request = FeedbackRequest::PlaylistAdd {
        video_id: picker.video.clone(),
        playlist_id: target.id,
    };
    if begin(s, request) {
        s.music_feedback.worker.as_mut().unwrap().label = target.title;
        s.music_feedback.picker = None;
        u.set_playlist_picker_open(false);
        u.set_playlist_choices_busy(false);
        u.set_collection_busy(true);
        u.set_rating_busy(true);
        notice(s, u, "Saving song to the playlist…");
    }
}

pub fn install(
    state: &Rc<RefCell<State>>,
    ui: &AppWindow,
    library_tx: &mpsc::SyncSender<LibraryResult>,
) {
    ui.set_history_feedback_enabled(state.borrow().settings.history_feedback);
    ui.set_history_feedback_status("".into());
    let create_state = state.clone();
    let weak = ui.as_weak();
    ui.on_create_playlist(move |title| {
        if let Some(u) = weak.upgrade() {
            create_playlist(&mut create_state.borrow_mut(), &u, &title);
        }
    });
    let picker_create_state = state.clone();
    let weak = ui.as_weak();
    ui.on_create_picker_playlist(move |title| {
        let Some(u) = weak.upgrade() else {
            return;
        };
        let mut s = picker_create_state.borrow_mut();
        if s.music_feedback.picker.is_none() {
            return;
        }
        if create_playlist(&mut s, &u, &title) {
            if let Some(picker) = s.music_feedback.picker.as_mut() {
                picker.create_then_add = true;
            }
        }
    });
    let save_state = state.clone();
    let weak = ui.as_weak();
    ui.on_save_detail(move || {
        let Some(u) = weak.upgrade() else {
            return;
        };
        let mut s = save_state.borrow_mut();
        if !u.get_detail_open()
            || u.get_detail_busy()
            || u.get_detail_editable()
            || u.get_detail_saved()
        {
            return;
        }
        let Some(playlist_id) = s.detail_save_target.clone() else {
            return;
        };
        if begin(&mut s, FeedbackRequest::PlaylistSave { playlist_id }) {
            u.set_collection_busy(true);
            u.set_rating_busy(true);
            notice(&mut s, &u, "Saving to your library…");
        } else {
            notice(
                &mut s,
                &u,
                "Wait for the current account action, then try again.",
            );
        }
    });
    let manage_state = state.clone();
    let weak = ui.as_weak();
    ui.on_manage_playlist(move |mode, title| {
        let Some(u) = weak.upgrade() else {
            return;
        };
        let mut s = manage_state.borrow_mut();
        if !u.get_detail_open() || u.get_detail_busy() || mode != u.get_playlist_manage_mode() {
            return;
        }
        let Some(playlist) = s.music_feedback.playlist.as_ref().filter(|playlist| {
            playlist.editable && tide_provider::custom_playlist_id(&playlist.id)
        }) else {
            return;
        };
        let playlist_id = playlist.id.clone();
        let request = match mode {
            1 => FeedbackRequest::PlaylistRename {
                playlist_id,
                title: title.trim().into(),
            },
            2 => FeedbackRequest::PlaylistDelete { playlist_id },
            _ => return,
        };
        if !request.valid() {
            notice(
                &mut s,
                &u,
                "Enter a playlist name of up to 100 characters without < or >.",
            );
        } else if begin(&mut s, request) {
            u.set_playlist_manage_mode(0);
            u.set_collection_busy(true);
            u.set_rating_busy(true);
            notice(
                &mut s,
                &u,
                if mode == 1 {
                    "Renaming playlist…"
                } else {
                    "Deleting playlist…"
                },
            );
        } else {
            notice(
                &mut s,
                &u,
                "Wait for the current account action, then try again.",
            );
        }
    });
    let history_state = state.clone();
    let weak = ui.as_weak();
    ui.on_toggle_history_feedback(move || {
        let Some(u) = weak.upgrade() else { return; };
        let mut s = history_state.borrow_mut();
        s.settings.history_feedback = !s.settings.history_feedback;
        s.music_feedback.listening.reset();
        if !s.settings.history_feedback {
            if let Some(work) = &s.music_feedback.worker {
                if matches!(work.request, FeedbackRequest::History { .. }) {
                    work.cancel.store(true, Ordering::Release);
                }
            }
        }
        u.set_history_feedback_enabled(s.settings.history_feedback);
        u.set_history_feedback_status(if s.settings.history_feedback {
            "New listening will be sent to your selected YouTube Music account after enough actual playback."
        } else { "History feedback is off. New plays will not be submitted." }.into());
        save(&s.settings);
    });
    let rating_state = state.clone();
    let weak = ui.as_weak();
    ui.on_rate_song(move |value| {
        let Some(u) = weak.upgrade() else {
            return;
        };
        let rating = match value {
            1 => Rating::Like,
            -1 => Rating::Dislike,
            0 => Rating::Indifferent,
            _ => return,
        };
        let mut s = rating_state.borrow_mut();
        let Some(video_id) = current_video_id(&s) else {
            return;
        };
        let previous = match u.get_current_rating() {
            1 => Rating::Like,
            -1 => Rating::Dislike,
            _ => Rating::Indifferent,
        };
        let candidate = (video_id.clone(), previous);
        if begin(&mut s, FeedbackRequest::Rate { video_id, rating }) {
            s.music_feedback.undo_candidate = Some(candidate);
            u.set_rating_busy(true);
            u.set_collection_busy(true);
            notice(&mut s, &u, "Saving your rating…");
        } else {
            notice(
                &mut s,
                &u,
                "Wait for the current account action, then try again.",
            );
        }
    });
    let copy_state = state.clone();
    let weak = ui.as_weak();
    ui.global::<SongActions>().on_copy_link(move |key| {
        let Some(u) = weak.upgrade() else {
            return;
        };
        let mut s = copy_state.borrow_mut();
        let text = match song_link(&key) {
            None => "Only YouTube Music songs have a link to copy.",
            Some(link) => copy_link(link, "Song link copied"),
        };
        notice(&mut s, &u, text);
    });
    let copy_state = state.clone();
    let weak = ui.as_weak();
    ui.on_copy_detail_link(move || {
        let Some(u) = weak.upgrade() else {
            return;
        };
        let mut s = copy_state.borrow_mut();
        if let Some(link) = s.detail_save_target.as_deref().and_then(collection_link) {
            notice(&mut s, &u, copy_link(link, "Link copied"));
        }
    });
    let dismiss_state = state.clone();
    let weak = ui.as_weak();
    ui.on_dismiss_feedback(move || {
        if let Some(u) = weak.upgrade() {
            let mut s = dismiss_state.borrow_mut();
            s.music_feedback.notice_until = None;
            s.music_feedback.undo = None;
            u.set_feedback_notice("".into());
            u.set_feedback_undo(false);
        }
    });
    let undo_state = state.clone();
    let weak = ui.as_weak();
    ui.on_undo_feedback(move || {
        let Some(u) = weak.upgrade() else {
            return;
        };
        let mut s = undo_state.borrow_mut();
        let Some((video_id, rating)) = s.music_feedback.undo.take() else {
            return;
        };
        let request = FeedbackRequest::Rate {
            video_id: video_id.clone(),
            rating,
        };
        if begin(&mut s, request) {
            u.set_rating_busy(true);
            u.set_collection_busy(true);
            notice(&mut s, &u, "Restoring your rating…");
        } else {
            notice(
                &mut s,
                &u,
                "Wait for the current account action, then try again.",
            );
            // `notice` retires Undo, but this one is still to be used.
            s.music_feedback.undo = Some((video_id, rating));
            u.set_feedback_undo(true);
        }
    });
    let picker_state = state.clone();
    let weak = ui.as_weak();
    ui.on_add_to_playlist(move |origin, index| {
        let Some(u) = weak.upgrade() else {
            return;
        };
        let mut s = picker_state.borrow_mut();
        let track = usize::try_from(index).ok().and_then(|index| match origin {
            0 => s.settings.queue.tracks.get(index).cloned(),
            1 => s.detail_tracks.get(index).cloned(),
            2 => s.search_tracks.get(index).cloned(),
            3 => s
                .recommendations
                .get(index)
                .filter(|c| c.kind == "song")
                .map(recommendation_track),
            5 => library_browse::song(&s, index),
            6 => search_results::song(&s, index),
            _ => None,
        });
        let Some(track) = track else {
            return;
        };
        let Some(video) = artists::video_id(&track.source) else {
            notice(
                &mut s,
                &u,
                "Only YouTube Music songs can be saved to playlists.",
            );
            return;
        };
        let Some(expected) = s
            .saved_connection
            .clone()
            .filter(|_| s.account_verified && !s.music_feedback.synthetic)
        else {
            notice(
                &mut s,
                &u,
                "Connect YouTube Music in Account to save songs to playlists.",
            );
            return;
        };
        if user_busy(&s) {
            notice(
                &mut s,
                &u,
                "Wait for the current account action, then choose the playlist.",
            );
            return;
        }
        let choices = s
            .library_playlists
            .iter()
            .filter(|p| p.owned)
            .take(tide_core::MAX_LIBRARY_ITEMS)
            .cloned()
            .collect();
        s.music_feedback.picker = Some(Picker {
            video,
            expected,
            choices,
            // Until the whole library is known, choices would be missing.
            refreshing: s.library_rest.loading(),
            create_then_add: false,
            pending: None,
        });
        u.set_playlist_picker_artwork_y(0.0);
        update_choices(&s, &u);
        u.set_playlist_picker_song(track.title.into());
        u.set_playlist_choices_busy(s.library_rest.loading());
        u.set_playlist_picker_open(true);
    });
    let cancel_state = state.clone();
    let weak = ui.as_weak();
    ui.on_cancel_playlist_picker(move || {
        if let Some(u) = weak.upgrade() {
            cancel_state.borrow_mut().music_feedback.picker = None;
            u.set_playlist_picker_open(false);
            u.set_playlist_choices_busy(false);
        }
    });
    let choose_state = state.clone();
    let weak = ui.as_weak();
    ui.on_pick_playlist(move |index| {
        let Some(u) = weak.upgrade() else {
            return;
        };
        let mut s = choose_state.borrow_mut();
        pick(&mut s, &u, index);
    });
    let refresh_state = state.clone();
    let weak = ui.as_weak();
    let tx = library_tx.clone();
    ui.on_refresh_playlist_choices(move || {
        let Some(u) = weak.upgrade() else {
            return;
        };
        let mut s = refresh_state.borrow_mut();
        if s.library_worker.is_some() {
            notice(
                &mut s,
                &u,
                "Wait for the current music refresh, then refresh playlists.",
            );
            return;
        }
        if s.music_feedback.picker.is_none() {
            return;
        }
        request_library(&mut s, &u, &tx, tide_provider::Request::Library);
        let refreshing = s.library_worker.is_some();
        if let Some(picker) = &mut s.music_feedback.picker {
            picker.refreshing = refreshing;
        }
        u.set_playlist_choices_busy(refreshing);
    });
    let remove_state = state.clone();
    let weak = ui.as_weak();
    ui.on_remove_playlist_song(move |index| {
        let Some(u) = weak.upgrade() else {
            return;
        };
        let mut s = remove_state.borrow_mut();
        if !u.get_detail_open()
            || u.get_detail_busy()
            || s.detail_playlist_refresh != PlaylistPageRefresh::Current
        {
            return;
        }
        let Some(index) = usize::try_from(index).ok() else {
            return;
        };
        let Some(context) = s
            .music_feedback
            .playlist
            .as_ref()
            .filter(|p| p.editable && p.valid_for(&p.id, s.detail_tracks.len()))
        else {
            return;
        };
        let Some(entry_id) = context.entries.get(index).and_then(|e| e.clone()) else {
            return;
        };
        let Some(video_id) = s
            .detail_tracks
            .get(index)
            .and_then(|t| artists::video_id(&t.source))
        else {
            return;
        };
        let request = FeedbackRequest::PlaylistRemove {
            video_id,
            playlist_id: context.id.clone(),
            entry_id,
            page: match &s.detail_playlist_page {
                Some(tide_provider::Request::Playlist { id, page }) if id == &context.id => *page,
                _ => 0,
            },
        };
        if begin(&mut s, request) {
            u.set_collection_busy(true);
            u.set_rating_busy(true);
            notice(&mut s, &u, "Removing this entry from the playlist…");
        } else {
            notice(
                &mut s,
                &u,
                "Wait for the current account action, then try again.",
            );
        }
    });
    let refresh_state = state.clone();
    let weak = ui.as_weak();
    let tx = library_tx.clone();
    ui.on_refresh_detail_playlist(move || {
        let Some(u) = weak.upgrade() else {
            return;
        };
        let mut s = refresh_state.borrow_mut();
        let Some(id) = s.music_feedback.playlist.as_ref().map(|p| p.id.clone()) else {
            return;
        };
        let page = match &s.detail_playlist_page {
            Some(tide_provider::Request::Playlist { id: current, page }) if current == &id => *page,
            _ => 0,
        };
        request_library(
            &mut s,
            &u,
            &tx,
            tide_provider::Request::Playlist { id, page },
        );
    });
}

pub fn update_choices(s: &State, u: &AppWindow) {
    let mut artwork = s.artwork.borrow_mut();
    let choices = s
        .music_feedback
        .picker
        .as_ref()
        .map(|p| p.choices.as_slice())
        .unwrap_or_default();
    let visible = artwork_view::visible_range(
        u.get_playlist_picker_artwork_y(),
        u.get_playlist_picker_artwork_height(),
        choices
            .iter()
            .map(|_| u.global::<LayoutMetrics>().get_browse_row_height()),
    );
    let rows: Vec<PlaylistRow> = choices
        .iter()
        .enumerate()
        .map(|(index, p)| PlaylistRow {
            id: p.id.clone().into(),
            cover_variant: artwork::fallback_variant(&p.id),
            title: p.title.clone().into(),
            subtitle: p.subtitle.clone().into(),
            thumb: Default::default(),
            artwork: p
                .artwork_url
                .as_deref()
                // A closed picker keeps its rows; it must not compete for covers.
                .filter(|_| u.get_playlist_picker_open() && visible.contains(&index))
                .map(|url| artwork.get_or_request_row(url))
                .unwrap_or_default(),
        })
        .collect();
    u.set_playlist_choices(update_model(u.get_playlist_choices(), rows));
    u.set_playlist_choices_busy(
        s.music_feedback
            .picker
            .as_ref()
            .is_some_and(|p| p.refreshing),
    );
}

/// A public YouTube Music link for a song row key, which is the video id for
/// YouTube songs. Anything else (local files, odd keys) has no shareable link.
fn copy_link(link: String, copied: &'static str) -> &'static str {
    match arboard::Clipboard::new().and_then(|mut c| c.set_text(link)) {
        Ok(()) => copied,
        Err(_) => "Couldn't copy the link. Try again.",
    }
}

/// The public address of a playlist or album page. Liked Songs and other lists
/// that open as the visitor's own have none worth sharing.
pub(super) fn collection_link(id: &str) -> Option<String> {
    let id = id.strip_prefix("VL").unwrap_or(id);
    if !tide_provider::valid_identifier(id, 160) {
        return None;
    }
    if id.starts_with("MPRE") {
        Some(format!("https://music.youtube.com/browse/{id}"))
    } else if ["PL", "RDCLAK", "OLAK5uy_"]
        .iter()
        .any(|prefix| id.len() > prefix.len() && id.starts_with(prefix))
    {
        Some(format!("https://music.youtube.com/playlist?list={id}"))
    } else {
        None
    }
}

fn song_link(key: &str) -> Option<String> {
    (key.len() == 11
        && key
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || b == b'-' || b == b'_'))
    .then(|| format!("https://music.youtube.com/watch?v={key}"))
}

fn create_playlist(s: &mut State, u: &AppWindow, title: &str) -> bool {
    let request = FeedbackRequest::PlaylistCreate {
        title: title.trim().into(),
    };
    if !request.valid() {
        notice(
            s,
            u,
            "Enter a playlist name of up to 100 characters without < or >.",
        );
        false
    } else if begin(s, request) {
        u.set_playlist_create_open(false);
        u.set_playlist_create_title("".into());
        u.set_collection_busy(true);
        u.set_rating_busy(true);
        notice(s, u, "Creating private playlist…");
        true
    } else {
        notice(s, u, "Wait for the current account action, then try again.");
        false
    }
}

/// Every new message replaces the last one, and with it any Undo.
pub(super) fn notice(s: &mut State, u: &AppWindow, text: &str) {
    s.music_feedback.undo = None;
    u.set_feedback_undo(false);
    u.set_feedback_notice(text.into());
    s.music_feedback.notice_until = Some(Instant::now() + Duration::from_secs(5));
}

pub fn set_playlist(
    s: &mut State,
    u: &AppWindow,
    details: Option<PlaylistDetails>,
    id: Option<&str>,
) {
    s.music_feedback.detail_revision = s.music_feedback.detail_revision.wrapping_add(1);
    s.music_feedback.playlist =
        details.filter(|d| id.is_some_and(|id| d.valid_for(id, s.detail_tracks.len())));
    let editable = s
        .music_feedback
        .playlist
        .as_ref()
        .is_some_and(|p| p.editable);
    u.set_detail_editable(editable);
    u.set_detail_manageable(
        s.music_feedback
            .playlist
            .as_ref()
            .is_some_and(|p| p.editable && tide_provider::custom_playlist_id(&p.id)),
    );
    u.set_playlist_manage_mode(0);
    u.set_playlist_manage_title("".into());
    u.set_detail_playlist_known(s.music_feedback.playlist.is_some());
    let entries: Vec<bool> = s
        .music_feedback
        .playlist
        .as_ref()
        .map(|p| p.entries.iter().map(|e| editable && e.is_some()).collect())
        .unwrap_or_default();
    u.set_detail_editable_entries(ModelRc::new(VecModel::from(entries)));
}

/// The YouTube Music id of the playlist page that is open, if any.
pub fn open_playlist_id(s: &State) -> Option<String> {
    s.music_feedback.playlist.as_ref().map(|p| p.id.clone())
}

pub fn take_playlist(s: &mut State, u: &AppWindow) -> Option<PlaylistDetails> {
    let context = s.music_feedback.playlist.take();
    set_playlist(s, u, None, None);
    context
}

pub fn restore_playlist(s: &mut State, u: &AppWindow, context: Option<PlaylistDetails>) {
    let id = context.as_ref().map(|p| p.id.clone());
    set_playlist(s, u, context, id.as_deref());
}

// A removal shifts the provider's raw offsets on every cached page. It may
// finish after paging or leaving for an artist, so match the collection itself.
fn invalidate_playlist_pages(s: &mut State, u: &AppWindow, playlist_id: &str) {
    let matches = |request: &tide_provider::Request| is_playlist_page(request, playlist_id);
    let loading = s.library_worker.is_some()
        && matches!(s.library_action, LibraryAction::Preview { .. })
        && s.library_request.as_ref().is_some_and(matches);
    if s.detail_playlist_page.as_ref().is_some_and(matches) || loading {
        set_playlist_page_refresh(s, u, PlaylistPageRefresh::Pending);
    }
    artists::invalidate_playlist_origin(s, playlist_id);
}

pub fn tick(s: &mut State, u: &AppWindow) {
    if s.music_feedback.identity != s.saved_connection {
        if let Some(work) = &s.music_feedback.worker {
            work.cancel.store(true, Ordering::Release);
        }
        s.music_feedback.listening.reset();
        s.music_feedback.identity = s.saved_connection.clone();
        s.music_feedback.current_video = None;
        s.music_feedback.disliked = s
            .settings
            .saved_dislikes
            .for_connection(s.saved_connection.as_ref());
        refresh(u, s);
        s.music_feedback.inspected = false;
        s.music_feedback.picker = None;
        u.set_playlist_picker_open(false);
        u.set_playlist_create_open(false);
        u.set_playlist_create_title("".into());
        set_playlist(s, u, None, None);
        u.set_current_rating(0);
        u.set_history_feedback_status(
            if s.settings.history_feedback {
                "Waiting for enough actual playback in your selected YouTube Music account."
            } else {
                "History feedback is off. New plays will not be submitted."
            }
            .into(),
        );
    }
    if s.music_feedback
        .worker
        .as_ref()
        .is_some_and(|w| w.handle.is_finished())
    {
        let work = s.music_feedback.worker.take().unwrap();
        let _ = work.handle.join();
        if s.saved_connection.as_ref() == Some(&work.expected) {
            let reply = work.receiver.try_recv();
            let error_code = match &reply {
                Ok(Ok(tide_provider::Response::Error { code })) => Some(code.as_str()),
                _ => None,
            };
            let result = match &reply {
                Ok(Ok(tide_provider::Response::Feedback { result }))
                    if work.request.accepts(result) =>
                {
                    Some(result)
                }
                _ => None,
            };
            let confirmed = result.is_some();
            if !matches!(work.request, FeedbackRequest::Rating { .. }) {
                library_browse::forget_cached(s);
            }
            if let Some(result) = result.filter(|r| {
                matches!(
                    r.operation,
                    FeedbackOperation::Rating | FeedbackOperation::Rate
                )
            }) {
                // Watch responses may report a dislike as INDIFFERENT. Only
                // an explicit rating write can clear a remembered dislike that way.
                let known = s.music_feedback.disliked.contains(&result.video_id);
                let update = match result.rating {
                    Some(Rating::Dislike) if !known => Some(true),
                    Some(Rating::Like) if known => Some(false),
                    Some(Rating::Indifferent)
                        if known && result.operation == FeedbackOperation::Rate =>
                    {
                        Some(false)
                    }
                    _ => None,
                };
                if let Some(dislike) = update {
                    let disliked = &mut s.music_feedback.disliked;
                    if dislike {
                        if disliked.len() == MAX_DISLIKED {
                            disliked.pop_front();
                        }
                        disliked.push_back(result.video_id.clone());
                    } else {
                        disliked.retain(|id| id != &result.video_id);
                    }
                    if s.settings.saved_dislikes.store(&work.expected, disliked) {
                        save(&s.settings);
                    }
                    refresh(u, s);
                }
                if current_video_id(s).as_deref() == Some(result.video_id.as_str()) {
                    u.set_current_rating(match result.rating {
                        Some(Rating::Like) => 1,
                        Some(Rating::Dislike) => -1,
                        _ => 0,
                    });
                }
            }
            if let FeedbackRequest::Rate {
                ref video_id,
                rating,
            } = work.request
            {
                let candidate = s.music_feedback.undo_candidate.take();
                notice(
                    s,
                    u,
                    if !confirmed {
                        "Your rating was not confirmed. Playback continues."
                    } else {
                        match rating {
                            Rating::Like => "Liked on YouTube Music",
                            Rating::Dislike => "Disliked on YouTube Music",
                            Rating::Indifferent => "Rating removed from YouTube Music",
                        }
                    },
                );
                // Undo restores the rating the song had before this change.
                if let Some(undo) = candidate.filter(|(id, _)| confirmed && id == video_id) {
                    s.music_feedback.undo = Some(undo);
                    u.set_feedback_undo(true);
                }
            }
            if let FeedbackRequest::PlaylistCreate { title } = &work.request {
                if let Some(id) = result.and_then(|reply| reply.playlist_id.as_ref()) {
                    s.library_playlists.retain(|playlist| &playlist.id != id);
                    s.library_playlists.insert(
                        0,
                        tide_provider::Playlist {
                            id: id.clone(),
                            title: title.clone(),
                            subtitle: "Private playlist".into(),
                            artwork_url: None,
                            owned: true,
                        },
                    );
                    s.library_playlists.truncate(tide_core::MAX_LIBRARY_ITEMS);
                    refresh_library_models(s, u);
                    notice(s, u, "Private playlist created.");
                    if let Some(picker) = s
                        .music_feedback
                        .picker
                        .as_mut()
                        .filter(|p| p.create_then_add)
                    {
                        picker.create_then_add = false;
                        picker.choices.retain(|playlist| &playlist.id != id);
                        picker.choices.insert(0, s.library_playlists[0].clone());
                        // Saved by tick once the create request has finished.
                        picker.pending = Some(0);
                        update_choices(s, u);
                    }
                } else {
                    if let Some(picker) = s.music_feedback.picker.as_mut() {
                        picker.create_then_add = false;
                    }
                    notice(
                        s,
                        u,
                        "Playlist creation was not confirmed. Refresh Library before trying again.",
                    );
                }
            }
            match &work.request {
                FeedbackRequest::PlaylistRename { playlist_id, title } => {
                    if confirmed {
                        for playlist in s
                            .library_playlists
                            .iter_mut()
                            .filter(|p| &p.id == playlist_id)
                        {
                            playlist.title.clone_from(title);
                        }
                        for card in s
                            .recommendations
                            .iter_mut()
                            .chain(&mut s.search_cards)
                            .chain(&mut s.library_browse.cards)
                            .filter(|card| card.kind == "playlist" && &card.id == playlist_id)
                        {
                            card.title.clone_from(title);
                        }
                        if s.music_feedback.detail_revision == work.detail_revision {
                            u.set_detail_title(title.clone().into());
                        }
                        refresh_library_models(s, u);
                        refresh_content_models(s, u);
                        notice(s, u, "Playlist renamed.");
                    } else {
                        notice(
                            s,
                            u,
                            if error_code == Some("feedback_readonly") {
                                playlist_error(error_code)
                            } else {
                                "The change was not confirmed. Refresh Library before trying again."
                            },
                        );
                    }
                }
                FeedbackRequest::PlaylistDelete { playlist_id } => {
                    if confirmed {
                        s.library_playlists
                            .retain(|playlist| &playlist.id != playlist_id);
                        let keep_card = |card: &tide_provider::Card| {
                            card.kind != "playlist" || &card.id != playlist_id
                        };
                        s.recommendations.retain(keep_card);
                        s.search_cards.retain(keep_card);
                        s.library_browse.cards.retain(keep_card);
                        if s.music_feedback.detail_revision == work.detail_revision {
                            u.set_forward_collection(false);
                            u.set_detail_open(false);
                            set_playlist(s, u, None, None);
                            s.detail_tracks.clear();
                            s.detail_cover_url = None;
                        }
                        refresh_library_models(s, u);
                        refresh_content_models(s, u);
                        notice(s, u, "Playlist deleted. Your playback queue is unchanged.");
                    } else {
                        notice(
                            s,
                            u,
                            if error_code == Some("feedback_readonly") {
                                playlist_error(error_code)
                            } else {
                                "The change was not confirmed. Refresh Library before trying again."
                            },
                        );
                    }
                }
                FeedbackRequest::PlaylistSave { .. } => {
                    if confirmed {
                        if s.music_feedback.detail_revision == work.detail_revision {
                            u.set_detail_saved(true);
                        }
                        notice(s, u, "Saved to your library on YouTube Music.");
                    } else {
                        notice(
                            s,
                            u,
                            "Saving was not confirmed. Check your Library before trying again.",
                        );
                    }
                }
                _ => {}
            }
            if let FeedbackRequest::PlaylistAdd { .. } = &work.request {
                notice(
                    s,
                    u,
                    &if confirmed {
                        format!(
                            "Saved to {}",
                            work.label.chars().take(60).collect::<String>()
                        )
                    } else {
                        playlist_error(error_code).into()
                    },
                );
            }
            if let FeedbackRequest::PlaylistRemove { playlist_id, .. } = &work.request {
                if confirmed {
                    invalidate_playlist_pages(s, u, playlist_id);
                    notice(
                        s,
                        u,
                        "Removed this entry from the playlist. Your queue is unchanged.",
                    );
                } else {
                    notice(s, u, playlist_error(error_code));
                }
            }
            if s.settings.history_feedback
                && matches!(work.request, FeedbackRequest::History { .. })
            {
                u.set_history_feedback_status(if confirmed {
                    "Recent listening was sent to YouTube Music. Recommendations can adapt over time."
                } else {
                    "The last history update was not confirmed. Music continues; that update will not be retried."
                }.into());
            }
        }
    }
    if s.music_feedback.worker.is_none() {
        if let Some(index) = s
            .music_feedback
            .picker
            .as_mut()
            .and_then(|p| p.pending.take())
        {
            pick(s, u, index as i32);
        }
    }
    if u.get_collapsed() {
        u.set_playlist_picker_open(false);
    }
    if !u.get_playlist_picker_open() {
        if s.music_feedback.picker.take().is_some() || u.get_playlist_choices().row_count() > 0 {
            update_choices(s, u);
        }
        u.set_playlist_choices_busy(false);
    }
    if s.library_worker.is_none() && !s.library_rest.loading() {
        if let Some(picker) = s.music_feedback.picker.as_mut().filter(|p| p.refreshing) {
            picker.choices = s
                .library_playlists
                .iter()
                .filter(|p| p.owned)
                .take(tide_core::MAX_LIBRARY_ITEMS)
                .cloned()
                .collect();
            picker.refreshing = false;
            update_choices(s, u);
            u.set_playlist_choices_busy(false);
        }
    }
    if s.music_feedback
        .notice_until
        .is_some_and(|until| Instant::now() >= until)
    {
        s.music_feedback.notice_until = None;
        s.music_feedback.undo = None;
        u.set_feedback_notice("".into());
        u.set_feedback_undo(false);
    }
    let current = current_video_id(s);
    if current != s.music_feedback.current_video {
        s.music_feedback.current_video = current.clone();
        s.music_feedback.inspected = false;
        u.set_current_rating(0);
    }
    let rating_allowed = !s.music_feedback.synthetic
        && s.account_verified
        && s.saved_connection.is_some()
        && current.is_some();
    u.set_rating_enabled(rating_allowed);
    u.set_collection_enabled(
        !s.music_feedback.synthetic && s.account_verified && s.saved_connection.is_some(),
    );
    if rating_allowed && !s.music_feedback.inspected && s.music_feedback.picker.is_none() {
        if let Some(video_id) = current.clone() {
            if begin(s, FeedbackRequest::Rating { video_id }) {
                s.music_feedback.inspected = true;
            }
        }
    }
    u.set_rating_busy(s.music_feedback.worker.is_some());
    u.set_collection_busy(user_busy(s));
    if s.music_feedback.synthetic
        || !s.settings.history_feedback
        || !s.active_playback
        || !s.account_verified
        || s.saved_connection.is_none()
    {
        s.music_feedback.listening.reset();
        return;
    }
    let (Some(video), Some(engine)) = (current_video_id(s), s.engine.as_ref()) else {
        s.music_feedback.listening.reset();
        return;
    };
    let p = engine.snapshot();
    if let Some(video_id) =
        s.music_feedback
            .listening
            .observe(s.generation, &video, &p, Instant::now())
    {
        if s.music_feedback.picker.is_none() && begin(s, FeedbackRequest::History { video_id }) {
            s.music_feedback.listening.submitted(s.generation);
            u.set_rating_busy(true);
            u.set_collection_busy(true);
        }
    }
}

fn playlist_error(code: Option<&str>) -> &'static str {
    match code {
        Some("feedback_readonly") => "This playlist cannot be edited from your selected account.",
        Some("feedback_entry_changed") => "This playlist entry changed. Refresh its songs before trying again.",
        _ => "The playlist update was not confirmed. Refresh the playlist to check its contents before trying again.",
    }
}

/// Bounded, read-only compatibility diagnostic. Never starts a UI, engine,
/// history worker, rating write or playlist mutation. Output contains no account
/// names, song identifiers, credentials or raw provider errors.
pub fn read_probe() -> Result<(), String> {
    use tide_provider::{Provider, Request, Response};
    let fail = || "Collection read check failed; no music feedback was submitted.".to_string();
    let provider = Provider::new().map_err(|_| fail())?;
    let expected = provider
        .saved_connection()
        .map_err(|_| fail())?
        .ok_or_else(fail)?;
    let cancel = Arc::new(AtomicBool::new(false));
    let Response::Library { playlists, .. } = provider
        .execute(Request::Library, cancel.clone())
        .map_err(|_| fail())?
    else {
        return Err(fail());
    };
    let mut checked = 0;
    let mut inspected = false;
    let mut editable_entry = false;
    for playlist in playlists.iter().filter(|p| p.owned).take(3) {
        let Response::Tracks {
            tracks,
            playlist: Some(details),
            ..
        } = provider
            .execute(
                Request::Playlist {
                    id: playlist.id.clone(),
                    page: 0,
                },
                cancel.clone(),
            )
            .map_err(|_| fail())?
        else {
            return Err(fail());
        };
        if !details.editable || !details.valid_for(&playlist.id, tracks.len()) {
            return Err(fail());
        }
        checked += 1;
        editable_entry |= details.entries.iter().any(Option::is_some);
        if !inspected {
            if let Some(video_id) = tracks.iter().find_map(|t| artists::video_id(&t.source)) {
                let request = FeedbackRequest::Rating { video_id };
                let Response::Feedback { result } = provider
                    .execute(
                        Request::Feedback {
                            request: request.clone(),
                            expected: expected.clone(),
                        },
                        cancel.clone(),
                    )
                    .map_err(|_| fail())?
                else {
                    return Err(fail());
                };
                if !request.accepts(&result) || result.rating.is_none() {
                    return Err(fail());
                }
                inspected = true;
            }
        }
    }
    if checked == 0
        || !inspected
        || !editable_entry
        || provider.saved_connection().map_err(|_| fail())?.as_ref() != Some(&expected)
    {
        return Err(fail());
    }
    println!("Collection read check PASS: {checked} owned playlists; rating metadata available; zero feedback writes.");
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn song_links_only_for_youtube_video_ids() {
        assert_eq!(
            song_link("dQw4w9WgXcQ").as_deref(),
            Some("https://music.youtube.com/watch?v=dQw4w9WgXcQ")
        );
        assert_eq!(song_link("C:/music/song.mp3"), None);
        assert_eq!(song_link("abc"), None);
        assert_eq!(song_link("dQw4w9WgXc&"), None);
    }

    #[test]
    fn collection_links_only_for_public_playlists_and_albums() {
        for (id, link) in [
            ("PLfixture_1-a", "playlist?list=PLfixture_1-a"),
            ("VLPLfixture", "playlist?list=PLfixture"),
            ("RDCLAK5uy_fixture", "playlist?list=RDCLAK5uy_fixture"),
            ("OLAK5uy_fixture", "playlist?list=OLAK5uy_fixture"),
            ("MPREb_fixture", "browse/MPREb_fixture"),
        ] {
            let expected = format!("https://music.youtube.com/{link}");
            assert_eq!(collection_link(id), Some(expected));
        }
        for id in [
            "",
            "LM",
            "VLLM",
            "SE",
            "PL",
            "PLa&si=b",
            "PLa b",
            "RDTMAK5uy_mine",
        ] {
            assert_eq!(collection_link(id), None, "{id}");
        }
    }

    #[test]
    fn only_user_actions_lock_collection_actions() {
        let video_id = "fixture0001".to_owned();
        assert!(background(&FeedbackRequest::Rating {
            video_id: video_id.clone()
        }));
        assert!(background(&FeedbackRequest::History {
            video_id: video_id.clone()
        }));
        assert!(!background(&FeedbackRequest::PlaylistAdd {
            video_id,
            playlist_id: "PLfixture".into(),
        }));
        assert!(!background(&FeedbackRequest::PlaylistCreate {
            title: "New".into()
        }));
    }

    #[test]
    fn persisted_dislikes_are_scoped_to_the_verified_connection() {
        let connection = SavedConnection {
            revision: Some("test-revision".into()),
            account_index: 0,
            page_id: Some("test-page".into()),
        };
        let mut saved = SavedDislikes::default();
        let dislikes = VecDeque::from(["fixture0001".into()]);
        assert!(saved.store(&connection, &dislikes));
        let encoded = serde_json::to_string(&saved).unwrap();
        assert!(!encoded.contains("test-revision") && !encoded.contains("test-page"));
        let mut loaded: SavedDislikes = serde_json::from_str(&encoded).unwrap();
        loaded.sanitize();
        assert_eq!(loaded.for_connection(Some(&connection)), dislikes);
        let mut other = connection.clone();
        other.account_index = 1;
        assert!(loaded.for_connection(Some(&other)).is_empty());
        other = connection.clone();
        other.revision = Some("new-sign-in".into());
        assert!(loaded.for_connection(Some(&other)).is_empty());
        assert!(loaded.for_connection(None).is_empty());
        loaded.store(&connection, &VecDeque::new());
        assert!(loaded.for_connection(Some(&connection)).is_empty());
    }
}
