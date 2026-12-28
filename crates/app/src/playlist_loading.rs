//! The first songs of a long playlist, shown while the rest still loads.
use super::*;

/// A song chosen in a playlist that has not finished loading.
pub(super) struct PendingPlay {
    pub index: usize,
    pub source: String,
    /// Any later playback choice wins over this one.
    pub intent: u64,
}

/// Show the first songs of a playlist that is still loading. The complete
/// reply always follows, so the page stays busy until then.
pub(super) fn show_partial_playlist(
    s: &mut State,
    u: &AppWindow,
    tracks: Vec<Track>,
    total: Option<u64>,
) -> bool {
    let first_page = matches!(
        s.library_request,
        Some(
            tide_provider::Request::Playlist { page: 0, .. }
                | tide_provider::Request::Liked { page: 0 }
        )
    );
    if !first_page
        || !matches!(
            s.library_action,
            LibraryAction::Preview {
                radio_seed: None,
                ..
            }
        )
        || s.library_cancel.load(Ordering::Acquire)
        || s.queued_library_request.is_some()
        || s.pending_saved_connection.is_some()
        || !u.get_detail_open()
        || u.get_detail_is_artist()
        // A refresh or retry keeps the rows it already has.
        || !s.detail_tracks.is_empty()
        || tracks.is_empty()
    {
        return false;
    }
    s.detail_playlist_page = s.library_request.clone();
    s.detail_tracks = tracks;
    set_detail_partial(s, u, true);
    if total.is_some_and(|total| total > tide_core::MAX_QUEUE_TRACKS as u64) {
        // The note the complete page will show, so it does not move the rows.
        u.set_detail_note(page_note(0, total).into());
    }
    refresh_content_models(s, u);
    true
}

pub(super) fn page_note(page: u32, total: Option<u64>) -> String {
    let total = total
        .map(|n| format!(" · {n} tracks in collection"))
        .unwrap_or_default();
    format!("Page {}{total}", u64::from(page) + 1)
}

pub(super) fn set_detail_partial(s: &mut State, u: &AppWindow, partial: bool) {
    s.detail_partial = partial;
    s.detail_play_when_complete = None;
    u.set_detail_partial(partial);
}

/// The rest of the open playlist failed to load: keep its first songs on
/// screen and offer to load the others.
pub(super) fn offer_rest(s: &mut State, u: &AppWindow) {
    s.library_retry = s.detail_playlist_page.clone().map(|page| (page, None));
    u.set_error_retryable(s.library_retry.is_some());
    u.set_error_message(
        format!(
            "Only the first {} songs loaded. Retry to load the rest.",
            s.detail_tracks.len()
        )
        .into(),
    );
}

/// Start the song chosen while the list was loading, unless something else was
/// played since or the song is gone.
pub(super) fn play_chosen(s: &mut State, u: &AppWindow, chosen: PendingPlay) {
    if chosen.intent != s.playback_intent || !u.get_detail_open() {
        return;
    }
    let here = |track: &Track| track.source == chosen.source;
    let index = if s.detail_tracks.get(chosen.index).is_some_and(here) {
        Some(chosen.index)
    } else {
        s.detail_tracks.iter().position(here)
    };
    if let Some(index) = index {
        start_detail_tracks(s, u, index, false);
    }
}

/// Songs from the provider that have a canonical YouTube address.
pub(super) fn playable_tracks(tracks: Vec<Track>) -> Vec<Track> {
    tracks
        .into_iter()
        .take(tide_core::MAX_QUEUE_TRACKS)
        .filter(|t| {
            t.source
                .strip_prefix("https://www.youtube.com/watch?v=")
                .is_some_and(|id| {
                    id.len() == 11
                        && id
                            .bytes()
                            .all(|c| c.is_ascii_alphanumeric() || c == b'-' || c == b'_')
                })
        })
        .collect()
}

/// Row actions that open another page wait for the list; say so.
pub(super) fn wait_for_rest(s: &mut State, u: &AppWindow) -> bool {
    let waiting = loading_rest(s);
    if waiting {
        music_feedback::notice(
            s,
            u,
            "Still loading this playlist. Try again when all songs have loaded.",
        );
    }
    waiting
}

/// Only the start of a playlist is on screen and the rest is on its way.
pub(super) fn loading_rest(s: &State) -> bool {
    s.detail_partial && loading_detail_page(s)
}

/// Smoke check: a partial list is never played, shuffled or replaced as if it
/// were whole, and the chosen song starts in the complete one.
pub(super) fn verify(s: &mut State, u: &AppWindow) {
    let whole = s.detail_tracks.clone();
    let queue = s.settings.queue.tracks.clone();
    let intent = s.playback_intent;
    s.library_request = Some(tide_provider::Request::Playlist {
        id: "PLfixture".into(),
        page: 0,
    });
    s.library_action = LibraryAction::Preview {
        title: "Fixture".into(),
        radio_seed: None,
    };
    s.library_cancel.store(false, Ordering::Release);
    s.library_worker = Some(std::thread::spawn(|| {}));
    let start = || whole[..2].to_vec();
    assert!(
        !show_partial_playlist(s, u, start(), None),
        "a refresh keeps the rows it has"
    );
    s.detail_tracks.clear();
    s.library_cancel.store(true, Ordering::Release);
    assert!(
        !show_partial_playlist(s, u, start(), None),
        "a page that was left stays empty"
    );
    s.library_cancel.store(false, Ordering::Release);
    s.pending_saved_connection = Some(None);
    assert!(
        !show_partial_playlist(s, u, start(), None),
        "songs of the previous account are never shown"
    );
    s.pending_saved_connection = None;
    assert!(show_partial_playlist(s, u, start(), None));
    assert_eq!(u.get_detail_rows().row_count(), 2);
    // No entry ids and no pages: nothing to remove, edit or turn to yet.
    assert!(music_feedback::open_playlist_id(s).is_none());
    assert!(!u.get_detail_editable() && !u.get_previous_page() && !u.get_next_page());
    start_detail_tracks(s, u, 0, true);
    assert!(s.detail_play_when_complete.is_none());
    #[cfg(feature = "experimental-jams")]
    {
        // A Jam guest suggests the one song at once; nothing waits for the list.
        s.jam.guest = true;
        start_detail_tracks(s, u, 1, false);
        s.jam.guest = false;
        assert!(s.detail_play_when_complete.is_none());
        u.set_jam_queue_notice("".into());
    }
    start_detail_tracks(s, u, 1, false);
    let chosen = s.detail_play_when_complete.take().unwrap();
    u.set_feedback_notice("".into());
    assert_eq!(s.settings.queue.tracks, queue, "nothing plays early");

    s.library_worker = None;
    library_failure(s, u, false);
    assert_eq!(
        u.get_error_message(),
        "Only the first 2 songs loaded. Retry to load the rest."
    );
    assert!(u.get_error_retryable() && s.library_retry.is_some());
    for shuffle in [false, true] {
        start_detail_tracks(s, u, 0, shuffle);
        assert!(s.detail_play_when_complete.is_none() && s.library_retry.is_some());
        assert_eq!(
            s.settings.queue.tracks, queue,
            "a failed rest is not a list"
        );
    }
    assert_eq!(s.detail_tracks.len(), 2, "the first songs stay on screen");

    s.library_retry = None;
    u.set_error_message("".into());
    u.set_error_retryable(false);
    s.detail_tracks = whole.clone();
    set_detail_partial(s, u, false);
    refresh_content_models(s, u);
    assert_eq!(intent, s.playback_intent);
    play_chosen(s, u, chosen);
    // Playing a song by hand clears its recommendation mark; compare the songs.
    let titles = |tracks: &[Track]| tracks.iter().map(|t| t.title.clone()).collect::<Vec<_>>();
    assert_eq!(titles(&s.settings.queue.tracks), titles(&whole));
    assert_eq!(s.settings.queue.current, Some(1));
    s.library_action = LibraryAction::default();
    s.library_request = None;
    s.detail_playlist_page = None;
    println!("PASS: a playlist that is still loading is never played as the whole list");
}
