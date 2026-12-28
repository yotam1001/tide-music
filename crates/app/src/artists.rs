//! Bounded artist navigation. API identities are never inferred from display names.
use super::*;
use tide_core::Artist;

pub(super) struct Origin {
    page_request: Option<tide_provider::Request>,
    page_refresh: PlaylistPageRefresh,
    partial: bool,
    previous_page: bool,
    next_page: bool,
    playlist: Option<tide_provider::PlaylistDetails>,
    open: bool,
    title: String,
    artist: bool,
    note: String,
    tracks: Vec<Track>,
    scroll: f32,
    search: bool,
    queue: bool,
}

#[derive(Clone, Default)]
pub(super) struct Page {
    pub artwork_url: Option<String>,
    pub releases: Vec<tide_provider::Card>,
}

pub(super) struct AlbumBack {
    page: Page,
    collection_cover_url: Option<String>,
    collection_has_cover: bool,
    collection_cover_variant: i32,
    origin: Option<Origin>,
    title: String,
    note: String,
    tracks: Vec<Track>,
    scroll: f32,
}

pub(super) fn refresh_page(s: &State, u: &AppWindow) {
    if !u.get_detail_open() || !u.get_detail_is_artist() {
        if u.get_artist_portrait().size().width > 1 {
            u.set_artist_portrait(Default::default());
        }
        if u.get_artist_releases().row_count() > 0 {
            u.set_artist_releases(update_model(u.get_artist_releases(), Vec::new()));
        }
        return;
    }
    let mut artwork = s.artwork.borrow_mut();
    u.set_artist_portrait(
        s.artist_page
            .artwork_url
            .as_deref()
            .map(|url| artwork.get_or_request_feature(url))
            .unwrap_or_default(),
    );
    u.set_artist_releases(update_model(
        u.get_artist_releases(),
        s.artist_page
            .releases
            .iter()
            .take(16)
            .map(|card| RecommendationRow {
                id: card.id.clone().into(),
                title: card.title.clone().into(),
                subtitle: card.subtitle.clone().into(),
                shelf: card.shelf.clone().into(),
                kind: card.kind.clone().into(),
                cover_variant: 0,
                artwork: card
                    .artwork_url
                    .as_deref()
                    .map(|url| artwork.get_or_request(url))
                    .unwrap_or_default(),
            })
            .collect(),
    ));
}

pub(super) fn open_release(
    s: &mut State,
    u: &AppWindow,
    tx: &mpsc::SyncSender<LibraryResult>,
    index: i32,
) {
    if !u.get_detail_open() || !u.get_detail_is_artist() {
        return;
    }
    let Some(card) = usize::try_from(index)
        .ok()
        .and_then(|i| s.artist_page.releases.get(i))
        .cloned()
    else {
        return;
    };
    let back = AlbumBack {
        page: s.artist_page.clone(),
        collection_cover_url: s.detail_cover_url.clone(),
        collection_has_cover: u.get_detail_has_cover(),
        collection_cover_variant: u.get_detail_cover_variant(),
        origin: s.artist_origin.take(),
        title: u.get_detail_title().to_string(),
        note: u.get_detail_note().to_string(),
        tracks: s.detail_tracks.clone(),
        scroll: u.get_detail_artwork_y(),
    };
    open_provider_card(s, u, tx, card);
    if u.get_detail_is_artist() {
        s.artist_origin = back.origin;
    } else {
        s.artist_album_back = Some(back);
    }
}

pub(super) fn back_from_release(s: &mut State, u: &AppWindow) -> bool {
    // Only the album itself: an unrelated background request may still run.
    if loading_detail_page(s) && s.artist_album_back.is_some() {
        return true;
    }
    let Some(back) = s.artist_album_back.take() else {
        return false;
    };
    s.artist_origin = back.origin;
    s.artist_page = back.page;
    s.detail_tracks = back.tracks;
    set_detail_partial(s, u, false);
    music_feedback::set_playlist(s, u, None, None);
    s.detail_cover_url = back.collection_cover_url;
    u.set_detail_has_cover(back.collection_has_cover);
    u.set_detail_cover_variant(back.collection_cover_variant);
    u.set_detail_title(back.title.into());
    u.set_detail_note(back.note.into());
    u.set_detail_artwork_y(back.scroll);
    u.set_detail_is_artist(true);
    u.set_detail_busy(false);
    refresh_content_models(s, u);
    true
}

fn is_valid_video_id(id: &str) -> bool {
    id.len() == 11
        && id
            .bytes()
            .all(|c| c.is_ascii_alphanumeric() || c == b'_' || c == b'-')
}

/// Zero-allocation fast path for canonical YouTube watch/short URLs, falling
/// back to full URL parsing only for unusual query/host shapes.
pub(super) fn video_id_cow(source: &str) -> Option<std::borrow::Cow<'_, str>> {
    for prefix in [
        "https://www.youtube.com/watch?v=",
        "https://music.youtube.com/watch?v=",
        "https://youtube.com/watch?v=",
        "https://youtu.be/",
    ] {
        if let Some(rest) = source.strip_prefix(prefix) {
            let candidate = rest.split(['&', '?', '#', '/']).next().unwrap_or(rest);
            if is_valid_video_id(candidate) {
                return Some(std::borrow::Cow::Borrowed(candidate));
            }
        }
    }
    if !is_youtube_source(source) {
        return None;
    }
    let url = url::Url::parse(source).ok()?;
    let id = if url.host_str() == Some("youtu.be") {
        url.path_segments()?.next()?.to_string()
    } else {
        url.query_pairs()
            .find(|(key, _)| key == "v")?
            .1
            .into_owned()
    };
    is_valid_video_id(&id).then_some(std::borrow::Cow::Owned(id))
}

pub(super) fn video_id(source: &str) -> Option<String> {
    video_id_cow(source).map(std::borrow::Cow::into_owned)
}

pub(super) fn can_open(track: &Track) -> bool {
    track.artists.iter().any(Artist::is_valid)
        || (!track.artist.trim().is_empty() && video_id_cow(&track.source).is_some())
}

pub(super) fn open(
    s: &mut State,
    u: &AppWindow,
    tx: &mpsc::SyncSender<LibraryResult>,
    track: Track,
) {
    if !can_open(&track) || s.pending_saved_connection.is_some() {
        return;
    }
    if !u.get_account_connected() {
        u.set_account_status("Connect YouTube Music to open artist pages.".into());
        u.set_account_open(true);
        return;
    }
    if s.artist_origin.is_none() {
        let playlist = music_feedback::take_playlist(s, u);
        s.artist_origin = Some(Origin {
            page_request: s.detail_playlist_page.take(),
            page_refresh: s.detail_playlist_refresh,
            partial: s.detail_partial,
            previous_page: u.get_previous_page(),
            next_page: u.get_next_page(),
            playlist,
            // A page still loading has nothing to go back to.
            open: u.get_detail_open() && !u.get_detail_busy(),
            title: u.get_detail_title().to_string(),
            artist: u.get_detail_is_artist(),
            note: u.get_detail_note().to_string(),
            tracks: if u.get_detail_open() {
                std::mem::take(&mut s.detail_tracks)
            } else {
                Vec::new()
            },
            scroll: u.get_detail_artwork_y(),
            search: u.get_search_open(),
            queue: u.get_queue_open(),
        });
    }
    s.artist_page = Page::default();
    set_playlist_page_refresh(s, u, PlaylistPageRefresh::Current);
    set_detail_partial(s, u, false);
    s.detail_tracks.clear();
    u.set_detail_open(true);
    u.set_detail_is_artist(true);
    u.set_detail_title(track.artist.clone().into());
    u.set_detail_note("".into());
    u.set_detail_artwork_y(0.0);
    u.set_search_open(false);
    u.set_queue_open(false);
    u.set_detail_busy(true);
    refresh_content_models(s, u);
    let artists: Vec<_> = track
        .artists
        .into_iter()
        .filter(Artist::is_valid)
        .take(5)
        .collect();
    if artists.is_empty() {
        if let Some(video_id) = video_id(&track.source) {
            request_library(s, u, tx, tide_provider::Request::Artists { video_id });
        } else {
            unavailable(u);
        }
    } else {
        resolved(s, u, tx, artists);
    }
}

pub(super) fn resolved(
    s: &mut State,
    u: &AppWindow,
    tx: &mpsc::SyncSender<LibraryResult>,
    artists: Vec<Artist>,
) {
    if !u.get_detail_open() || !u.get_detail_is_artist() {
        return;
    }
    let mut unique = Vec::new();
    for artist in artists.into_iter().filter(Artist::is_valid).take(5) {
        if !unique.iter().any(|other: &Artist| other.id == artist.id) {
            unique.push(artist);
        }
    }
    if unique.is_empty() {
        unavailable(u);
        return;
    }
    if unique.len() == 1 {
        let artist = unique.remove(0);
        u.set_detail_title(artist.name.into());
        request_library(s, u, tx, tide_provider::Request::Artist { id: artist.id });
    } else {
        u.set_artist_choices(
            Rc::new(VecModel::from(
                unique
                    .into_iter()
                    .map(|artist| ArtistRow {
                        id: artist.id.into(),
                        name: artist.name.into(),
                    })
                    .collect::<Vec<_>>(),
            ))
            .into(),
        );
        u.set_detail_busy(false);
        u.set_artist_picker_open(true);
    }
}

fn unavailable(u: &AppWindow) {
    u.set_detail_busy(false);
    u.set_detail_note("YouTube Music did not return an artist page for this song.".into());
}

pub(super) fn invalidate_playlist_origin(s: &mut State, playlist_id: &str) {
    for origin in s.artist_origin.iter_mut().chain(
        s.artist_album_back
            .iter_mut()
            .filter_map(|back| back.origin.as_mut()),
    ) {
        if origin
            .page_request
            .as_ref()
            .is_some_and(|request| is_playlist_page(request, playlist_id))
        {
            origin.page_refresh = PlaylistPageRefresh::Pending;
        }
    }
}

/// Leaving an artist page also gives up the one waiting for a running request.
pub(super) fn forget_queued(s: &mut State) {
    if matches!(
        s.queued_library_request,
        Some(tide_provider::Request::Artist { .. } | tide_provider::Request::Artists { .. })
    ) {
        s.queued_library_request = None;
    }
}

pub(super) fn back(s: &mut State, u: &AppWindow) {
    forget_queued(s);
    u.set_artist_picker_open(false);
    u.set_detail_busy(false);
    if let Some(origin) = s.artist_origin.take() {
        s.detail_playlist_page = origin.page_request;
        set_playlist_page_refresh(s, u, origin.page_refresh);
        set_detail_partial(s, u, origin.partial);
        u.set_previous_page(origin.previous_page);
        u.set_next_page(origin.next_page);
        s.detail_tracks = origin.tracks;
        music_feedback::restore_playlist(s, u, origin.playlist);
        u.set_detail_title(origin.title.into());
        u.set_detail_is_artist(origin.artist);
        u.set_detail_note(origin.note.into());
        u.set_detail_artwork_y(origin.scroll);
        u.set_detail_open(origin.open);
        u.set_search_open(origin.search);
        u.set_queue_open(origin.queue);
    } else {
        music_feedback::set_playlist(s, u, None, None);
        u.set_detail_open(false);
    }
    refresh_content_models(s, u);
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn links_require_a_canonical_artist_or_a_youtube_song_not_an_uploader_guess() {
        for (url, expected) in [
            ("https://www.youtube.com/watch?v=K4DyBUG242c", true),
            ("https://youtu.be/K4DyBUG242c", true),
            ("https://other.invalid/watch?v=K4DyBUG242c", false),
            ("https://youtube.com/watch?v=bad", false),
            ("fixture.wav", false),
        ] {
            assert_eq!(video_id(url).is_some(), expected);
        }
        assert!(Artist {
            id: "UC1234567890123456789012".into(),
            name: "Band".into()
        }
        .is_valid());
        assert!(!Artist {
            id: "https://other.invalid".into(),
            name: "Band".into()
        }
        .is_valid());
    }
}
