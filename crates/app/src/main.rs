#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]
use serde::{Deserialize, Serialize};
use slint::{ComponentHandle, Model, ModelRc, VecModel};
use std::{
    cell::{Cell, RefCell},
    path::{Path, PathBuf},
    rc::Rc,
    sync::{
        atomic::{AtomicBool, Ordering},
        mpsc, Arc,
    },
    time::{Duration, Instant},
};
use tide_core::{PlaybackCommand, Queue, Track};
mod about_links;
mod app_prompts;
mod artists;
mod artwork;
mod artwork_view;
mod audio_settings;
mod browse_filter;
mod browse_layout;
mod card_navigation;
mod connection;
mod crash_log;
mod crossfade;
mod discord;
mod discovery;
mod generated_drive;
mod history_feedback;
#[cfg(feature = "experimental-jams")]
mod jam;
#[cfg(feature = "experimental-jams")]
mod jam_session;
mod library_browse;
mod library_start;
mod library_view;
mod listening;
mod lyrics;
#[cfg(target_os = "macos")]
mod mac_shell;
mod metadata;
mod music_feedback;
mod native_login;
#[cfg(any(native_shell, test))]
mod output_recovery;
mod performance;
mod platform;
mod playback_feedback;
mod playlist_loading;
mod radio;
mod scroll_stress;
mod search_results;
mod settings_location;
mod settings_store;
mod shortcut_capture;
mod system_artwork;
mod updater;
use playlist_loading::{
    loading_rest, offer_rest, page_note, play_chosen, playable_tracks, set_detail_partial,
    show_partial_playlist, wait_for_rest, PendingPlay,
};
use tide_music::*;

#[derive(Clone, Serialize, Deserialize)]
struct PlaybackBookmark {
    source: String,
    seconds: f64,
}

#[derive(Serialize, Deserialize)]
#[serde(default)]
struct Settings {
    queue: Queue,
    playback_bookmark: Option<PlaybackBookmark>,
    light_mode: bool,
    follow_windows_theme: bool,
    #[serde(default)]
    compact_mode: bool,
    #[serde(default = "enabled_by_default")]
    library_grid: bool,
    #[serde(default = "enabled_by_default")]
    autoplay: bool,
    skip_disliked: bool,
    saved_dislikes: music_feedback::SavedDislikes,
    #[serde(default = "enabled_by_default")]
    check_updates: bool,
    #[serde(default = "enabled_by_default")]
    media_controls: bool,
    close_to_tray: bool,
    #[serde(default)]
    history_feedback: bool,
    #[serde(default)]
    discord_presence: bool,
    #[serde(default = "default_discord_application_id")]
    discord_application_id: String,
    #[serde(default)]
    mini_pinned: bool,
    #[serde(default = "opaque_mini")]
    mini_opacity: u8,
    #[serde(default)]
    shortcuts: [String; 3],
    volume: Option<f64>,
    volume_step_index: i32,
    normalize_volume: bool,
    /// Equalizer preset index; 0 is off.
    equalizer: u8,
    /// Fade songs in and out, like a gentle crossfade.
    fade_transitions: bool,
    /// Crossfade length in seconds, one of `crossfade::LENGTHS`; 0 is off.
    crossfade_seconds: u8,
    /// Exclusive, unprocessed output at full volume.
    bit_perfect: bool,
    audio_device: String,
    repeat: bool,
    /// Most recent search queries, newest first (at most eight).
    recent_searches: Vec<String>,
    /// Songs last played from search results, newest first, for one-press replay.
    recent_picks: Vec<Track>,
    /// Tint the whole window with the playing song's cover.
    tint_window: bool,
    /// Interface animations. On by default; off for reduced motion.
    animations: bool,
    /// How many times Tide has been opened, for the one-time star request.
    launches: u32,
    star_prompt_done: bool,
    discord_prompt_done: bool,
    /// Time of the last crash log the listener was told about.
    crash_seen: u64,
    /// macOS: show a banner when the song changes. Off by default.
    notify_song_change: bool,
    /// Two-finger horizontal swipe over the player changes songs.
    #[serde(default = "enabled_by_default")]
    trackpad_swipe: bool,
    swipe_reversed: bool,
    #[serde(skip)]
    transient: bool,
}
impl Default for Settings {
    fn default() -> Self {
        Self {
            queue: Queue::default(),
            playback_bookmark: None,
            light_mode: false,
            follow_windows_theme: false,
            compact_mode: false,
            library_grid: true,
            autoplay: true,
            skip_disliked: true,
            saved_dislikes: Default::default(),
            check_updates: true,
            media_controls: true,
            close_to_tray: false,
            history_feedback: false,
            discord_presence: false,
            discord_application_id: default_discord_application_id(),
            mini_pinned: false,
            mini_opacity: 100,
            shortcuts: Default::default(),
            volume: None,
            volume_step_index: 1,
            normalize_volume: false,
            equalizer: 0,
            fade_transitions: false,
            crossfade_seconds: 0,
            bit_perfect: false,
            audio_device: "auto".into(),
            repeat: false,
            recent_searches: Vec::new(),
            recent_picks: Vec::new(),
            tint_window: false,
            animations: true,
            launches: 0,
            star_prompt_done: false,
            discord_prompt_done: false,
            crash_seen: 0,
            notify_song_change: false,
            trackpad_swipe: true,
            swipe_reversed: false,
            transient: false,
        }
    }
}
fn default_discord_application_id() -> String {
    discord::APPLICATION_ID.to_owned()
}
fn preferred_light_mode(settings: &Settings) -> bool {
    #[cfg(native_shell)]
    if settings.follow_windows_theme {
        return platform::app_light_theme().unwrap_or(settings.light_mode);
    }
    settings.light_mode
}
fn opaque_mini() -> u8 {
    100
}
fn enabled_by_default() -> bool {
    true
}
#[derive(Clone, Default)]
enum LibraryAction {
    #[default]
    Replace,
    Connect,
    Artist,
    Shuffle {
        intent: u64,
    },
    Preview {
        title: String,
        radio_seed: Option<Track>,
    },
    Related {
        generation: u64,
    },
    Radio {
        seed: String,
        generation: u64,
        replace_upcoming: bool,
    },
}
impl LibraryAction {
    fn shuffle_intent(&self) -> Option<u64> {
        match self {
            Self::Shuffle { intent } => Some(*intent),
            _ => None,
        }
    }

    fn shuffle_is_current(&self, intent: u64) -> bool {
        self.shuffle_intent()
            .is_none_or(|requested| requested == intent)
    }

    fn accepts_response(&self, generation: u64, seed: Option<&str>, autoplay: bool) -> bool {
        match self {
            Self::Radio {
                seed: requested_seed,
                generation: requested_generation,
                replace_upcoming,
            } => {
                *requested_generation == generation
                    && seed == Some(requested_seed.as_str())
                    && (autoplay || *replace_upcoming)
            }
            _ => true,
        }
    }
}
#[derive(Clone, Copy, Debug, PartialEq)]
enum SleepTimer {
    At(Instant),
    EndOfSong,
}

/// Off → 15 → 30 → 45 → 60 minutes → end of this song → off.
fn next_sleep_timer(current: Option<SleepTimer>, now: Instant) -> Option<SleepTimer> {
    let minutes = match current {
        None => 15,
        Some(SleepTimer::At(deadline)) => {
            let left = deadline
                .saturating_duration_since(now)
                .as_secs()
                .div_ceil(60);
            match left {
                0..=15 => 30,
                16..=30 => 45,
                31..=45 => 60,
                _ => return Some(SleepTimer::EndOfSong),
            }
        }
        Some(SleepTimer::EndOfSong) => return None,
    };
    Some(SleepTimer::At(now + Duration::from_secs(minutes * 60)))
}

/// Clears a timed sleep timer whose deadline passed while nothing was playing,
/// so an idle expiry can never pause the next playback session.
fn expire_idle_sleep_timer(
    timer: &mut Option<SleepTimer>,
    active_playback: bool,
    now: Instant,
) -> bool {
    match *timer {
        Some(SleepTimer::At(deadline)) if !active_playback && now >= deadline => {
            *timer = None;
            true
        }
        _ => false,
    }
}

fn sleep_label(timer: Option<SleepTimer>, now: Instant) -> String {
    match timer {
        None => String::new(),
        Some(SleepTimer::EndOfSong) => "End of song".into(),
        Some(SleepTimer::At(deadline)) => format!(
            "{} min",
            deadline
                .saturating_duration_since(now)
                .as_secs()
                .div_ceil(60)
                .max(1)
        ),
    }
}

#[derive(Clone, Copy, PartialEq, Eq)]
enum PlaylistPageRefresh {
    Current,
    Pending,
    // Keep paging disabled on a failed refresh until a fresh page arrives.
    RefreshRequested,
}

struct State {
    music_feedback: music_feedback::Music,
    #[cfg(feature = "experimental-jams")]
    jam: jam::Jam,
    settings: Settings,
    engine: Option<tide_playback::PlaybackHandle>,
    generation: u64,
    playback_intent: u64,
    active_playback: bool,
    /// Unavailable songs passed over since one last played.
    unavailable_skipped: u8,
    load_requested_at: Option<(u64, Instant)>,
    command_error: Option<String>,
    search_generation: u64,
    search_cancel: Arc<AtomicBool>,
    search_worker: Option<std::thread::JoinHandle<()>>,
    provider: Option<tide_provider::Provider>,
    saved_connection: Option<tide_provider::SavedConnection>,
    pending_saved_connection: Option<Option<tide_provider::SavedConnection>>,
    rejected_saved_connection: Option<Option<tide_provider::SavedConnection>>,
    connection_retry: connection::AdoptionRetry,
    connection_resume: Option<(u64, String, f64, bool)>,
    /// The song a Play press chose while the saved account was being verified.
    waiting_play: Option<String>,
    connection_probe: bool,
    cookie_lease: Option<tide_provider::CookieLease>,
    pending_cookie_updates: std::collections::VecDeque<tide_playback::CookieUpdate>,
    cookie_update_retry_at: Option<Instant>,
    cookie_updates_applied: u64,
    cookie_updates_not_applied: u64,
    library_worker: Option<std::thread::JoinHandle<()>>,
    /// The latest page the listener opened while another page was loading.
    queued_library_request: Option<tide_provider::Request>,
    library_cancel: Arc<AtomicBool>,
    library_playlists: Vec<tide_provider::Playlist>,
    library_rest: library_start::Rest,
    library_browse: library_browse::Browse,
    recommendations: Vec<tide_provider::Card>,
    discovery: discovery::Discovery,
    detail_tracks: Vec<Track>,
    detail_playlist_page: Option<tide_provider::Request>,
    detail_playlist_refresh: PlaylistPageRefresh,
    /// `detail_tracks` is only the start of the open playlist: the rest is
    /// still loading, or failed to load. Never act on it as the whole list.
    detail_partial: bool,
    /// What the listener asked to play before the list was complete.
    detail_play_when_complete: Option<PendingPlay>,
    related_tracks: Vec<Track>,
    detail_cover_url: Option<String>,
    /// The playlist or album shown in detail, for "Save to library".
    detail_save_target: Option<String>,
    /// First card on screen in each paged Home shelf (by the shelf's first
    /// recommendation index), so covers load where the listener has scrolled.
    home_shelf_first: std::collections::HashMap<usize, usize>,
    artist_page: artists::Page,
    artist_album_back: Option<artists::AlbumBack>,
    artist_origin: Option<artists::Origin>,
    search_tracks: Vec<Track>,
    search_cards: Vec<tide_provider::Card>,
    search_query: String,
    /// Fetches the page after the results on screen.
    search_next: Option<String>,
    account_error: bool,
    account_verified: bool,
    library_action: LibraryAction,
    library_request: Option<tide_provider::Request>,
    library_retry: Option<(tide_provider::Request, Option<u64>)>,
    radio_requests: radio::RadioRequests,
    /// Songs autoplay added this session, so long listening sessions keep
    /// moving forward instead of circling back to the same picks.
    autoplay_recent: std::collections::VecDeque<String>,
    /// Session-only sleep timer; never persisted.
    sleep_timer: Option<SleepTimer>,
    /// The playlist the queue was started from; autoplay blends its radio.
    queue_context: Option<String>,
    crossfade: crossfade::Crossfade,
    radio_resume_when_ready: bool,
    volume_save_pending: bool,
    detail_art_indices: RefCell<Vec<usize>>,
    queue_art_indices: RefCell<Vec<usize>>,
    artwork: RefCell<artwork::ArtworkCache>,
}

type LibraryResult = Result<tide_provider::Response, String>;
/// Leave the maximized state, then resize on the next event-loop turn: Windows
/// applies the un-maximize asynchronously and would otherwise restore the old
/// size over the requested one.
/// Window size for the mini player: the two-row standard layout, or the
/// one-row small layout. A Jam adds its status line to either.
pub(crate) fn mini_size(u: &AppWindow) -> slint::LogicalSize {
    let jam = if u.get_jam_active() { 34.0 } else { 0.0 };
    if u.get_mini_small() {
        slint::LogicalSize::new(380.0, 80.0 + jam)
    } else {
        slint::LogicalSize::new(700.0, 132.0 + jam)
    }
}

fn resize_after_unmaximize(u: &AppWindow, size: slint::LogicalSize) {
    if !u.window().is_maximized() {
        u.window().set_size(size);
        return;
    }
    u.window().set_maximized(false);
    let weak = u.as_weak();
    slint::Timer::single_shot(Duration::ZERO, move || {
        if let Some(u) = weak.upgrade() {
            u.window().set_size(size);
        }
    });
}

/// Fill the screen. On a Mac this is a plain frame over the usable area,
/// not a native zoom (see `fill_work_area`). Returns whether it took effect.
fn maximize(u: &AppWindow) -> bool {
    #[cfg(all(native_shell, target_os = "macos"))]
    {
        platform::native_view(u.window()).is_some_and(|view| platform::fill_work_area(view).is_ok())
    }
    #[cfg(not(all(native_shell, target_os = "macos")))]
    {
        u.window().set_maximized(true);
        false
    }
}

/// Maximize once the native window exists. A request made before the window
/// is created is dropped, so retry briefly until Windows reports it.
fn maximize_when_ready(u: &AppWindow) {
    fn attempt(weak: slint::Weak<AppWindow>, left: u32) {
        slint::Timer::single_shot(Duration::from_millis(50), move || {
            let Some(u) = weak.upgrade() else { return };
            if u.get_collapsed() || u.get_compact_mode() || u.window().is_maximized() {
                return;
            }
            if maximize(&u) {
                return;
            }
            if left > 0 {
                attempt(u.as_weak(), left - 1);
            }
        });
    }
    attempt(u.as_weak(), 20);
}

/// Return to a remembered window state; unknown state means full screen.
fn restore_window(u: &AppWindow, previous: Option<(bool, slint::LogicalSize)>) {
    match previous {
        Some((false, size)) => u.window().set_size(size),
        _ => {
            maximize(u);
        }
    }
}

fn local_controls_allowed(state: &State) -> bool {
    #[cfg(feature = "experimental-jams")]
    {
        !jam::following(state)
    }
    #[cfg(not(feature = "experimental-jams"))]
    {
        let _ = state;
        true
    }
}
fn zen_profiles_dir() -> Option<PathBuf> {
    #[cfg(target_os = "macos")]
    let profiles = std::env::var_os("HOME")
        .map(|home| PathBuf::from(home).join("Library/Application Support/zen/Profiles"));
    #[cfg(target_os = "linux")]
    let profiles = std::env::var_os("HOME").map(|home| PathBuf::from(home).join(".zen"));
    #[cfg(not(any(target_os = "macos", target_os = "linux")))]
    let profiles =
        std::env::var_os("APPDATA").map(|appdata| PathBuf::from(appdata).join("zen/Profiles"));
    profiles.filter(|path| path.is_dir())
}
async fn select_zen_session(index: i32) -> Option<tide_provider::Request> {
    let mut dialog = rfd::AsyncFileDialog::new()
        .set_title("Connect your Zen session: select cookies.sqlite in your profile")
        .add_filter("Zen cookie database", &["sqlite"])
        .set_file_name("cookies.sqlite");
    if let Some(profiles) = zen_profiles_dir() {
        dialog = dialog.set_directory(profiles);
    }
    dialog
        .pick_file()
        .await
        .map(|database| tide_provider::Request::Connect {
            database: Some(database.path().to_owned()),
            index: index.clamp(0, 9) as u32,
        })
}
// Native pickers run on rfd's COM worker, so the Slint event loop keeps
// advancing the queue and delivering media commands while selection is open.
#[derive(Default)]
struct PickerState {
    busy: Cell<bool>,
    account_revision: Cell<u64>,
}
impl PickerState {
    fn cancel_account(&self) {
        self.account_revision
            .set(self.account_revision.get().wrapping_add(1));
    }
}
struct PickerPermit(Rc<PickerState>);
impl Drop for PickerPermit {
    fn drop(&mut self) {
        self.0.busy.set(false);
    }
}
fn spawn_picker(
    busy: &Rc<PickerState>,
    future: impl std::future::Future<Output = ()> + 'static,
) -> Result<(), String> {
    if busy.busy.replace(true) {
        return Err("A file picker is already open".into());
    }
    let permit = PickerPermit(busy.clone());
    slint::spawn_local(async move {
        let _permit = permit;
        future.await;
    })
    .map(|_| ())
    .map_err(|_| "Could not open the file picker".into())
}
fn connect_picker(
    busy: &Rc<PickerState>,
    state: Rc<RefCell<State>>,
    ui: &AppWindow,
    tx: mpsc::SyncSender<LibraryResult>,
) {
    let weak = ui.as_weak();
    let index = ui.get_account_index();
    let revision = busy.account_revision.get();
    let selection = busy.clone();
    let state = Rc::downgrade(&state);
    if let Err(error) = spawn_picker(busy, async move {
        let request = select_zen_session(index).await;
        if selection.account_revision.get() != revision {
            return;
        }
        if let (Some(request), Some(u), Some(state)) = (request, weak.upgrade(), state.upgrade()) {
            if state.borrow().library_worker.is_some() {
                u.set_account_status(
                    "A request is still in progress. Try connecting again.".into(),
                );
                return;
            }
            request_library(&mut state.borrow_mut(), &u, &tx, request);
        }
    }) {
        ui.set_account_status(error.into());
    }
}
const FETCHING_MUSIC: &str = "Fetching YouTube Music…";

fn request_library(
    s: &mut State,
    u: &AppWindow,
    tx: &mpsc::SyncSender<LibraryResult>,
    request: tide_provider::Request,
) {
    request_library_view(s, u, tx, request, None);
}

fn request_library_view(
    s: &mut State,
    u: &AppWindow,
    tx: &mpsc::SyncSender<LibraryResult>,
    request: tide_provider::Request,
    radio_seed: Option<Track>,
) {
    // Writes use the separate account-bound collection worker. Never put them
    // through browsing's automatic/manual retry machinery.
    if matches!(&request, tide_provider::Request::Feedback { .. }) {
        return;
    }
    if !local_controls_allowed(s)
        && !matches!(
            &request,
            tide_provider::Request::Library
                | tide_provider::Request::LibraryStart
                | tide_provider::Request::LibraryAlbums
                | tide_provider::Request::LibraryArtists
                | tide_provider::Request::History
                | tide_provider::Request::Explore
                | tide_provider::Request::Mood { .. }
                | tide_provider::Request::Home
                | tide_provider::Request::Playlist { .. }
                | tide_provider::Request::Album { .. }
                | tide_provider::Request::Liked { .. }
                | tide_provider::Request::Supermix
                | tide_provider::Request::Artist { .. }
                | tide_provider::Request::Artists { .. }
        )
    {
        return;
    }
    if s.library_worker.is_some() || s.pending_saved_connection.is_some() {
        // Latest navigation wins: remember the newest page instead of
        // dropping the click, and open it when the current request finishes.
        if s.pending_saved_connection.is_none() && radio_seed.is_none() && is_navigation(&request) {
            let loading_page = loading_detail_page(s);
            if loading_page
                && s.queued_library_request.is_none()
                && u.get_detail_open()
                && s.library_request
                    .as_ref()
                    .is_some_and(|current| same_page(current, &request))
            {
                // Pressing the page that is already loading changes nothing.
                return;
            }
            // A page the listener is leaving: stop fetching it so the newer
            // one opens as soon as the helper exits.
            if loading_page {
                s.library_cancel.store(true, Ordering::Release);
            }
            s.queued_library_request = Some(request);
        }
        return;
    }
    s.queued_library_request = None;
    let connecting = matches!(
        request,
        tide_provider::Request::Connect { .. } | tide_provider::Request::SwitchAccount { .. }
    );
    let action = match &request {
        tide_provider::Request::Radio { .. } if radio_seed.is_some() => LibraryAction::Preview {
            title: format!("{} Radio", radio_seed.as_ref().unwrap().title),
            radio_seed,
        },
        tide_provider::Request::Connect { .. } | tide_provider::Request::SwitchAccount { .. } => {
            LibraryAction::Connect
        }
        tide_provider::Request::Radio { video_id } => LibraryAction::Radio {
            seed: video_id.clone(),
            generation: s.generation,
            replace_upcoming: false,
        },
        // Autoplay may be seeded by an earlier song the listener chose; the
        // response still belongs to the song playing now.
        tide_provider::Request::Autoplay { video_id, .. } => LibraryAction::Radio {
            seed: current_video_id(s).unwrap_or_else(|| video_id.clone()),
            generation: s.generation,
            replace_upcoming: false,
        },
        tide_provider::Request::PlaylistShuffle { .. } => {
            advance_playback_intent(s, u);
            LibraryAction::Shuffle {
                intent: s.playback_intent,
            }
        }
        tide_provider::Request::Playlist { id, .. } => LibraryAction::Preview {
            radio_seed: None,
            title: s
                .library_playlists
                .iter()
                .find(|p| p.id == *id)
                .map(|p| p.title.clone())
                .or_else(|| {
                    s.recommendations
                        .iter()
                        .chain(s.search_cards.iter())
                        .chain(s.library_browse.cards.iter())
                        .find(|p| p.id == *id)
                        .map(|p| p.title.clone())
                })
                .unwrap_or_else(|| "Playlist".into()),
        },
        tide_provider::Request::Liked { .. } => LibraryAction::Preview {
            radio_seed: None,
            title: "Liked Songs".into(),
        },
        tide_provider::Request::Album { id } => LibraryAction::Preview {
            radio_seed: None,
            title: s
                .recommendations
                .iter()
                .chain(s.library_browse.cards.iter())
                .chain(s.search_cards.iter())
                .chain(&s.artist_page.releases)
                .find(|card| card.id == *id)
                .map(|card| card.title.clone())
                .unwrap_or_else(|| "Album".into()),
        },
        tide_provider::Request::Supermix => LibraryAction::Preview {
            radio_seed: None,
            title: "My Supermix".into(),
        },
        tide_provider::Request::Artist { .. } | tide_provider::Request::Artists { .. } => {
            LibraryAction::Artist
        }
        _ => LibraryAction::Replace,
    };
    let Some(provider) = s
        .provider
        .clone()
        .filter(|p| connecting || p.is_connected())
    else {
        u.set_account_status("Import a local signed-in YouTube Music session first".into());
        return;
    };
    s.library_cancel.store(false, Ordering::Release);
    let paging = u.get_detail_open()
        && !u.get_detail_is_artist()
        && matches!(action, LibraryAction::Preview { .. })
        && s.detail_playlist_page
            .as_ref()
            .is_some_and(|current| same_playlist(current, &request));
    if paging {
        if s.detail_playlist_refresh != PlaylistPageRefresh::Current {
            set_playlist_page_refresh(s, u, PlaylistPageRefresh::RefreshRequested);
        }
        // Keep the previous rows available if the fetch fails.
        u.set_detail_busy(true);
    } else if let LibraryAction::Preview { title, radio_seed } = &action {
        u.set_detail_navigation(
            match &request {
                tide_provider::Request::Liked { .. } => "liked",
                tide_provider::Request::Supermix => "supermix",
                tide_provider::Request::Radio { .. } => "radio",
                tide_provider::Request::Album { .. } => "album",
                _ => "",
            }
            .into(),
        );
        s.detail_save_target = match &request {
            tide_provider::Request::Playlist { id, .. } | tide_provider::Request::Album { id } => {
                Some(id.clone())
            }
            _ => None,
        };
        u.set_detail_saved(false);
        u.set_detail_linkable(
            s.detail_save_target
                .as_deref()
                .and_then(music_feedback::collection_link)
                .is_some(),
        );
        library_start::update_savable(s, u);
        let cover_id = match &request {
            tide_provider::Request::Playlist { id, .. } | tide_provider::Request::Album { id } => {
                Some(id.as_str())
            }
            tide_provider::Request::Supermix => Some("supermix"),
            _ => None,
        };
        s.detail_cover_url = cover_id.and_then(|id| {
            s.library_playlists
                .iter()
                .find(|item| item.id == id)
                .and_then(|item| item.artwork_url.clone())
                .or_else(|| {
                    s.recommendations
                        .iter()
                        .chain(&s.library_browse.cards)
                        .chain(&s.search_cards)
                        .chain(&s.artist_page.releases)
                        .find(|item| item.id == id)
                        .and_then(|item| item.artwork_url.clone())
                })
        });
        u.set_detail_has_cover(cover_id.is_some());
        u.set_detail_cover_variant(artwork::fallback_variant(cover_id.unwrap_or_default()));
        u.set_detail_cover(slint::Image::default());
        u.set_has_detail_tint(false);
        music_feedback::set_playlist(s, u, None, None);
        s.artist_origin = None;
        s.artist_album_back = None;
        u.set_detail_is_artist(false);
        u.set_detail_note(
            if radio_seed.is_some() {
                "Preview this mix, then press Play or choose a song to start listening."
            } else {
                ""
            }
            .into(),
        );
        s.detail_playlist_page = None;
        set_playlist_page_refresh(s, u, PlaylistPageRefresh::Current);
        set_detail_partial(s, u, false);
        u.set_previous_page(false);
        u.set_next_page(false);
        s.detail_tracks.clear();
        u.set_detail_title(title.clone().into());
        u.set_detail_artwork_y(0.0);
        u.set_detail_open(true);
        u.set_detail_busy(true);
        // Keep search underneath collection details so Back restores its results.
        u.set_detail_rows(ModelRc::new(VecModel::default()));
    }
    if matches!(action, LibraryAction::Artist) {
        u.set_detail_busy(true);
    }
    s.library_action = action;
    s.library_request = Some(request.clone());
    let cancel = s.library_cancel.clone();
    let tx = tx.clone();
    u.set_home_refreshing(matches!(request, tide_provider::Request::Home));
    u.set_account_busy(true);
    u.set_account_status(
        if connecting {
            "Verifying your selected YouTube Music account…"
        } else {
            FETCHING_MUSIC
        }
        .into(),
    );
    s.library_worker = Some(std::thread::spawn(move || {
        // The channel holds both replies: the next request starts only after
        // this one's final reply was received.
        let mut partial = |response| {
            let _ = tx.try_send(Ok(response));
        };
        let result = provider.execute_with_partial(request, cancel, Some(&mut partial));
        let _ = tx.try_send(result);
    }));
}

/// The first visible cards, in screen order, that may show a large cover:
/// never more than the large-cover cache holds.
fn feature_slots(visible: &[usize], eligible: impl Fn(usize) -> bool, enabled: bool) -> Vec<usize> {
    if !enabled {
        return Vec::new();
    }
    let mut ordered: Vec<usize> = visible.iter().copied().filter(|&i| eligible(i)).collect();
    ordered.sort_unstable();
    ordered.truncate(artwork::FEATURE_CAPACITY);
    ordered
}

/// Requests that only show a page; a newer one makes an older one irrelevant.
fn is_navigation(request: &tide_provider::Request) -> bool {
    use tide_provider::Request::*;
    matches!(
        request,
        Library
            | LibraryStart
            | LibraryAlbums
            | LibraryArtists
            | History
            | Explore
            | Mood { .. }
            | Album { .. }
            | Playlist { .. }
            | Liked { .. }
            | Supermix
            | Home
            | Artist { .. }
            | Artists { .. }
    )
}

fn same_playlist(current: &tide_provider::Request, next: &tide_provider::Request) -> bool {
    use tide_provider::Request::{Liked, Playlist};
    match (current, next) {
        (Liked { .. }, Liked { .. }) => true,
        (Playlist { id: a, .. }, Playlist { id: b, .. }) => a == b,
        _ => false,
    }
}

/// The in-flight request only shows a detail page, so a newer page replaces it.
fn loading_detail_page(s: &State) -> bool {
    s.library_worker.is_some()
        && matches!(
            s.library_action,
            LibraryAction::Preview {
                radio_seed: None,
                ..
            } | LibraryAction::Artist
        )
        && s.library_request.as_ref().is_some_and(is_navigation)
}

fn same_page(current: &tide_provider::Request, next: &tide_provider::Request) -> bool {
    use tide_provider::Request::{Album, Liked, Playlist, Supermix};
    match (current, next) {
        (Playlist { id: a, page: x }, Playlist { id: b, page: y }) => a == b && x == y,
        (Liked { page: x }, Liked { page: y }) => x == y,
        (Album { id: a }, Album { id: b }) => a == b,
        (Supermix, Supermix) => true,
        _ => false,
    }
}

fn is_playlist_page(request: &tide_provider::Request, playlist_id: &str) -> bool {
    matches!(request, tide_provider::Request::Playlist { id, .. } if id == playlist_id)
}

fn set_playlist_page_refresh(s: &mut State, u: &AppWindow, refresh: PlaylistPageRefresh) {
    s.detail_playlist_refresh = refresh;
    u.set_detail_page_stale(refresh != PlaylistPageRefresh::Current);
}

fn detail_collection_shuffle(s: &State, u: &AppWindow) -> bool {
    !u.get_detail_is_artist()
        && s.detail_playlist_page.is_some()
        && (u.get_previous_page() || u.get_next_page())
}

/// The song autoplay continues from: the most recent one the listener picked
/// themselves, like YouTube Music's Up next, so recommendations don't drift
/// one recommended song at a time.
fn autoplay_seed(s: &State) -> Option<String> {
    let current = s.settings.queue.current?;
    s.settings
        .queue
        .tracks
        .get(..=current)?
        .iter()
        .rev()
        .find(|track| !track.recommended)
        .and_then(|track| source_video_id(&track.source))
}

/// Songs autoplay must not offer again: everything still queued or played,
/// plus what it already added this session.
fn autoplay_exclusions(s: &State) -> Vec<String> {
    let mut seen = std::collections::HashSet::new();
    s.settings
        .queue
        .tracks
        .iter()
        .filter_map(|track| source_video_id(&track.source))
        .chain(s.autoplay_recent.iter().cloned())
        .filter(|id| seen.insert(id.clone()))
        .take(400)
        .collect()
}

fn current_video_id(s: &State) -> Option<String> {
    let track = s
        .settings
        .queue
        .current
        .and_then(|index| s.settings.queue.tracks.get(index))?;
    source_video_id(&track.source)
}

fn source_video_id(source: &str) -> Option<String> {
    // One parser for song identity, artist links and menu keys.
    artists::video_id(source)
}
fn song_row_key(source: &str) -> slint::SharedString {
    match artists::video_id_cow(source) {
        Some(id) => id.as_ref().into(),
        None => source.into(),
    }
}
fn request_radio(s: &mut State, u: &AppWindow, tx: &mpsc::SyncSender<LibraryResult>, force: bool) {
    if !local_controls_allowed(s) {
        return;
    }
    if s.library_worker.is_some()
        || s.pending_saved_connection.is_some()
        || !s.account_verified
        || (!force && !s.settings.autoplay)
    {
        return;
    }
    let Some(index) = s.settings.queue.current else {
        return;
    };
    let Some(upcoming) = s.settings.queue.tracks.get(index.saturating_add(1)..) else {
        return;
    };
    if !force
        && (!s.radio_requests.ready_now(s.generation)
            || upcoming
                .iter()
                .filter(|track| !skip_disliked(s, track))
                .take(3)
                .count()
                > 2
            || upcoming
                .iter()
                .any(|track| !track.recommended && !skip_disliked(s, track)))
    {
        return;
    }
    let Some(seed) = current_video_id(s) else {
        return;
    };
    if force {
        s.radio_requests.reset();
    }
    s.radio_requests.started(s.generation);
    let request = if force {
        tide_provider::Request::Radio { video_id: seed }
    } else {
        tide_provider::Request::Autoplay {
            video_id: autoplay_seed(s).unwrap_or(seed),
            exclude: autoplay_exclusions(s),
            playlist_id: s.queue_context.clone(),
        }
    };
    request_library(s, u, tx, request);
    if force {
        if let LibraryAction::Radio {
            replace_upcoming, ..
        } = &mut s.library_action
        {
            *replace_upcoming = true;
        }
    }
}

fn require_reconnect(s: &mut State, u: &AppWindow) {
    tide_playback::session_trace("YouTube rejected the session");
    s.library_retry = None;
    s.library_rest.stop();
    s.account_verified = false;
    s.radio_resume_when_ready = false;
    s.account_error = true;
    u.set_account_verified(false);
    u.set_error_is_account(true);
    u.set_error_retryable(false);
    u.set_playback_error_action("".into());
    u.set_error_message("Reconnect your YouTube Music account".into());
    u.set_account_status(if u.get_native_login_available() {
        "Your session was rejected. Use Sign in with Google to reconnect the same Music profile."
    } else {
        "Your session was rejected. Reconnect using the browser companion and the same Music profile."
    }.into());
}

fn library_failure(s: &mut State, u: &AppWindow, authentication: bool) {
    if !s.library_action.shuffle_is_current(s.playback_intent)
        || !s.library_action.accepts_response(
            s.generation,
            current_video_id(s).as_deref(),
            s.settings.autoplay,
        )
    {
        return;
    }
    u.set_playback_error_action("".into());
    // Candidate verification does not replace the encrypted session on failure.
    // Keep the previously verified account and its playback intact.
    if matches!(s.library_action, LibraryAction::Connect) && s.account_verified {
        u.set_account_status(
            "Selected account could not be verified. Your connected account is unchanged.".into(),
        );
        return;
    }
    // A held Play press ends with the account check it was waiting for.
    let waited = library_start::drop_play(s, u);
    if authentication {
        require_reconnect(s, u);
        return;
    }
    if waited {
        library_start::report_unverified(s, u);
        u.set_account_status("Request failed; check your connection and retry".into());
        return;
    }
    if let LibraryAction::Radio { generation, .. } = &s.library_action {
        if *generation != s.generation {
            return;
        }
        s.library_retry = None;
        if s.radio_requests.failed(Instant::now()) {
            u.set_account_status(
                "Recommendations unavailable temporarily; retrying shortly".into(),
            );
            if s.radio_resume_when_ready {
                u.set_status_text("Reconnecting recommendations…".into());
            }
            return;
        }
        s.radio_resume_when_ready = false;
        s.account_error = false;
        u.set_error_is_account(false);
        u.set_error_retryable(true);
        u.set_error_message("Recommendations unavailable. Retry to continue.".into());
    } else if matches!(s.library_action, LibraryAction::Connect) {
        s.library_retry = None;
        s.account_error = true;
        u.set_error_is_account(true);
        u.set_error_retryable(false);
        u.set_error_message(
            "Account verification failed temporarily. Open Account to retry.".into(),
        );
    } else {
        s.library_retry = s
            .library_request
            .as_ref()
            .and_then(content_retry_request)
            .map(|request| (request, s.library_action.shuffle_intent()));
        s.account_error = false;
        u.set_error_is_account(false);
        u.set_error_retryable(s.library_retry.is_some());
        let rest_failed = s.detail_partial
            && matches!((&s.library_request, &s.detail_playlist_page),
                (Some(request), Some(shown)) if same_page(request, shown));
        if rest_failed {
            offer_rest(s, u);
        } else {
            u.set_error_message(content_failure_message(s.library_request.as_ref()).into());
        }
    }
    u.set_account_status("Request failed; check your connection and retry".into());
}

// A browsing failure must name its own operation, rather than suggesting that
// the whole music service, current playback or Jam membership failed.
fn content_failure_message(request: Option<&tide_provider::Request>) -> &'static str {
    match request {
        Some(tide_provider::Request::Home) => {
            "Couldn't refresh Home recommendations. Retry to refresh them."
        }
        Some(tide_provider::Request::Library | tide_provider::Request::LibraryStart) => {
            "Couldn't refresh your Library. Retry to refresh it."
        }
        Some(tide_provider::Request::LibraryAlbums) => {
            "Couldn't load saved albums. Retry to refresh them."
        }
        Some(tide_provider::Request::LibraryArtists) => {
            "Couldn't load your artists. Retry to refresh them."
        }
        Some(tide_provider::Request::Explore | tide_provider::Request::Mood { .. }) => {
            "Couldn't load Explore. Retry to refresh this selection."
        }
        Some(tide_provider::Request::History) => {
            "Couldn't load listening history. Retry to refresh it."
        }
        Some(
            tide_provider::Request::Playlist { .. }
            | tide_provider::Request::Liked { .. }
            | tide_provider::Request::PlaylistShuffle { .. }
            | tide_provider::Request::Supermix,
        ) => "Couldn't load this playlist. Retry to load its songs.",
        Some(tide_provider::Request::Artist { .. } | tide_provider::Request::Artists { .. }) => {
            "Couldn't load this artist page. Retry to load it."
        }
        Some(tide_provider::Request::Album { .. }) => {
            "Couldn't load this album. Retry to load its songs."
        }
        _ => "Couldn't refresh this music view. Check your connection and retry.",
    }
}

fn content_retry_request(request: &tide_provider::Request) -> Option<tide_provider::Request> {
    match request {
        tide_provider::Request::Library
        | tide_provider::Request::LibraryStart
        | tide_provider::Request::LibraryAlbums
        | tide_provider::Request::LibraryArtists
        | tide_provider::Request::History
        | tide_provider::Request::Explore
        | tide_provider::Request::Mood { .. }
        | tide_provider::Request::Home
        | tide_provider::Request::Playlist { .. }
        | tide_provider::Request::PlaylistShuffle { .. }
        | tide_provider::Request::Album { .. }
        | tide_provider::Request::Supermix
        | tide_provider::Request::Liked { .. }
        | tide_provider::Request::Artist { .. }
        | tide_provider::Request::Artists { .. } => Some(request.clone()),
        // Account selection needs explicit account UI; radio retries must retain
        // their generation and seed checks through request_radio.
        _ => None,
    }
}

/// Keep a sign-in that was renewed while the last song played. Nothing runs
/// after this, so a busy session file gets quick retries.
fn save_final_cookies(s: &State, updates: impl IntoIterator<Item = tide_playback::CookieUpdate>) {
    let Some(provider) = &s.provider else { return };
    if s.saved_connection.is_none() || s.pending_saved_connection.is_some() {
        return;
    }
    // Another Tide may hold the session file. Quitting must stay quick.
    let deadline = Instant::now() + Duration::from_millis(1500);
    for update in updates {
        while provider
            .merge_playback_cookies(update.account_index, update.baseline(), update.updated())
            .is_err()
        {
            if Instant::now() >= deadline {
                return;
            }
            std::thread::sleep(Duration::from_millis(50));
        }
    }
}

fn sync_playback_cookies(s: &mut State) -> bool {
    if s.library_worker.is_some()
        || s.pending_saved_connection.is_some()
        || s.cookie_update_retry_at
            .is_some_and(|at| Instant::now() < at)
    {
        return false;
    }
    let (Some(provider), Some(engine), Some(connection)) =
        (&s.provider, &s.engine, &s.saved_connection)
    else {
        return false;
    };
    if s.pending_cookie_updates.is_empty() {
        s.pending_cookie_updates
            .extend(s.crossfade.take_cookie_updates());
        s.pending_cookie_updates
            .extend(engine.take_cookie_updates());
    }
    if s.pending_cookie_updates.is_empty() && s.cookie_update_retry_at.is_none() {
        return false;
    }
    let mut refresh_needed = s.cookie_update_retry_at.is_some();
    let mut session_updated = false;
    while let Some(update) = s.pending_cookie_updates.front() {
        match provider.merge_playback_cookies(
            update.account_index,
            update.baseline(),
            update.updated(),
        ) {
            Ok(changed) => {
                refresh_needed |= changed;
                session_updated |= changed;
                if changed {
                    s.cookie_updates_applied = s.cookie_updates_applied.saturating_add(1);
                    tide_playback::session_trace("renewal saved");
                } else {
                    tide_playback::session_trace("renewal not needed or older than the saved one");
                    s.cookie_updates_not_applied = s.cookie_updates_not_applied.saturating_add(1);
                }
                s.pending_cookie_updates.pop_front();
            }
            Err(_) => {
                // Keep the bounded credential batch for the next attempt;
                // transient file sharing must not silently discard rotation.
                s.cookie_update_retry_at = Some(Instant::now() + Duration::from_secs(2));
                return session_updated;
            }
        }
    }
    if let Some(lease) = s.cookie_lease.as_ref().filter(|_| refresh_needed) {
        if provider
            .refresh_cookie_lease_for_connection(lease, connection)
            .is_err()
        {
            s.cookie_update_retry_at = Some(Instant::now() + Duration::from_secs(2));
            return session_updated;
        }
    }
    s.cookie_update_retry_at = None;
    session_updated
}

fn stage_saved_connection(
    s: &mut State,
    u: &AppWindow,
    saved: Option<tide_provider::SavedConnection>,
) {
    #[cfg(feature = "experimental-jams")]
    jam::account_changing(s, u);
    s.rejected_saved_connection = None;
    s.connection_retry = connection::AdoptionRetry::new();
    library_start::drop_play(s, u);
    s.library_rest.stop();
    s.library_cancel.store(true, Ordering::Release);
    s.queued_library_request = None;
    s.pending_saved_connection = Some(saved.clone());
    s.library_retry = None;
    s.library_request = None;
    s.pending_cookie_updates.clear();
    s.radio_requests.reset();
    s.library_playlists.clear();
    library_browse::reset(s, u);
    search_results::invalidate(s, u);
    s.recommendations.clear();
    s.discovery.clear();
    s.detail_tracks.clear();
    set_detail_partial(s, u, false);
    s.detail_playlist_page = None;
    set_playlist_page_refresh(s, u, PlaylistPageRefresh::Current);
    s.detail_cover_url = None;
    u.set_forward_collection(false);
    s.artist_origin = None;
    u.set_artist_picker_open(false);
    u.set_artist_choices(ModelRc::new(VecModel::default()));
    s.artwork.borrow_mut().clear();
    u.set_detail_open(false);
    u.set_detail_busy(false);
    u.set_detail_rows(ModelRc::new(VecModel::default()));
    // Account indices are local to a browser profile; matching indices alone
    // cannot prove this is the same Google identity. Reverify and discard old
    // account recommendations even when the active audio engine can be reused.
    s.account_verified = false;
    u.set_account_verified(false);
    s.settings.queue.remove_autoplay_upcoming();
    refresh(u, s);
    refresh_library_models(s, u);
    u.set_account_connected(saved.is_some());
    u.set_account_busy(true);
    u.set_account_name(
        if saved.is_some() {
            "Verifying account…"
        } else {
            ""
        }
        .into(),
    );
    u.set_account_status("Applying the saved account connection…".into());
}

fn adoption_failed(s: &mut State, u: &AppWindow, saved: Option<tide_provider::SavedConnection>) {
    if s.connection_retry.failed() {
        s.pending_saved_connection = Some(saved);
        u.set_account_status("Saved account storage is busy; retrying shortly…".into());
    } else {
        s.rejected_saved_connection = Some(saved);
        u.set_account_busy(false);
        u.set_home_refreshing(false);
        u.set_account_status(
            "Could not apply the saved connection. Refresh Library to retry.".into(),
        );
    }
}
fn stage_current_saved_connection(s: &mut State, u: &AppWindow) {
    // A successful import may already have been superseded by another Tide
    // instance. Adopt the current descriptor through the same guarded path as
    // browser imports, retaining active audio and the user's transport intent.
    let saved = s
        .provider
        .as_ref()
        .map(|provider| provider.saved_connection())
        .transpose();
    let saved = match saved {
        Ok(saved) => saved.flatten(),
        // Adoption rereads storage and has bounded retries for a busy file.
        Err(_) => s.saved_connection.clone(),
    };
    stage_saved_connection(s, u, saved);
}
fn remember_connection_resume(s: &mut State, engine_replaced: bool) {
    let Some(track) = s
        .settings
        .queue
        .current
        .and_then(|index| s.settings.queue.tracks.get(index))
    else {
        s.connection_resume = None;
        return;
    };
    // A second import can arrive while the replacement account is being
    // verified. Preserve any newer pause/seek intent recorded in that gap.
    if s.connection_resume
        .as_ref()
        .is_some_and(|(generation, source, _, _)| {
            *generation == s.generation && *source == track.source
        })
    {
        return;
    }
    s.connection_resume = s
        .engine
        .as_ref()
        .map(|engine| engine.snapshot())
        .filter(|snapshot| snapshot.error.is_some() || (engine_replaced && s.active_playback))
        .map(|snapshot| {
            (
                s.generation,
                track.source.clone(),
                snapshot.position,
                snapshot.paused,
            )
        });
}

fn adopt_saved_connection(s: &mut State, u: &AppWindow, tx: &mpsc::SyncSender<LibraryResult>) {
    if !s.connection_retry.ready() {
        return;
    }
    let Some(saved) = s.pending_saved_connection.take() else {
        return;
    };
    // Read again after cancelling any old helper: a later import may have won.
    let current = s
        .provider
        .as_ref()
        .map(|p| p.saved_connection())
        .transpose();
    let Ok(current) = current else {
        adoption_failed(s, u, saved);
        return;
    };
    let current = current.flatten();
    if current != saved {
        stage_saved_connection(s, u, current);
        return;
    }
    let reuse = connection::same_identity(&s.saved_connection, &saved)
        && s.engine.is_some()
        && s.cookie_lease.is_some();
    if reuse {
        let refreshed = match (&s.provider, &s.cookie_lease, &saved) {
            (Some(provider), Some(lease), Some(connection)) => {
                provider.refresh_cookie_lease_for_connection(lease, connection)
            }
            _ => Err("Saved playback connection unavailable".into()),
        };
        if refreshed.is_err() {
            adoption_failed(s, u, saved);
            return;
        }
        if let Some(engine) = &s.engine {
            let _ = engine.prepare_next(None);
        }
        remember_connection_resume(s, false);
        s.saved_connection = saved.clone();
        s.account_error = false;
        u.set_error_is_account(false);
        u.set_error_message("".into());
    } else {
        remember_connection_resume(s, true);
        if saved.is_none() {
            s.connection_resume = None;
        }
        if !configure_account_playback(s, u) {
            adoption_failed(s, u, saved);
            return;
        }
        if s.saved_connection != saved {
            stage_saved_connection(s, u, s.saved_connection.clone());
            return;
        }
    }
    u.set_account_busy(false);
    u.set_home_refreshing(false);
    u.set_account_index(
        saved
            .as_ref()
            .map_or(0, |connection| connection.account_index as i32),
    );
    if saved.is_some() {
        request_library(s, u, tx, tide_provider::Request::LibraryStart);
    } else {
        s.connection_resume = None;
        u.set_account_status("Disconnected · the saved session was removed".into());
    }
}

fn configure_account_playback(s: &mut State, u: &AppWindow) -> bool {
    #[cfg(feature = "experimental-jams")]
    jam::account_changing(s, u);
    library_start::drop_play(s, u);
    s.library_rest.stop();
    s.discovery.clear();
    let connection = s
        .provider
        .as_ref()
        .map(|p| p.playback_connection())
        .transpose();
    let (saved_connection, lease) = match connection {
        Ok(value) => value.unwrap_or((None, None)),
        Err(error) => {
            report_error(s, u, error);
            return false;
        }
    };
    let account_index = saved_connection.as_ref().map_or(0, |c| c.account_index);
    s.saved_connection = saved_connection;
    s.library_request = None;
    s.library_retry = None;
    s.pending_cookie_updates.clear();
    s.cookie_update_retry_at = None;
    drop(std::mem::take(&mut s.crossfade));
    s.engine.take(); // Drop/join helpers before releasing their cookie lease.
    s.cookie_updates_applied = 0;
    s.cookie_updates_not_applied = 0;
    s.cookie_lease.take();
    s.active_playback = false;
    s.radio_resume_when_ready = false;
    s.radio_requests.reset();
    s.detail_tracks.clear();
    set_detail_partial(s, u, false);
    s.detail_playlist_page = None;
    set_playlist_page_refresh(s, u, PlaylistPageRefresh::Current);
    s.detail_cover_url = None;
    u.set_forward_collection(false);
    s.artist_origin = None;
    u.set_artist_picker_open(false);
    u.set_artist_choices(ModelRc::new(VecModel::default()));
    u.set_detail_open(false);
    u.set_detail_busy(false);
    u.set_detail_title("".into());
    u.set_detail_rows(ModelRc::new(VecModel::default()));
    s.artwork.borrow_mut().clear();
    s.account_verified = false;
    u.set_account_verified(false);
    s.account_error = false;
    u.set_error_is_account(false);
    u.set_error_message("".into());
    u.set_paused(true);
    u.set_position(0.0);
    u.set_duration(0.0);
    u.set_status_text("Ready".into());
    let start = if s.connection_probe {
        tide_playback::start_connection_probe
    } else {
        tide_playback::start_with_account
    };
    let result = start(
        lease.as_ref().map(|l| l.path().to_path_buf()),
        account_index,
    );
    s.cookie_lease = lease;
    match result {
        Ok(engine) => {
            s.engine = Some(engine);
            audio_settings::apply(s, u);
            s.command_error = None;
            send(s, u, PlaybackCommand::SetVolume(u.get_volume() as f64));
            true
        }
        Err(error) => {
            report_error(s, u, error);
            false
        }
    }
}

/// Your own playlists first, then ones you saved, then Blends and automatic
/// mixes. Liked Music and system lists (episodes, saved shorts) are dropped:
/// Liked Songs has its own entry. YouTube Music's order is kept in each group.
fn order_library(playlists: Vec<tide_provider::Playlist>) -> Vec<tide_provider::Playlist> {
    let mut playlists: Vec<_> = playlists
        .into_iter()
        .filter(|p| !matches!(p.id.as_str(), "LM" | "SE" | "SS"))
        .collect();
    playlists.sort_by_key(library_group);
    playlists
}

/// 0: owned, 1: saved playlists, 2: Blends and generated mixes.
fn library_group(p: &tide_provider::Playlist) -> u8 {
    if !p.id.starts_with("PL") && !p.id.starts_with("VL") {
        2
    } else if p.owned {
        0
    } else {
        1
    }
}

/// How many playlists the sidebar lists: real playlists, not mixes.
fn sidebar_playlist_count(s: &State) -> usize {
    s.library_playlists
        .iter()
        .take_while(|p| library_group(p) < 2)
        .count()
}

/// Matches `SidebarCollection` in the interface.
const SIDEBAR_ROW_HEIGHT: f32 = 52.0;
/// The first playlists, shown at the top of Home.
const HOME_SHORTCUTS: usize = 12;

fn refresh_library_models(s: &State, u: &AppWindow) {
    let mut artwork = s.artwork.borrow_mut();
    let metrics = u.global::<LayoutMetrics>();
    let row_height = metrics.get_browse_row_height();
    let tile_height = metrics.get_library_tile_height();
    let compact_height = metrics.get_home_compact_height();
    let pick_height = metrics.get_home_pick_height();
    let home_row_gap = metrics.get_home_row_gap();
    let home_heading_height = metrics.get_home_heading_height();
    artwork.set_sizes(
        u.global::<LayoutMetrics>().get_cover_side(),
        u.window().scale_factor(),
    );
    let library_open = u.get_library_open();
    let library_section = u.get_library_section();
    let detail_open = u.get_detail_open();
    let search_open = u.get_search_open();
    let home_visible = u.get_home_artwork_visible();
    let columns = u.get_library_columns().max(1) as usize;
    let library_tiles = u.get_library_tiles();
    let library_filter = u.get_library_filter().to_string();
    let playlist_order = library_view::order(
        s.library_playlists
            .iter()
            .map(|p| (p.title.as_str(), p.subtitle.as_str())),
        &library_filter,
        u.get_library_sort(),
    );
    let playlist_positions = artwork_view::grid_visible_range(
        u.get_library_artwork_y() + u.get_library_artwork_lead(),
        u.get_library_artwork_height(),
        playlist_order.len(),
        columns,
        if u.get_library_tiles() {
            tile_height
        } else {
            row_height
        },
    );
    let labels: Vec<String> = s
        .recommendations
        .iter()
        .map(|p| {
            if p.shelf.trim().is_empty() {
                "Recommended for you".to_owned()
            } else {
                p.shelf.clone()
            }
        })
        .collect();
    let home_groups = browse_layout::home_groups(&labels, u.get_home_columns().max(1) as usize);
    // Home scrolls as one page: the shelves start below its header.
    let visible_groups = artwork_view::visible_range(
        u.get_home_artwork_y() + u.get_home_header_height(),
        u.get_home_artwork_height(),
        home_groups.iter().map(|g| {
            (match g.layout {
                browse_layout::Layout::Compact => compact_height,
                browse_layout::Layout::Tiles => tile_height,
                browse_layout::Layout::Picks => pick_height,
            }) + home_row_gap
                + if g.title.is_empty() {
                    0.0
                } else {
                    home_heading_height
                }
        }),
    );
    let home_images = artwork_view::group_image_range(&home_groups, visible_groups, |start| {
        s.home_shelf_first.get(&start).copied().unwrap_or(0)
    });
    let home_rows: std::collections::HashSet<usize> = home_groups
        .iter()
        .filter(|g| matches!(g.layout, browse_layout::Layout::Compact))
        .flat_map(|g| g.start..g.start + g.count)
        .collect();
    u.set_home_browse_rows(update_model(
        u.get_home_browse_rows(),
        home_groups
            .iter()
            .map(|g| HomeBrowseRow {
                start: g.start as i32,
                count: g.count as i32,
                title: g.title.clone().into(),
                layout: match g.layout {
                    browse_layout::Layout::Compact => "compact",
                    browse_layout::Layout::Tiles => "tiles",
                    browse_layout::Layout::Picks => "picks",
                }
                .into(),
            })
            .collect(),
    ));
    let playlist_images: std::collections::HashSet<usize> = playlist_positions
        .map(|position| playlist_order[position])
        .collect();
    u.set_library_order(update_model(
        u.get_library_order(),
        playlist_order.iter().map(|&index| index as i32).collect(),
    ));
    // Downloads start in the order asked for, so the page comes before the
    // sidebar, which loads far more covers than it shows at once.
    if home_visible {
        let shortcuts = s.library_playlists.iter().take(HOME_SHORTCUTS);
        for url in shortcuts.filter_map(|p| p.artwork_url.as_deref()) {
            artwork.get_or_request_row(url);
        }
    }
    // A fixed set of at most FEATURE_CAPACITY cards gets the large cover; the
    // rest always use thumbnails. Otherwise more large covers than the cache
    // holds evict each other on every refresh and the cards keep swapping
    // between the large and the thumbnail rendition, which reads as jitter.
    let featured: Vec<usize> = feature_slots(
        &home_images,
        |index| {
            s.recommendations
                .get(index)
                .is_some_and(|p| p.featured_artwork_url.is_some() && p.kind != "song")
        },
        u.get_home_columns() >= 3 && home_visible,
    );
    let mut home_covers = std::collections::HashMap::new();
    if home_visible {
        let columns = u.get_home_columns().max(1) as usize;
        for index in artwork_view::shown_cards_first(&home_groups, &home_images, columns) {
            let Some(p) = s.recommendations.get(index) else {
                continue;
            };
            let large = p
                .featured_artwork_url
                .as_deref()
                .filter(|_| featured.contains(&index))
                .map(|url| artwork.get_or_request_feature(url))
                .unwrap_or_default();
            let cover = if large.size().width > 1 {
                large
            } else {
                p.artwork_url
                    .as_deref()
                    .map(|url| {
                        if home_rows.contains(&index) {
                            artwork.get_or_request_row(url)
                        } else {
                            artwork.get_or_request(url)
                        }
                    })
                    .unwrap_or_default()
            };
            home_covers.insert(index, cover);
        }
    }
    let cards: Vec<RecommendationRow> = s
        .recommendations
        .iter()
        .enumerate()
        .map(|(index, p)| RecommendationRow {
            id: p.id.clone().into(),
            cover_variant: artwork::fallback_variant(&p.id),
            title: p.title.clone().into(),
            subtitle: p.subtitle.clone().into(),
            kind: p.kind.clone().into(),
            shelf: p.shelf.clone().into(),
            artwork: home_covers.remove(&index).unwrap_or_else(|| {
                p.artwork_url
                    .as_deref()
                    .map(|url| {
                        if home_rows.contains(&index) {
                            artwork.cached_row(url)
                        } else {
                            artwork.cached(url)
                        }
                    })
                    .unwrap_or_default()
            }),
        })
        .collect();
    u.set_recommendations(update_model(u.get_recommendations(), cards));
    let columns = u.get_library_browse_columns().max(1) as usize;
    let card_order = library_view::order(
        s.library_browse
            .cards
            .iter()
            .map(|c| (c.title.as_str(), c.subtitle.as_str())),
        &library_filter,
        // History keeps its listening order.
        if library_section == 3 {
            library_view::SORT_RECENT
        } else {
            u.get_library_sort()
        },
    );
    let card_positions = artwork_view::grid_visible_range(
        u.get_library_artwork_y() + u.get_library_artwork_lead(),
        u.get_library_artwork_height(),
        card_order.len(),
        columns,
        if u.get_library_tiles() && library_section != 3 {
            tile_height
        } else {
            row_height
        },
    );
    let images: std::collections::HashSet<usize> = card_positions
        .map(|position| card_order[position])
        .collect();
    u.set_library_card_order(update_model(
        u.get_library_card_order(),
        card_order.iter().map(|&index| index as i32).collect(),
    ));
    let show_library_cards = library_open && library_section > 0 && !detail_open && !search_open;
    let cards = s
        .library_browse
        .cards
        .iter()
        .enumerate()
        .map(|(index, card)| RecommendationRow {
            id: card.id.clone().into(),
            title: card.title.clone().into(),
            subtitle: card.subtitle.clone().into(),
            shelf: card.shelf.clone().into(),
            kind: card.kind.clone().into(),
            cover_variant: artwork::fallback_variant(&card.id),
            artwork: card
                .artwork_url
                .as_deref()
                .filter(|_| show_library_cards)
                .map(|url| {
                    let rows = !library_tiles || library_section == 3;
                    match (images.contains(&index), rows) {
                        (true, true) => artwork.get_or_request_row(url),
                        (true, false) => artwork.get_or_request(url),
                        (false, true) => artwork.cached_row(url),
                        (false, false) => artwork.cached(url),
                    }
                })
                .unwrap_or_default(),
        })
        .collect();
    u.set_library_cards(update_model(u.get_library_cards(), cards));
    let sidebar_count = sidebar_playlist_count(s);
    if u.get_sidebar_playlist_count() != sidebar_count as i32 {
        u.set_sidebar_playlist_count(sidebar_count as i32);
    }
    let show_library_playlists =
        library_open && library_section == 0 && !detail_open && !search_open;
    let sidebar_images = if u.get_sidebar_artwork_visible() {
        artwork_view::uniform_visible_range(
            u.get_sidebar_artwork_y(),
            u.get_sidebar_artwork_height(),
            sidebar_count,
            SIDEBAR_ROW_HEIGHT,
        )
    } else {
        0..0
    };
    let playlists: Vec<PlaylistRow> = s
        .library_playlists
        .iter()
        .enumerate()
        .map(|(index, p)| PlaylistRow {
            id: p.id.clone().into(),
            cover_variant: artwork::fallback_variant(&p.id),
            title: p.title.clone().into(),
            subtitle: p.subtitle.clone().into(),
            thumb: p
                .artwork_url
                .as_deref()
                .map(|url| {
                    if sidebar_images.contains(&index)
                        || (show_library_playlists
                            && !library_tiles
                            && playlist_images.contains(&index))
                        || (home_visible && index < HOME_SHORTCUTS)
                    {
                        artwork.get_or_request_row(url)
                    } else {
                        artwork.cached_row(url)
                    }
                })
                .unwrap_or_default(),
            artwork: p
                .artwork_url
                .as_deref()
                .map(|url| {
                    if show_library_playlists && library_tiles && playlist_images.contains(&index) {
                        artwork.get_or_request(url)
                    } else {
                        artwork.cached(url)
                    }
                })
                .unwrap_or_default(),
        })
        .collect();
    u.set_library_playlists(update_model(u.get_library_playlists(), playlists));
}

// Keep the model object stable while artwork arrives or its viewport moves.
// Replacing the queue model cancels pointer capture during drag/autoscroll.
fn update_model<T: Clone + PartialEq + 'static>(model: ModelRc<T>, rows: Vec<T>) -> ModelRc<T> {
    if let Some(existing) = model.as_any().downcast_ref::<VecModel<T>>() {
        if existing.row_count() == rows.len() {
            for (index, row) in rows.into_iter().enumerate() {
                if existing.row_data(index).as_ref() != Some(&row) {
                    existing.set_row_data(index, row);
                }
            }
            return model;
        }
    }
    ModelRc::new(VecModel::from(rows))
}
fn settings_path() -> Option<PathBuf> {
    settings_location::settings_path(|key| std::env::var_os(key).map(PathBuf::from))
}
fn restore_settings(value: serde_json::Value) -> Settings {
    let mut settings = Settings::default();
    let serde_json::Value::Object(mut fields) = value else {
        return settings;
    };
    // A stale or damaged queue must not reset privacy/appearance preferences.
    // Missing fields in older versions retain their individual defaults.
    macro_rules! restore {
        ($($field:ident),+ $(,)?) => {
            $(if let Some(value) = fields.remove(stringify!($field)) {
                if let Ok(value) = serde_json::from_value(value) {
                    settings.$field = value;
                }
            })+
        };
    }
    restore!(
        queue,
        playback_bookmark,
        light_mode,
        follow_windows_theme,
        library_grid,
        tint_window,
        autoplay,
        skip_disliked,
        saved_dislikes,
        check_updates,
        media_controls,
        close_to_tray,
        history_feedback,
        discord_presence,
        discord_application_id,
        mini_pinned,
        mini_opacity,
        shortcuts,
        volume,
        volume_step_index,
        normalize_volume,
        equalizer,
        fade_transitions,
        crossfade_seconds,
        bit_perfect,
        audio_device,
        repeat,
        recent_searches,
        recent_picks,
        animations,
        launches,
        star_prompt_done,
        discord_prompt_done,
        crash_seen,
        notify_song_change,
        trackpad_swipe,
        swipe_reversed,
    );
    if !crossfade::LENGTHS.contains(&settings.crossfade_seconds) {
        settings.crossfade_seconds = 0;
    }
    if !(0..=3).contains(&settings.volume_step_index) {
        settings.volume_step_index = 1;
    }
    settings.saved_dislikes.sanitize();
    if saved_position(&settings).is_none() {
        settings.playback_bookmark = None;
    }
    // The size preset was retired. An old saved value must not lock out the
    // responsive navigation now that users resize the window directly.
    settings
}
fn save(settings: &Settings) {
    if settings.transient {
        return;
    }
    let Some(path) = settings_path() else {
        return;
    };
    if let Ok(bytes) = serde_json::to_vec(settings) {
        settings_store::save_async(path, bytes);
    }
}
fn sanitize_queue(queue: &mut Queue) -> bool {
    let old_current = queue.current;
    let mut changed = false;
    let mut successor = None;
    queue.current = None;
    for (index, mut track) in std::mem::take(&mut queue.tracks).into_iter().enumerate() {
        track.artists.retain(tide_core::Artist::is_valid);
        track.artists.truncate(5);
        let source = track.source.trim();
        if source.is_empty() || source.chars().any(char::is_control) {
            changed = true;
            continue;
        }
        if source.contains("://") || source.starts_with("http:") || source.starts_with("https:") {
            match tide_playback::validate_playback_source(source) {
                Ok(validated) => {
                    changed |= validated != track.source;
                    track.source = validated;
                }
                Err(_) => {
                    changed = true;
                    continue;
                }
            }
        }
        if old_current == Some(index) {
            queue.current = Some(queue.tracks.len());
        }
        if successor.is_none() && old_current.is_some_and(|current| index >= current) {
            successor = Some(queue.tracks.len());
        }
        if track.source != track.source.trim() {
            track.source = track.source.trim().to_owned();
            changed = true;
        }
        queue.tracks.push(track);
    }
    if queue.current.is_none() && old_current.is_some() {
        queue.current = successor.or_else(|| queue.tracks.len().checked_sub(1));
    }
    changed |= queue.current != old_current;
    changed
}
fn content_rows(
    tracks: &[Track],
    s: &State,
    visible: bool,
    viewport: (f32, f32, f32),
    selected: &[usize],
    loaded_indices: Option<&mut Vec<usize>>,
) -> Vec<TrackRow> {
    let (y, height, row_height) = viewport;
    let mut artwork = s.artwork.borrow_mut();
    let images: std::collections::HashSet<usize> = if visible {
        let range = artwork_view::uniform_visible_range(y, height, selected.len(), row_height);
        selected
            .iter()
            .skip(range.start)
            .take(range.len())
            .copied()
            .collect()
    } else {
        std::collections::HashSet::new()
    };
    if let Some(loaded) = loaded_indices {
        loaded.clear();
        if visible {
            loaded.extend(images.iter().copied());
        }
    }
    tracks
        .iter()
        .enumerate()
        .map(|(index, t)| TrackRow {
            key: song_row_key(&t.source),
            title: t.title.clone().into(),
            artist: t.artist.clone().into(),
            artist_enabled: artists::can_open(t),
            album: t.album.clone().into(),
            duration: metadata::format_duration(t.duration_seconds).into(),
            recommended: t.recommended,
            artwork: t
                .artwork_url
                .as_deref()
                .filter(|_| visible)
                .map(|url| {
                    if images.contains(&index) {
                        artwork.get_or_request_row(url)
                    } else {
                        artwork.cached_row(url)
                    }
                })
                .unwrap_or_default(),
        })
        .collect()
}

fn update_detail_cover(s: &State, u: &AppWindow) {
    let cover_url = s
        .detail_cover_url
        .as_deref()
        .filter(|_| u.get_detail_open() && u.get_detail_has_cover() && !u.get_detail_is_artist());
    let mut artwork = s.artwork.borrow_mut();
    let cover = cover_url
        .map(|url| artwork.get_or_request(url))
        .unwrap_or_default();
    set_tint_for(
        &artwork,
        cover_url,
        &cover,
        |tint| u.set_detail_tint(tint),
        |has| u.set_has_detail_tint(has),
    );
    if u.get_detail_cover() != cover {
        u.set_detail_cover(cover);
    }
}

/// The part of the open list on screen, past the header that scrolls with it.
/// An artist's few songs sit in columns, so they all load.
fn detail_viewport(u: &AppWindow) -> (f32, f32) {
    if u.get_detail_is_artist() {
        return (0.0, f32::MAX);
    }
    (
        u.get_detail_artwork_y() + u.get_detail_artwork_lead(),
        u.get_detail_artwork_height(),
    )
}

fn patch_detail_artwork(s: &State, u: &AppWindow) {
    artists::refresh_page(s, u);
    update_detail_cover(s, u);
    let rows_rc = u.get_detail_rows();
    let matches_rc = u.get_detail_matches();
    let (Some(rows), Some(matches)) = (
        rows_rc.as_any().downcast_ref::<VecModel<TrackRow>>(),
        matches_rc.as_any().downcast_ref::<VecModel<i32>>(),
    ) else {
        refresh_content_models(s, u);
        return;
    };
    if rows.row_count() != s.detail_tracks.len() {
        refresh_content_models(s, u);
        return;
    }
    let visible = u.get_detail_open();
    let mut visible_indices = Vec::new();
    let (detail_scroll_y, detail_scroll_height) = detail_viewport(u);
    if visible {
        let range = artwork_view::uniform_visible_range(
            detail_scroll_y,
            detail_scroll_height,
            matches.row_count(),
            u.get_detail_row_height(),
        );
        for pos in artwork_view::loading_order(range, detail_scroll_y, u.get_detail_row_height()) {
            if let Some(idx) = matches.row_data(pos).and_then(|v| usize::try_from(v).ok()) {
                if idx < s.detail_tracks.len() {
                    visible_indices.push(idx);
                }
            }
        }
    }
    let mut artwork = s.artwork.borrow_mut();
    let mut prev = s.detail_art_indices.borrow_mut();
    // Rows that scrolled out keep their small covers, so scrolling back never
    // flashes placeholders.
    for &idx in &visible_indices {
        let next_art = s.detail_tracks[idx]
            .artwork_url
            .as_deref()
            .map(|url| artwork.get_or_request_row(url))
            .unwrap_or_default();
        if let Some(mut row) = rows.row_data(idx) {
            if row.artwork != next_art {
                row.artwork = next_art;
                rows.set_row_data(idx, row);
            }
        }
    }
    prev.clear();
    prev.extend(visible_indices.iter().copied());
}

fn refresh_search_models(s: &State, u: &AppWindow) {
    search_results::refresh(s, u);
    let visible = u.get_search_open() && !u.get_detail_open();
    let all_indices: Vec<usize> = (0..s.search_tracks.len()).collect();
    u.set_search_rows(update_model(
        u.get_search_rows(),
        content_rows(
            &s.search_tracks,
            s,
            visible,
            (
                u.get_search_artwork_y() + u.get_search_artwork_lead(),
                u.get_search_artwork_height(),
                u.global::<LayoutMetrics>().get_browse_row_height(),
            ),
            &all_indices,
            None,
        ),
    ));
}

fn refresh_content_models(s: &State, u: &AppWindow) {
    artists::refresh_page(s, u);
    update_detail_cover(s, u);
    search_results::refresh(s, u);
    let selected = browse_filter::matching(&s.detail_tracks, 0, &u.get_detail_filter());
    u.set_detail_matches(update_model(
        u.get_detail_matches(),
        selected.iter().map(|i| *i as i32).collect(),
    ));
    let mut loaded = s.detail_art_indices.borrow_mut();
    let (detail_scroll_y, detail_scroll_height) = detail_viewport(u);
    let detail_rows = content_rows(
        &s.detail_tracks,
        s,
        u.get_detail_open(),
        (
            detail_scroll_y,
            detail_scroll_height,
            u.get_detail_row_height(),
        ),
        &selected,
        Some(&mut loaded),
    );
    drop(loaded);
    u.set_detail_rows(update_model(u.get_detail_rows(), detail_rows));
    let runtime = metadata::format_runtime(&s.detail_tracks);
    if u.get_detail_runtime().as_str() != runtime {
        u.set_detail_runtime(runtime.into());
    }
    let all_search: Vec<usize> = (0..s.search_tracks.len()).collect();
    u.set_search_rows(update_model(
        u.get_search_rows(),
        content_rows(
            &s.search_tracks,
            s,
            u.get_search_open() && !u.get_detail_open(),
            (
                u.get_search_artwork_y() + u.get_search_artwork_lead(),
                u.get_search_artwork_height(),
                u.global::<LayoutMetrics>().get_browse_row_height(),
            ),
            &all_search,
            None,
        ),
    ));
}
fn recommendation_track(card: &tide_provider::Card) -> Track {
    Track {
        artists: card.artists.clone(),
        title: card.title.clone(),
        artist: card.subtitle.clone(),
        album: String::new(),
        source: format!("https://www.youtube.com/watch?v={}", card.id),
        duration_seconds: card.duration_seconds,
        artwork_url: card.artwork_url.clone(),
        recommended: false,
    }
}
fn open_provider_card(
    s: &mut State,
    u: &AppWindow,
    tx: &mpsc::SyncSender<LibraryResult>,
    card: tide_provider::Card,
) {
    match card_navigation::action(&card) {
        Some(card_navigation::Action::Song) => {
            start_tracks(s, u, vec![recommendation_track(&card)], 0, false);
        }
        Some(card_navigation::Action::Playlist) => {
            request_library(
                s,
                u,
                tx,
                tide_provider::Request::Playlist {
                    id: card.id,
                    page: 0,
                },
            );
        }
        Some(card_navigation::Action::Album) => {
            request_library(s, u, tx, tide_provider::Request::Album { id: card.id });
        }
        Some(card_navigation::Action::Artist) => {
            let mut track = recommendation_track(&card);
            track.source.clear();
            track.artist = card.title.clone();
            track.artists = vec![tide_core::Artist {
                id: card.id,
                name: card.title,
            }];
            artists::open(s, u, tx, track);
        }
        None => {}
    }
}
fn start_tracks(
    s: &mut State,
    u: &AppWindow,
    mut tracks: Vec<Track>,
    index: usize,
    shuffle: bool,
) -> bool {
    #[cfg(feature = "experimental-jams")]
    if jam::following(s) {
        if let Some(track) = tracks.get(index) {
            jam::request_enqueue(s, u, track);
        }
        return false;
    }
    tracks.truncate(tide_core::MAX_QUEUE_TRACKS);
    if index >= tracks.len() {
        return false;
    }
    for t in &mut tracks {
        t.recommended = false;
    }
    let previous = std::mem::replace(
        &mut s.settings.queue,
        Queue {
            tracks,
            current: Some(index),
        },
    );
    if shuffle {
        let seed = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .unwrap_or_default()
            .as_nanos() as u64;
        s.settings.queue.shuffle_all(seed);
    }
    if play(s, u) {
        u.set_queue_source("".into());
        u.set_error_message("".into());
        s.queue_context = None;
        true
    } else {
        s.settings.queue = previous;
        refresh(u, s);
        false
    }
}
fn start_detail_tracks(s: &mut State, u: &AppWindow, index: usize, shuffle: bool) {
    #[cfg(feature = "experimental-jams")]
    let whole_list = !jam::following(s); // A guest only suggests the one song.
    #[cfg(not(feature = "experimental-jams"))]
    let whole_list = true;
    if s.detail_partial && whole_list {
        // The queue is the whole playlist, so it starts once that is here.
        if !loading_rest(s) {
            offer_rest(s, u);
        } else if let Some(track) = s.detail_tracks.get(index).filter(|_| !shuffle) {
            let text = format!("“{}” starts when all songs have loaded.", track.title);
            s.detail_play_when_complete = Some(PendingPlay {
                index,
                source: track.source.clone(),
                intent: s.playback_intent,
            });
            music_feedback::notice(s, u, &text);
        }
        return;
    }
    let tracks = s.detail_tracks.clone();
    let context = if u.get_detail_navigation() == "liked" {
        Some("LM".to_owned())
    } else if u.get_detail_is_artist() {
        None
    } else {
        music_feedback::open_playlist_id(s)
    };
    if start_tracks(s, u, tracks, index, shuffle) {
        s.queue_context = context;
        let title = u.get_detail_title();
        let source = if u.get_detail_is_artist() {
            format!("Artist · {title}")
        } else {
            title.to_string()
        };
        u.set_queue_source(source.into());
    }
}

fn queue_choice(s: &mut State, u: &AppWindow, track: Track, play_next: bool) {
    #[cfg(feature = "experimental-jams")]
    if jam::following(s) {
        jam::request_enqueue(s, u, &track);
        return;
    }
    if !local_controls_allowed(s) {
        return;
    }
    let was_empty = s.settings.queue.tracks.is_empty();
    if s.settings.queue.insert_manual(track, play_next) {
        advance_playback_intent(s, u);
        if was_empty {
            s.queue_context = None;
            u.set_queue_source("".into());
        }
        refresh(u, s);
        save(&s.settings);
        u.set_status_text(
            if play_next {
                "Will play next"
            } else {
                "Added to your queue"
            }
            .into(),
        );
    } else {
        music_feedback::notice(s, u, "Queue limit reached (2,000 tracks)");
    }
}

fn refresh(ui: &AppWindow, state: &State) {
    let generation = state.generation.to_string();
    if ui.get_lyrics_generation().as_str() != generation {
        ui.set_lyrics_generation(generation.into());
        ui.set_lyrics_lines(ModelRc::new(VecModel::<LyricRow>::default()));
        ui.set_lyrics_active(-1);
        ui.set_lyrics_source("".into());
        ui.set_lyrics_synced(false);
        ui.set_lyrics_status(
            if state.active_playback {
                "Loading lyrics…"
            } else {
                "Play a YouTube Music song to see its lyrics."
            }
            .into(),
        );
    }
    let mut artwork = state.artwork.borrow_mut();
    let current = state.settings.queue.current.unwrap_or(0);
    let next = next_queue_index(state);
    ui.set_next_queue_index(next.map_or(-1, |index| index as i32));
    let metrics = ui.global::<LayoutMetrics>();
    let row_height = metrics.get_queue_row_height();
    let heading_height = metrics.get_queue_heading_height();
    let selected = browse_filter::matching(
        &state.settings.queue.tracks,
        current,
        &ui.get_queue_filter(),
    );
    ui.set_queue_matches(update_model(
        ui.get_queue_matches(),
        selected.iter().map(|i| *i as i32).collect(),
    ));
    let queue_images = artwork_view::visible_range(
        ui.get_queue_artwork_y(),
        ui.get_queue_artwork_height(),
        selected.iter().enumerate().map(|(position, index)| {
            let track = &state.settings.queue.tracks[*index];
            let heading = position == 0
                || Some(selected[position.saturating_sub(1)]) == state.settings.queue.current
                || track.recommended
                    != state.settings.queue.tracks[selected[position.saturating_sub(1)]]
                        .recommended;
            row_height + if heading { heading_height } else { 0.0 }
        }),
    );
    let queue_images: std::collections::HashSet<_> = selected
        .iter()
        .skip(queue_images.start)
        .take(queue_images.len())
        .copied()
        .collect();
    let jam_row_height = metrics.get_jam_row_height();
    let jam_queue_visible = ui.get_jam_queue_visible();
    let queue_open = ui.get_queue_open();
    let jam_images = if jam_queue_visible {
        artwork_view::uniform_visible_range(
            ui.get_jam_queue_y(),
            ui.get_jam_queue_height(),
            state.settings.queue.tracks.len(),
            jam_row_height,
        )
    } else {
        0..0
    };
    let current_url = state
        .settings
        .queue
        .tracks
        .get(current)
        .and_then(|track| track.artwork_url.as_deref());
    let current_art = current_url
        .map(|url| artwork.get_or_request_current(url))
        .unwrap_or_default();
    let mut loaded_queue = state.queue_art_indices.borrow_mut();
    loaded_queue.clear();
    let rows: Vec<TrackRow> = state
        .settings
        .queue
        .tracks
        .iter()
        .enumerate()
        .map(|(index, t)| {
            let show_art = index == current
                || (jam_queue_visible && jam_images.contains(&index))
                || (queue_open && index >= current && queue_images.contains(&index));
            if show_art {
                loaded_queue.push(index);
            }
            TrackRow {
                key: song_row_key(&t.source),
                title: t.title.clone().into(),
                artist: t.artist.clone().into(),
                artist_enabled: artists::can_open(t),
                album: t.album.clone().into(),
                duration: metadata::format_duration(t.duration_seconds).into(),
                recommended: t.recommended,
                artwork: t
                    .artwork_url
                    .as_deref()
                    .map(|url| {
                        if show_art {
                            artwork.get_or_request_row(url)
                        } else {
                            artwork.cached_row(url)
                        }
                    })
                    .unwrap_or_default(),
            }
        })
        .collect();
    drop(loaded_queue);
    ui.set_rows(update_model(ui.get_rows(), rows));
    ui.set_current_index(state.settings.queue.current.map_or(-1, |i| i as i32));
    ui.set_has_radio_seed(current_video_id(state).is_some());
    if let Some(t) = state
        .settings
        .queue
        .current
        .and_then(|i| state.settings.queue.tracks.get(i))
    {
        ui.set_track_title(t.title.clone().into());
        ui.set_track_artist(t.artist.clone().into());
        ui.set_track_artist_enabled(artists::can_open(t));
        ui.set_track_album(t.album.clone().into());
        set_tint_for(
            &artwork,
            t.artwork_url.as_deref(),
            &current_art,
            |tint| ui.set_now_tint(tint),
            |has| ui.set_has_now_tint(has),
        );
        ui.set_track_artwork(current_art);
        // Now Playing shows the cover at up to 420px: fetch a large one only
        // while it is open, and drop it afterwards.
        let large = t
            .artwork_url
            .as_deref()
            .filter(|_| ui.get_now_playing_open())
            .map(|url| artwork.get_or_request_large(url, ui.get_now_playing_art()))
            .unwrap_or_default();
        ui.set_track_artwork_large(large);
    } else {
        ui.set_has_now_tint(false);
        ui.set_track_title("Nothing playing".into());
        ui.set_track_artist("Add a file or paste a music link".into());
        ui.set_track_artist_enabled(false);
        ui.set_audio_quality("".into());
        ui.set_playback_hint("".into());
        ui.set_track_album("".into());
        ui.set_track_artwork(slint::Image::default());
        ui.set_track_artwork_large(slint::Image::default());
    }
    update_next_covers(ui, state, &mut artwork);
}

fn patch_queue_artwork(ui: &AppWindow, state: &State) {
    let rows_rc = ui.get_rows();
    let matches_rc = ui.get_queue_matches();
    let (Some(rows), Some(matches)) = (
        rows_rc.as_any().downcast_ref::<VecModel<TrackRow>>(),
        matches_rc.as_any().downcast_ref::<VecModel<i32>>(),
    ) else {
        refresh(ui, state);
        return;
    };
    let tracks = &state.settings.queue.tracks;
    if rows.row_count() != tracks.len() {
        refresh(ui, state);
        return;
    }
    let current = state.settings.queue.current.unwrap_or(0);
    let queue_open = ui.get_queue_open();
    let jam_queue_visible = ui.get_jam_queue_visible();
    let metrics = ui.global::<LayoutMetrics>();
    // In list order, which is also the order they download in.
    let mut visible_indices = std::collections::BTreeSet::new();
    if current < tracks.len() {
        visible_indices.insert(current);
    }
    if queue_open {
        let row_height = metrics.get_queue_row_height();
        let heading_height = metrics.get_queue_heading_height();
        let match_count = matches.row_count();
        let mut prev_idx: Option<usize> = None;
        let range = artwork_view::visible_range(
            ui.get_queue_artwork_y(),
            ui.get_queue_artwork_height(),
            (0..match_count).map(|pos| {
                let idx = matches
                    .row_data(pos)
                    .and_then(|v| usize::try_from(v).ok())
                    .unwrap_or(0)
                    .min(tracks.len().saturating_sub(1));
                let heading = pos == 0
                    || prev_idx == state.settings.queue.current
                    || prev_idx.is_some_and(|p| tracks[idx].recommended != tracks[p].recommended);
                prev_idx = Some(idx);
                row_height + if heading { heading_height } else { 0.0 }
            }),
        );
        for pos in range {
            if let Some(idx) = matches.row_data(pos).and_then(|v| usize::try_from(v).ok()) {
                if idx >= current && idx < tracks.len() {
                    visible_indices.insert(idx);
                }
            }
        }
    }
    if ui.get_now_playing_open() {
        visible_indices.extend((current + 1..tracks.len()).take(7));
    }
    if jam_queue_visible {
        let range = artwork_view::uniform_visible_range(
            ui.get_jam_queue_y(),
            ui.get_jam_queue_height(),
            tracks.len(),
            metrics.get_jam_row_height(),
        );
        visible_indices.extend(range);
    }
    let mut artwork = state.artwork.borrow_mut();
    let mut prev = state.queue_art_indices.borrow_mut();
    for &idx in &visible_indices {
        let next_art = tracks[idx]
            .artwork_url
            .as_deref()
            .map(|url| artwork.get_or_request_row(url))
            .unwrap_or_default();
        if let Some(mut row) = rows.row_data(idx) {
            if row.artwork != next_art {
                row.artwork = next_art;
                rows.set_row_data(idx, row);
            }
        }
    }
    prev.clear();
    prev.extend(visible_indices.iter().copied());
    if let Some(t) = state.settings.queue.current.and_then(|i| tracks.get(i)) {
        let current_art = t
            .artwork_url
            .as_deref()
            .map(|url| artwork.get_or_request_current(url))
            .unwrap_or_default();
        set_tint_for(
            &artwork,
            t.artwork_url.as_deref(),
            &current_art,
            |tint| ui.set_now_tint(tint),
            |has| ui.set_has_now_tint(has),
        );
        if ui.get_track_artwork() != current_art {
            ui.set_track_artwork(current_art);
        }
        let large = t
            .artwork_url
            .as_deref()
            .filter(|_| ui.get_now_playing_open())
            .map(|url| artwork.get_or_request_large(url, ui.get_now_playing_art()))
            .unwrap_or_default();
        if ui.get_track_artwork_large() != large {
            ui.set_track_artwork_large(large);
        }
    }
    update_next_covers(ui, state, &mut artwork);
}

/// The playing song and the two after it at full size, for the Jam and Settings pages.
fn update_next_covers(ui: &AppWindow, state: &State, artwork: &mut artwork::ArtworkCache) {
    let after = state.settings.queue.current.map_or(0, |index| index + 1);
    for track in state.settings.queue.tracks.iter().skip(after).take(2) {
        if let Some(url) = &track.artwork_url {
            artwork.prepare_current(url);
        }
    }
    let covers: Vec<slint::Image> = if ui.get_jam_open() || ui.get_settings_open() {
        let queue = &state.settings.queue;
        queue
            .tracks
            .iter()
            .skip(queue.current.unwrap_or(0))
            .take(3)
            .map(|track| {
                track
                    .artwork_url
                    .as_deref()
                    .map(|url| artwork.get_or_request(url))
                    .unwrap_or_default()
            })
            .collect()
    } else {
        Vec::new()
    };
    let shown = ui.get_next_covers();
    if shown.row_count() != covers.len() || shown.iter().zip(&covers).any(|(a, b)| a != *b) {
        ui.set_next_covers(ModelRc::new(VecModel::from(covers)));
    }
}
/// A cover's tint when the cache has not computed one yet.
fn artwork_tint(image: &slint::Image) -> Option<slint::Color> {
    let [r, g, b] = artwork::compute_tint_rgb(image.to_rgb8()?.as_bytes())?;
    Some(slint::Color::from_rgb_u8(r, g, b))
}

fn set_tint_for(
    artwork: &artwork::ArtworkCache,
    url: Option<&str>,
    image: &slint::Image,
    set: impl FnOnce(slint::Color),
    present: impl FnOnce(bool),
) {
    let tint = url.and_then(|url| artwork.tint_for(url)).or_else(|| {
        (image.size().width > 1)
            .then(|| artwork_tint(image))
            .flatten()
    });
    match tint {
        Some(tint) => {
            set(tint);
            present(true);
        }
        // Its cover is still on the way: hold the last colour, so a skip fades
        // straight from one song's colour to the next.
        None if image.size().width == 1 => {}
        None => present(false),
    }
}

fn remember_search(settings: &mut Settings, query: &str) {
    let query = query.trim();
    if query.is_empty() || settings.transient {
        return;
    }
    // Compare what is stored, or a long search never matches its own entry.
    let query: String = query.chars().take(200).collect();
    settings
        .recent_searches
        .retain(|previous| !previous.eq_ignore_ascii_case(&query));
    settings.recent_searches.insert(0, query);
    settings.recent_searches.truncate(8);
}

const MAX_RECENT_PICKS: usize = 5;

fn remember_pick(settings: &mut Settings, track: &Track) {
    if settings.transient {
        return;
    }
    settings
        .recent_picks
        .retain(|previous| previous.source != track.source);
    settings.recent_picks.insert(0, track.clone());
    settings.recent_picks.truncate(MAX_RECENT_PICKS);
}

fn pick_caption(track: &Track) -> String {
    if track.artist.is_empty() {
        track.title.clone()
    } else {
        format!("{} · {}", track.title, track.artist)
    }
}

fn picks_model(settings: &Settings) -> ModelRc<slint::SharedString> {
    ModelRc::new(VecModel::from(
        settings
            .recent_picks
            .iter()
            .map(|track| pick_caption(track).into())
            .collect::<Vec<slint::SharedString>>(),
    ))
}

/// Played-from-search songs whose title or artist contains every typed word.
fn matching_picks(settings: &Settings, input: &str) -> Vec<usize> {
    let words: Vec<String> = input.split_whitespace().map(str::to_lowercase).collect();
    if words.is_empty() {
        return Vec::new();
    }
    settings
        .recent_picks
        .iter()
        .enumerate()
        .filter(|(_, track)| {
            let haystack = format!("{} {}", track.title, track.artist).to_lowercase();
            words.iter().all(|word| haystack.contains(word.as_str()))
        })
        .map(|(index, _)| index)
        .take(3)
        .collect()
}

/// Time-of-day greeting for Home.
fn greeting(hour: Option<u8>) -> &'static str {
    match hour {
        Some(5..=11) => "Good morning",
        Some(12..=17) => "Good afternoon",
        Some(18..=23) => "Good evening",
        Some(_) => "Late night listening",
        None => "Home",
    }
}

fn recent_model(settings: &Settings) -> ModelRc<slint::SharedString> {
    ModelRc::new(VecModel::from(
        settings
            .recent_searches
            .iter()
            .map(|query| query.as_str().into())
            .collect::<Vec<slint::SharedString>>(),
    ))
}

fn report_error(state: &mut State, ui: &AppWindow, error: String) {
    ui.set_playback_error_action("".into());
    state.library_retry = None;
    ui.set_error_retryable(false);
    state.command_error = Some(error.clone());
    ui.set_error_message(error.clone().into());
    ui.set_status_text(error.into());
}

fn start_window_media(ui: &AppWindow) -> Result<platform::MediaSession, String> {
    #[cfg(native_shell)]
    {
        let view = platform::native_view(ui.window()).ok_or("Native window is not ready")?;
        let weak = ui.as_weak();
        platform::start(view, move |action| {
            let (code, value) = match action {
                platform::MediaAction::Play => (0, 0.0),
                platform::MediaAction::Pause => (1, 0.0),
                platform::MediaAction::Toggle => (2, 0.0),
                platform::MediaAction::Next => (3, 0.0),
                platform::MediaAction::Previous => (4, 0.0),
                platform::MediaAction::Stop => (5, 0.0),
                platform::MediaAction::Seek(seconds) => (6, seconds as f32),
                platform::MediaAction::ShowMini => (7, 0.0),
            };
            let _ = weak.upgrade_in_event_loop(move |u| {
                if u.get_media_controls_enabled() {
                    u.invoke_media_command(code, value);
                }
            });
        })
    }
    #[cfg(not(native_shell))]
    {
        let _ = ui;
        Err("System media controls are unavailable on this platform".into())
    }
}

/// Prepare a guess once a page has settled, and give up well before the
/// resolver's retry delay so each guess costs at most one extraction.
const LIKELY_WINDOW: std::ops::Range<Duration> =
    Duration::from_millis(400)..Duration::from_secs(15);

/// The song a listener will most likely start from the page they are on: the
/// top search result, or the first song of an open playlist, album or artist.
fn likely_choice(s: &State, u: &AppWindow) -> Option<String> {
    if u.get_settings_open() || u.get_account_open() || u.get_collapsed() {
        return None;
    }
    if u.get_detail_open() {
        s.detail_tracks.first().map(|track| track.source.clone())
    } else if u.get_search_open() && !u.get_search_busy() {
        s.search_tracks
            .first()
            .map(|track| track.source.clone())
            .or_else(|| {
                let card = s.search_cards.first()?;
                (card_navigation::action(card) == Some(card_navigation::Action::Song))
                    .then(|| recommendation_track(card).source)
            })
    } else {
        None
    }
}

/// Startup work comes first: wait this long with nothing else going on.
const RESTORED_SETTLE: Duration = Duration::from_secs(1);

/// Prepares the song restored from the last session before Play is pressed.
/// Costs at most one extraction per launch, whether it works or fails; the
/// finished stream then stays available until it expires.
#[derive(Debug, PartialEq)]
enum RestoredPreparation {
    Waiting(Option<(String, Instant)>),
    Running(String),
    Done,
}

impl RestoredPreparation {
    /// `quiet` is false while Tide is out of sight or an account request runs.
    /// A bad moment for the PC skips the song for this launch.
    /// `running` tells whether the extraction for a song has yet to finish.
    fn poll(
        &mut self,
        song: Option<&str>,
        guess: Option<&str>,
        quiet: bool,
        good_moment: impl Fn() -> bool,
        running: impl Fn(&str) -> bool,
        now: Instant,
    ) -> Option<String> {
        match self {
            Self::Waiting(since) => {
                let song = song.filter(|_| quiet && guess.is_none());
                if since.as_ref().map(|(source, _)| source.as_str()) != song {
                    *since = song.map(|source| (source.to_owned(), now));
                }
                let (source, _) = since
                    .as_ref()
                    .filter(|(_, since)| now.duration_since(*since) >= RESTORED_SETTLE)?;
                let wanted = good_moment().then(|| source.clone());
                *self = wanted.clone().map_or(Self::Done, Self::Running);
                wanted
            }
            Self::Running(source)
                if song == Some(source.as_str())
                    && guess.is_none_or(|guess| guess == source)
                    && running(source) =>
            {
                Some(source.clone())
            }
            _ => {
                *self = Self::Done;
                None
            }
        }
    }
}

/// Extraction can renew an account's cookies, so a session that is unverified,
/// being replaced or rejected must not be used. Play would refuse it anyway.
fn restored_account_ready(signed_in: bool, verified: bool, changing: bool, failed: bool) -> bool {
    !changing && !failed && (!signed_in || verified)
}

/// The selected YouTube song while nothing has been played since launch.
fn restored_song(s: &State) -> Option<&str> {
    if s.active_playback || s.generation != 0 || !local_controls_allowed(s) {
        return None;
    }
    let source = restored_source(&s.settings.queue)?;
    restored_account_ready(
        s.saved_connection.is_some() || s.provider.as_ref().is_some_and(|p| p.is_connected()),
        s.account_verified,
        s.pending_saved_connection.is_some(),
        s.rejected_saved_connection.is_some() || s.account_error,
    )
    .then_some(source)
}

fn restored_source(queue: &Queue) -> Option<&str> {
    let source = queue.tracks.get(queue.current?)?.source.as_str();
    is_youtube_source(source).then_some(source)
}

fn preparation_eligible(active: bool, generation: u64, p: &tide_core::PlaybackSnapshot) -> bool {
    // EOF is a handoff: the queue timer still needs to consume the prepared
    // next stream. Clearing it here makes timer ordering trigger extraction again.
    active && p.generation == generation && !p.loading && p.error.is_none()
}

fn skip_disliked(s: &State, track: &Track) -> bool {
    s.settings.skip_disliked
        && s.music_feedback
            .skips(&track.source, s.saved_connection.as_ref())
}

fn next_playable(queue: &Queue, repeat: bool, skip: impl Fn(&Track) -> bool) -> Option<usize> {
    let start = queue.current.map_or(0, |index| index.saturating_add(1));
    let start = start.min(queue.tracks.len());
    (start..queue.tracks.len())
        .chain(0..if repeat { start } else { 0 })
        .find(|&index| !skip(&queue.tracks[index]))
}

fn next_queue_index(s: &State) -> Option<usize> {
    next_playable(&s.settings.queue, s.settings.repeat, |track| {
        skip_disliked(s, track)
    })
}

/// The song after the next one, so a quick second skip is also ready.
fn second_queue_index(s: &State, next: usize) -> Option<usize> {
    s.settings
        .queue
        .tracks
        .iter()
        .enumerate()
        .skip(next + 1)
        .find(|(_, track)| !skip_disliked(s, track))
        .map(|(index, _)| index)
}

/// Stop after this many unavailable songs in a row: YouTube also answers
/// "unavailable" when it is limiting this connection, and that must not run
/// through the whole queue.
const MAX_UNAVAILABLE_SKIPS: u8 = 3;

/// The song to continue with when the current one is removed, private or
/// blocked here. Other failures may pass, so they wait for the listener.
fn after_unavailable(
    p: &tide_core::PlaybackSnapshot,
    skipped: u8,
    current: Option<usize>,
    next: Option<usize>,
) -> Option<usize> {
    let gone = p.error.is_some()
        && !p.output_unavailable
        && p.source_failure == Some(tide_core::SourceFailure::Unavailable);
    next.filter(|_| gone && !p.paused && skipped < MAX_UNAVAILABLE_SKIPS)
        .filter(|_| current != next)
}

/// Continue with the next song and say why. Returns false if nothing started.
fn skip_unavailable(s: &mut State, u: &AppWindow, p: &tide_core::PlaybackSnapshot) -> bool {
    let current = s.settings.queue.current;
    let next = next_queue_index(s).filter(|_| s.sleep_timer != Some(SleepTimer::EndOfSong));
    let Some(index) = after_unavailable(p, s.unavailable_skipped, current, next) else {
        return false;
    };
    let title = current
        .and_then(|index| s.settings.queue.tracks.get(index))
        .map(|track| track.title.chars().take(60).collect::<String>())
        .unwrap_or_default();
    s.settings.queue.select(index);
    if !play_at(s, u, 0.0) {
        s.settings.queue.current = current;
        return false;
    }
    s.unavailable_skipped += 1;
    music_feedback::notice(
        s,
        u,
        &format!("Skipped “{title}”: it isn't available on YouTube here"),
    );
    true
}

// Queue and transport changes can supersede a shuffle without loading a new engine generation.
fn advance_playback_intent(state: &mut State, ui: &AppWindow) {
    state.playback_intent = state.playback_intent.wrapping_add(1);
    library_start::drop_play(state, ui);
    if state
        .library_retry
        .as_ref()
        .is_some_and(|(_, intent)| intent.is_some())
    {
        state.library_retry = None;
        if !state
            .engine
            .as_ref()
            .is_some_and(|engine| engine.snapshot().error.is_some())
        {
            ui.set_error_message("".into());
            ui.set_error_retryable(false);
        }
    }
}

fn route_command<E: crossfade::CrossfadeEngine>(
    engine: Option<&E>,
    crossfade: &mut crossfade::Crossfade<E>,
    settings: &Settings,
    cmd: PlaybackCommand,
) -> Result<(), String> {
    // Bit-perfect output keeps the stream unscaled: any level plays at 100%,
    // and the device or DAC sets loudness. Mute still works.
    let cmd = match cmd {
        PlaybackCommand::SetVolume(volume) if settings.bit_perfect && volume > 0.0 => {
            PlaybackCommand::SetVolume(100.0)
        }
        other => other,
    };
    let clears_audio = matches!(cmd, PlaybackCommand::Stop | PlaybackCommand::Shutdown);
    if clears_audio {
        crossfade.cancel_with(settings, engine);
    }
    let volume = match cmd {
        PlaybackCommand::SetVolume(volume) => Some(volume),
        _ => None,
    };
    let result = engine
        .ok_or_else(|| "Playback runtime unavailable. See setup instructions.".to_string())
        .and_then(|engine| engine.send(cmd));
    match (volume, &result) {
        (Some(volume), Ok(())) => {
            crossfade.set_volume_with(settings, engine, volume);
        }
        (Some(_), Err(_)) => {
            crossfade.cancel_with(settings, engine);
        }
        (None, Ok(())) if !clears_audio => {
            crossfade.cancel_with(settings, engine);
        }
        _ => {}
    }
    result
}

fn send(state: &mut State, ui: &AppWindow, cmd: PlaybackCommand) -> bool {
    if !local_controls_allowed(state) && !matches!(cmd, PlaybackCommand::SetVolume(_)) {
        return false;
    }
    let clears_audio = matches!(cmd, PlaybackCommand::Stop | PlaybackCommand::Shutdown);
    if clears_audio
        || matches!(
            cmd,
            PlaybackCommand::SetPaused(_) | PlaybackCommand::TogglePause
        )
    {
        advance_playback_intent(state, ui);
    }

    if let Some((_, _, position, paused)) = &mut state.connection_resume {
        match &cmd {
            PlaybackCommand::TogglePause => *paused = !*paused,
            PlaybackCommand::SetPaused(value) => *paused = *value,
            PlaybackCommand::Seek(value) if value.is_finite() && *value >= 0.0 => {
                *position = *value
            }
            PlaybackCommand::Stop | PlaybackCommand::Shutdown => state.connection_resume = None,
            _ => {}
        }
    }
    let result = route_command(
        state.engine.as_ref(),
        &mut state.crossfade,
        &state.settings,
        cmd,
    );
    match result {
        Ok(()) => {
            if clears_audio {
                ui.set_audio_quality("".into());
                ui.set_playback_hint("".into());
                if state.settings.playback_bookmark.take().is_some() {
                    save(&state.settings);
                }
            }
            state.command_error = None;
            true
        }
        Err(error) => {
            report_error(state, ui, error);
            false
        }
    }
}

fn submit_load(
    generation: &mut u64,
    active: &mut bool,
    submit: impl FnOnce(u64) -> Result<(), String>,
) -> Result<(), String> {
    let next = generation
        .checked_add(1)
        .ok_or("Playback generation limit reached")?;
    submit(next)?;
    *generation = next;
    *active = true;
    Ok(())
}

fn saved_position(settings: &Settings) -> Option<f64> {
    let bookmark = settings.playback_bookmark.as_ref()?;
    let track = settings.queue.tracks.get(settings.queue.current?)?;
    (bookmark.source == track.source
        && bookmark.seconds.is_finite()
        && (1.0..=86_400.0).contains(&bookmark.seconds))
    .then_some(bookmark.seconds)
}

fn bookmark_playback(state: &mut State, snapshot: &tide_core::PlaybackSnapshot) -> bool {
    if !local_controls_allowed(state)
        || !state.active_playback
        || snapshot.generation != state.generation
    {
        return false;
    }
    update_bookmark(&mut state.settings, snapshot)
}

fn update_bookmark(settings: &mut Settings, snapshot: &tide_core::PlaybackSnapshot) -> bool {
    if snapshot.ended && snapshot.error.is_none() {
        return settings.playback_bookmark.take().is_some();
    }
    if snapshot.loading
        || snapshot.error.is_some()
        || !snapshot.position.is_finite()
        || !snapshot.duration.is_finite()
        || snapshot.duration <= 0.0
    {
        return false;
    }
    if !(1.0..=86_400.0).contains(&snapshot.position)
        || snapshot.position >= snapshot.duration - 1.0
    {
        return settings.playback_bookmark.take().is_some();
    }
    let Some(track) = settings
        .queue
        .current
        .and_then(|index| settings.queue.tracks.get(index))
    else {
        return false;
    };
    if settings.playback_bookmark.as_ref().is_some_and(|bookmark| {
        bookmark.source == track.source && (bookmark.seconds - snapshot.position).abs() < 1.0
    }) {
        return false;
    }
    settings.playback_bookmark = Some(PlaybackBookmark {
        source: track.source.clone(),
        seconds: snapshot.position,
    });
    true
}

fn resume_or_play(state: &mut State, ui: &AppWindow) {
    advance_playback_intent(state, ui);
    play_at(
        state,
        ui,
        saved_position(&state.settings).unwrap_or_default(),
    );
}

fn seek_before_playback(settings: &mut Settings, requested: f64) -> Option<f64> {
    if !requested.is_finite() || requested < 0.0 {
        return None;
    }
    let track = settings.queue.tracks.get(settings.queue.current?)?;
    let duration = track.duration_seconds.filter(|seconds| *seconds > 0)? as f64;
    let position = requested.min(duration - 1.0).min(86_400.0);
    let position = if position < 1.0 { 0.0 } else { position };
    settings.playback_bookmark = (position > 0.0).then(|| PlaybackBookmark {
        source: track.source.clone(),
        seconds: position,
    });
    Some(position)
}

fn play(state: &mut State, ui: &AppWindow) -> bool {
    advance_playback_intent(state, ui);
    state.unavailable_skipped = 0;
    play_at(state, ui, 0.0)
}

fn play_at(state: &mut State, ui: &AppWindow, position: f64) -> bool {
    if !local_controls_allowed(state) {
        return false;
    }
    let Some(source) = state
        .settings
        .queue
        .current
        .and_then(|i| state.settings.queue.tracks.get(i))
        .map(|track| track.source.clone())
    else {
        return false;
    };
    if is_youtube_source(&source)
        && state.provider.as_ref().is_some_and(|p| p.is_connected())
        && !state.account_verified
    {
        if library_start::hold_play(state, ui, &source, position) {
            return true;
        }
        library_start::report_unverified(state, ui);
        return false;
    }
    let engine = &state.engine;
    let requested_at = Instant::now();
    let result = submit_load(
        &mut state.generation,
        &mut state.active_playback,
        |generation| {
            engine
                .as_ref()
                .ok_or_else(|| "Playback runtime unavailable. See setup instructions.".to_string())?
                .load_at(source, generation, position)
        },
    );
    if let Err(error) = result {
        report_error(state, ui, error);
        return false;
    }
    crossfade::Crossfade::cancel(state);
    if position == 0.0 {
        state.settings.playback_bookmark = None;
    }
    state.load_requested_at = Some((state.generation, requested_at));
    if !ui.get_playback_error_action().is_empty() {
        ui.set_error_message("".into());
        ui.set_error_retryable(false);
        ui.set_playback_error_action("".into());
    }
    ui.set_audio_quality("".into());
    ui.set_playback_hint("Loading audio…".into());
    state.command_error = None;
    state.radio_resume_when_ready = false;
    refresh(ui, state);
    ui.set_status_text("Loading…".into());
    ui.set_position(position as f32);
    ui.set_duration(0.0);
    ui.set_paused(false);
    save(&state.settings);
    true
}

fn is_youtube_source(source: &str) -> bool {
    let Some((scheme, rest)) = source.split_once("://") else {
        return false;
    };
    if !scheme.eq_ignore_ascii_case("http") && !scheme.eq_ignore_ascii_case("https") {
        return false;
    }
    let authority = rest.split(['/', '?', '#']).next().unwrap_or("");
    let host = authority
        .rsplit('@')
        .next()
        .unwrap_or("")
        .split(':')
        .next()
        .unwrap_or("")
        .to_ascii_lowercase();
    host == "youtu.be" || host == "youtube.com" || host.ends_with(".youtube.com")
}

fn next_track(s: &mut State, u: &AppWindow, tx: &mpsc::SyncSender<LibraryResult>) {
    if !local_controls_allowed(s) {
        return;
    }
    advance_playback_intent(s, u);
    let previous = s.settings.queue.current;
    if let Some(index) = next_queue_index(s) {
        s.settings.queue.select(index);
        if !play(s, u) {
            s.settings.queue.current = previous;
            refresh(u, s);
        }
    } else if !s.radio_resume_when_ready
        && s.settings.autoplay
        && s.account_verified
        && current_video_id(s).is_some()
        && send(s, u, PlaybackCommand::Stop)
    {
        s.active_playback = false;
        s.radio_resume_when_ready = true;
        if !(s.library_worker.is_some() && matches!(s.library_action, LibraryAction::Radio { .. }))
        {
            s.radio_requests.reset();
        }
        request_radio(s, u, tx, false);
        u.set_paused(true);
        u.set_status_text("Finding the next recommended song...".into());
    }
}

fn select_and_play(state: &mut State, ui: &AppWindow, index: usize) {
    if !local_controls_allowed(state) {
        return;
    }
    let previous = state.settings.queue.current;
    if state.settings.queue.select(index).is_some() && !play(state, ui) {
        state.settings.queue.current = previous;
        refresh(ui, state);
    }
}

fn add(state: &mut State, ui: &AppWindow, source: String) -> bool {
    if !local_controls_allowed(state) {
        return false;
    }
    let source = match tide_playback::validate_playback_source(&source) {
        Ok(source) => source,
        Err(error) => {
            report_error(state, ui, error);
            return false;
        }
    };
    let title = if source.starts_with("http://") || source.starts_with("https://") {
        "Linked track".into()
    } else {
        Path::new(&source)
            .file_stem()
            .and_then(|s| s.to_str())
            .unwrap_or("Local track")
            .into()
    };
    start_tracks(
        state,
        ui,
        vec![Track {
            artists: Vec::new(),
            duration_seconds: None,
            artwork_url: None,
            recommended: false,
            title,
            artist: String::new(),
            album: String::new(),
            source,
        }],
        0,
        false,
    )
}
#[cfg(native_shell)]
fn executable(name: &str) -> PathBuf {
    if let Some(dir) = std::env::var_os("TIDE_RUNTIME_DIR") {
        let p = PathBuf::from(dir).join(name);
        if p.is_file() {
            return p;
        }
    }
    if let Ok(exe) = std::env::current_exe() {
        if let Some(dir) = exe.parent() {
            // Tide.app/Contents/MacOS/tide-music → Tide.app/Contents/Resources/bin
            #[cfg(target_os = "macos")]
            {
                let p = dir.join("../Resources/bin").join(name);
                if p.is_file() {
                    return p;
                }
            }
            // AppImage: usr/bin/tide-music -> usr/lib/tide-music/bin
            #[cfg(target_os = "linux")]
            {
                let p = dir.join("../lib/tide-music/bin").join(name);
                if p.is_file() {
                    return p;
                }
            }
            let p = dir.join("tools").join(name);
            if p.is_file() {
                return p;
            }
        }
    }
    let p = PathBuf::from(".tools/runtime").join(name);
    if p.is_file() {
        return p;
    }
    #[cfg(target_os = "macos")]
    for dir in ["/opt/homebrew/bin", "/usr/local/bin"] {
        let p = PathBuf::from(dir).join(name);
        if p.is_file() {
            return p;
        }
    }
    name.into()
}
/// Platform file name of the bundled yt-dlp helper.
#[cfg(native_shell)]
const YT_DLP: &str = if cfg!(windows) {
    "yt-dlp.exe"
} else {
    "yt-dlp"
};
#[cfg(not(native_shell))]
fn search(_query: String, _cancel: Arc<AtomicBool>) -> Result<Vec<Track>, String> {
    Err("Contained YouTube search is currently supported on Windows only.".into())
}

#[cfg(native_shell)]
fn search(query: String, cancel: Arc<AtomicBool>) -> Result<Vec<Track>, String> {
    use std::{
        io::Read,
        process::{Command, Stdio},
    };
    let exe = executable(YT_DLP);
    let mut cmd = Command::new(&exe);
    cmd.args([
        "--ignore-config",
        "--flat-playlist",
        "--dump-single-json",
        "--skip-download",
        "--no-warnings",
    ])
    .arg(format!("ytsearch20:{query}"))
    .stdout(Stdio::piped())
    .stderr(Stdio::piped());
    if let Some(dir) = exe.parent().filter(|p| !p.as_os_str().is_empty()) {
        let mut paths = vec![dir.to_path_buf()];
        if let Some(old) = std::env::var_os("PATH") {
            paths.extend(std::env::split_paths(&old));
        }
        if let Ok(path) = std::env::join_paths(paths) {
            cmd.env("PATH", path);
        }
    }
    let mut child = tide_playback::OwnedProcess::spawn(&mut cmd).map_err(|_| {
        "Could not start contained search. Check yt-dlp in the runtime tools directory.".to_string()
    })?;
    let stdout = child.take_stdout().ok_or("Search output unavailable")?;
    let stderr = child
        .take_stderr()
        .ok_or("Search diagnostics unavailable")?;
    let out = std::thread::spawn(move || {
        let mut bytes = Vec::new();
        let _ = stdout.take(1024 * 1024).read_to_end(&mut bytes);
        bytes
    });
    let err = std::thread::spawn(move || {
        let mut bytes = Vec::new();
        let _ = stderr.take(64 * 1024).read_to_end(&mut bytes);
        bytes
    });
    let began = Instant::now();
    let mut poll_ms = 5_u64;
    let status = loop {
        match child.try_wait() {
            Ok(Some(s)) => break s,
            Ok(None)
                if began.elapsed() < Duration::from_secs(45) && !cancel.load(Ordering::Acquire) =>
            {
                std::thread::sleep(Duration::from_millis(poll_ms));
                poll_ms = (poll_ms * 2).min(40);
            }
            _ => {
                child
                    .terminate_tree()
                    .map_err(|error| format!("Could not stop the search process tree: {error}"))?;
                let _ = out.join();
                let _ = err.join();
                return Err(
                    "Search cancelled or timed out. Try again or paste a track link.".into(),
                );
            }
        }
    };
    // A launcher may exit while a descendant still owns a pipe writer. Close
    // the complete tree before joining readers on successful exits as well.
    child
        .terminate_tree()
        .map_err(|error| format!("Could not close the search process tree: {error}"))?;
    let bytes = out.join().map_err(|_| "Search output failed")?;
    let _ = err.join();
    if !status.success() {
        return Err("YouTube search failed. Check the connection and update yt-dlp.".into());
    }
    let json: serde_json::Value =
        serde_json::from_slice(&bytes).map_err(|_| "Unsupported search response")?;
    let entries = json["entries"].as_array().ok_or("No search results")?;
    Ok(entries
        .iter()
        .take(20)
        .filter_map(|e| {
            let id = e["id"].as_str()?;
            if id.len() != 11
                || !id
                    .bytes()
                    .all(|c| c.is_ascii_alphanumeric() || c == b'-' || c == b'_')
            {
                return None;
            }
            Some(Track {
                artists: Vec::new(),
                duration_seconds: metadata::seconds(e["duration"].as_f64().unwrap_or(0.0)),
                artwork_url: Some(format!("https://i.ytimg.com/vi/{id}/default.jpg")),
                recommended: false,
                title: e["title"].as_str().unwrap_or("Untitled").into(),
                artist: e["uploader"].as_str().unwrap_or("").into(),
                album: String::new(),
                source: format!("https://www.youtube.com/watch?v={id}"),
            })
        })
        .collect())
}

fn main() -> Result<(), Box<dyn std::error::Error>> {
    if std::env::args().nth(1).as_deref() == Some("--verify-installed-updater") {
        return updater::verify_installed_updates().map_err(Into::into);
    }
    if std::env::args().nth(1).as_deref() == Some("--probe-lyrics") {
        let video = std::env::args()
            .nth(2)
            .ok_or("Expected a YouTube video ID")?;
        return lyrics::probe(video).map_err(Into::into);
    }
    if std::env::args().nth(1).as_deref() == Some("--verify-update-files") {
        let paths: Vec<_> = std::env::args_os().skip(2).collect();
        if paths.len() != 2 {
            return Err("Expected signed manifest and installer paths".into());
        }
        return updater::verify_files(Path::new(&paths[0]), Path::new(&paths[1]))
            .map_err(Into::into);
    }
    if std::env::args().any(|arg| arg == "--smoke-collection-read") {
        return music_feedback::read_probe().map_err(Into::into);
    }
    let jam_ownership_smoke = std::env::args().any(|arg| arg == "--smoke-jam-ownership");
    if jam_ownership_smoke && !cfg!(feature = "experimental-jams") {
        return Err("Jam ownership verification requires an experimental-jams build".into());
    }
    // Automated checks report their own failures; normal launches keep the
    // last panic next to the settings so a crash can be diagnosed.
    if !std::env::args().any(|arg| arg.starts_with("--smoke") || arg == "--benchmark-mode") {
        if let Some(path) = settings_path().and_then(|p| Some(p.parent()?.join("crash.log"))) {
            crash_log::install(path);
        }
    }
    if std::env::args().any(|arg| {
        arg == "--smoke-ui"
            || arg == "--smoke-scroll-stress"
            || arg == "--smoke-performance"
            || arg.starts_with("--smoke-early-skip")
    }) {
        let panic_hook = std::panic::take_hook();
        std::panic::set_hook(Box::new(move |info| {
            panic_hook(info);
            // A failed assertion in a native event callback must fail the smoke
            // process, rather than leave it waiting inside the event loop.
            std::process::exit(1);
        }));
    }
    let connection_smoke = std::env::args()
        .skip_while(|a| a != "--smoke-connection")
        .nth(1);
    if let Some(directory) = &connection_smoke {
        let directory = std::fs::canonicalize(directory)?;
        let appdata = std::fs::canonicalize(std::env::var("APPDATA")?)?;
        let helper = std::fs::canonicalize(std::env::var("TIDE_PROVIDER_HELPER")?)?;
        if directory != appdata
            || !helper.starts_with(&directory)
            || !directory.join("synthetic-connection-fixture").is_file()
        {
            return Err(
                "Connection smoke requires an isolated synthetic APPDATA/helper fixture".into(),
            );
        }
    }
    #[cfg(target_os = "linux")]
    platform::select_display_backend();
    let ui = AppWindow::new()?;
    // Animations follow Tide's own setting (on by default) rather than only the
    // Windows animation preference, which is off on many PCs.
    let mut settings: Settings = if jam_ownership_smoke {
        Settings {
            transient: true,
            ..Settings::default()
        }
    } else {
        settings_path()
            .and_then(|path| settings_store::load(&path))
            .map(restore_settings)
            .unwrap_or_default()
    };
    let smoke_autoplay_depletion = std::env::args().any(|a| a == "--smoke-autoplay-depletion");
    let smoke_autoplay =
        smoke_autoplay_depletion || std::env::args().any(|a| a == "--smoke-autoplay");
    let performance_args = std::env::args()
        .position(|arg| arg == "--smoke-performance")
        .map(|at| {
            let args: Vec<_> = std::env::args().collect();
            let output = args
                .get(at + 1)
                .ok_or("Performance report path is missing")?;
            let source = args
                .get(at + 2)
                .ok_or("Local performance fixture is missing")?;
            let source = tide_playback::validate_playback_source(source)?;
            if !Path::new(&source).is_file() {
                return Err("Performance verification requires an existing local file".to_string());
            }
            if Path::new(output).exists() {
                return Err("Performance report already exists".to_string());
            }
            Ok::<_, String>((PathBuf::from(output), source))
        })
        .transpose()?;
    let local_listening_source = std::env::args()
        .skip_while(|a| a != "--smoke-local-listening")
        .nth(2);
    if let Some(source) = &local_listening_source {
        let source = tide_playback::validate_playback_source(source)?;
        if !Path::new(&source).is_file() {
            return Err("Local listening verification requires an existing audio file".into());
        }
    }
    let listening_seconds = std::env::args()
        .skip_while(|a| a != "--smoke-listening-session" && a != "--smoke-local-listening")
        .nth(1)
        .map(|s| s.parse::<u64>())
        .transpose()?
        // Allow an overnight continuity run without restarting the player each
        // hour. This limit applies only to the opt-in muted verification mode.
        .map(|seconds| seconds.clamp(300, 21_600));
    let smoke_skip_session = std::env::args().any(|a| a == "--smoke-early-skip-session");
    let smoke_early_skip =
        smoke_skip_session || std::env::args().any(|a| a == "--smoke-early-skip");
    if performance_args.is_some()
        || connection_smoke.is_some()
        || smoke_autoplay
        || listening_seconds.is_some()
        || smoke_early_skip
        || std::env::args()
            .any(|a| a == "--smoke-ui" || a == "--smoke-scroll-stress" || a == "--benchmark-mode")
    {
        settings = Settings {
            transient: true,
            volume: (performance_args.is_some()
                || smoke_autoplay
                || smoke_early_skip
                || listening_seconds.is_some())
            .then_some(0.0),
            // Opt-in: verify crossfade during a muted listening check.
            crossfade_seconds: std::env::args()
                .skip_while(|a| a != "--smoke-crossfade")
                .nth(1)
                .and_then(|value| value.parse().ok())
                .filter(|seconds| crossfade::LENGTHS.contains(seconds))
                .unwrap_or(0),
            ..Settings::default()
        };
    }
    if !discord::valid_id(settings.discord_application_id.trim()) {
        settings.discord_application_id = default_discord_application_id();
    }
    // Diagnostics against the real account: never save, play or resume.
    let drive_generated = std::env::args().any(|a| a == "--drive-generated-playlists");
    let drive_playback = std::env::args().any(|a| a == "--drive-playback");
    if drive_generated || drive_playback {
        settings.transient = true;
        settings.volume = Some(0.0);
        settings.playback_bookmark = None;
        settings.autoplay = false;
    }
    settings.queue.tracks.truncate(tide_core::MAX_QUEUE_TRACKS);
    if settings
        .queue
        .current
        .is_some_and(|i| i >= settings.queue.tracks.len())
    {
        settings.queue.current = None;
    }
    if sanitize_queue(&mut settings.queue) {
        save(&settings);
    }
    let test_mode = jam_ownership_smoke
        || performance_args.is_some()
        || (smoke_early_skip && !smoke_skip_session)
        || local_listening_source.is_some()
        || std::env::args()
            .any(|a| a == "--smoke-ui" || a == "--smoke-scroll-stress" || a == "--benchmark-mode");
    let provider = if test_mode {
        None
    } else {
        tide_provider::Provider::new().ok()
    };
    let connection_result = provider
        .as_ref()
        .map(|p| p.playback_connection())
        .transpose();
    let (saved_connection, cookie_lease, credential_error) = match connection_result {
        Ok(value) => {
            let (connection, lease) = value.unwrap_or((None, None));
            (connection, lease, None)
        }
        Err(error) => (None, None, Some(error)),
    };
    let (engine, error) = match credential_error.map_or_else(
        || {
            if connection_smoke.is_some() {
                tide_playback::start_connection_probe(
                    cookie_lease.as_ref().map(|l| l.path().to_path_buf()),
                    saved_connection.as_ref().map_or(0, |c| c.account_index),
                )
            } else if performance_args.is_some()
                || std::env::args().any(|a| a == "--smoke-ui" || a == "--smoke-scroll-stress")
            {
                tide_playback::start_local_benchmark()
            } else {
                tide_playback::start_with_account(
                    cookie_lease.as_ref().map(|l| l.path().to_path_buf()),
                    saved_connection.as_ref().map_or(0, |c| c.account_index),
                )
            }
        },
        Err,
    ) {
        Ok(e) => (Some(e), None),
        Err(e) => (None, Some(e)),
    };
    // `--smoke-scroll-stress N` scrolls an N-track synthetic playlist while
    // thumbnails complete; the feed replaces the network-backed cache.
    let scroll_stress: Option<usize> = std::env::args()
        .skip_while(|a| a != "--smoke-scroll-stress")
        .nth(1)
        .map(|n| n.parse().unwrap_or(1000));
    let (stress_cache, stress_feed) = if scroll_stress.is_some() {
        let (cache, feed) = artwork::ArtworkCache::new_synthetic();
        (Some(cache), Some(feed))
    } else {
        (None, None)
    };
    let state = Rc::new(RefCell::new(State {
        music_feedback: music_feedback::Music::new(
            test_mode
                || connection_smoke.is_some()
                || smoke_autoplay
                || smoke_early_skip
                || listening_seconds.is_some(),
        ),
        #[cfg(feature = "experimental-jams")]
        jam: jam::Jam::default(),
        settings,
        engine,
        generation: 0,
        playback_intent: 0,
        active_playback: false,
        load_requested_at: None,
        command_error: None,
        search_generation: 0,
        search_cancel: Arc::new(AtomicBool::new(false)),
        search_worker: None,
        saved_connection,
        pending_saved_connection: None,
        rejected_saved_connection: None,
        connection_retry: connection::AdoptionRetry::new(),
        connection_resume: None,
        waiting_play: None,
        connection_probe: connection_smoke.is_some(),
        provider,
        cookie_lease,
        pending_cookie_updates: std::collections::VecDeque::new(),
        cookie_update_retry_at: None,
        cookie_updates_applied: 0,
        cookie_updates_not_applied: 0,
        library_worker: None,
        queued_library_request: None,
        library_cancel: Arc::new(AtomicBool::new(false)),
        library_playlists: Vec::new(),
        library_rest: library_start::Rest::default(),
        library_browse: library_browse::Browse::default(),
        recommendations: Vec::new(),
        discovery: discovery::Discovery::default(),
        detail_tracks: Vec::new(),
        detail_playlist_page: None,
        detail_playlist_refresh: PlaylistPageRefresh::Current,
        detail_partial: false,
        detail_play_when_complete: None,
        related_tracks: Vec::new(),
        detail_cover_url: None,
        detail_save_target: None,
        home_shelf_first: std::collections::HashMap::new(),
        artist_page: Default::default(),
        artist_album_back: None,
        artist_origin: None,
        search_tracks: Vec::new(),
        search_cards: Vec::new(),
        search_query: String::new(),
        search_next: None,
        account_error: false,
        account_verified: false,
        library_action: LibraryAction::default(),
        library_request: None,
        library_retry: None,
        radio_requests: radio::RadioRequests::default(),
        autoplay_recent: std::collections::VecDeque::new(),
        unavailable_skipped: 0,
        sleep_timer: None,
        queue_context: None,
        crossfade: crossfade::Crossfade::default(),
        radio_resume_when_ready: false,
        volume_save_pending: false,
        detail_art_indices: RefCell::new(Vec::new()),
        queue_art_indices: RefCell::new(Vec::new()),
        artwork: RefCell::new(if let Some(cache) = stress_cache {
            cache
        } else if test_mode {
            artwork::ArtworkCache::new_disabled()
        } else {
            artwork::ArtworkCache::new()
        }),
    }));
    ui.set_account_connected(
        state
            .borrow()
            .provider
            .as_ref()
            .is_some_and(|p| p.is_connected()),
    );
    ui.set_account_status(
        if ui.get_account_connected() {
            "Saved session · refresh to verify the account"
        } else {
            "Connect your YouTube Music account locally"
        }
        .into(),
    );
    ui.set_light_mode(preferred_light_mode(&state.borrow().settings));
    ui.set_windows_theme_supported(cfg!(native_shell) && !test_mode);
    ui.set_mac_os(cfg!(target_os = "macos"));
    ui.set_linux(cfg!(target_os = "linux"));
    ui.set_notify_song_change(state.borrow().settings.notify_song_change);
    ui.set_follow_windows_theme(state.borrow().settings.follow_windows_theme);
    ui.set_recent_searches(recent_model(&state.borrow().settings));
    ui.set_recent_picks(picks_model(&state.borrow().settings));
    {
        let animations = state.borrow().settings.animations && !state.borrow().settings.transient;
        ui.global::<ControlMotion>().set_enabled(animations);
        ui.set_animations_enabled(state.borrow().settings.animations);
        ui.set_tint_window(state.borrow().settings.tint_window);
        ui.set_search_kind(search_results::ALL);
    }
    ui.set_greeting(greeting(platform::local_hour()).into());
    ui.set_compact_mode(state.borrow().settings.compact_mode);
    ui.set_library_grid(state.borrow().settings.library_grid);
    ui.set_autoplay_enabled(state.borrow().settings.autoplay);
    ui.set_skip_disliked(state.borrow().settings.skip_disliked);
    ui.set_auto_update_checks(state.borrow().settings.check_updates);
    ui.set_media_controls_enabled(state.borrow().settings.media_controls);
    ui.set_close_to_tray(state.borrow().settings.close_to_tray);
    ui.set_trackpad_swipe(state.borrow().settings.trackpad_swipe);
    ui.set_swipe_reversed(state.borrow().settings.swipe_reversed);
    ui.set_discord_presence_enabled(state.borrow().settings.discord_presence);
    ui.set_discord_application_id(
        state
            .borrow()
            .settings
            .discord_application_id
            .clone()
            .into(),
    );
    ui.set_mini_pinned(state.borrow().settings.mini_pinned);
    ui.set_mini_opacity(state.borrow().settings.mini_opacity.clamp(60, 100) as f32);
    {
        let s = state.borrow();
        ui.set_shortcut_toggle(shortcut_capture::display_shortcut(&s.settings.shortcuts[0]).into());
        ui.set_shortcut_next(shortcut_capture::display_shortcut(&s.settings.shortcuts[1]).into());
        ui.set_shortcut_previous(
            shortcut_capture::display_shortcut(&s.settings.shortcuts[2]).into(),
        );
    }
    ui.set_volume(state.borrow().settings.volume.unwrap_or(70.0) as f32);
    ui.set_volume_step_index(state.borrow().settings.volume_step_index);
    ui.set_repeat_enabled(state.borrow().settings.repeat);
    ui.set_paused(true);
    refresh(&ui, &state.borrow());
    {
        let state = state.borrow();
        if let Some(position) = saved_position(&state.settings) {
            let duration = state
                .settings
                .queue
                .current
                .and_then(|index| state.settings.queue.tracks.get(index))
                .and_then(|track| track.duration_seconds);
            if let Some(duration) = duration.filter(|duration| *duration as f64 > position) {
                ui.set_duration(duration as f32);
                ui.set_position(position as f32);
            }
        }
    }
    ui.set_status_text(
        error
            .unwrap_or_else(|| "Ready · paste a link, search, or open a file".into())
            .into(),
    );
    send(
        &mut state.borrow_mut(),
        &ui,
        PlaybackCommand::SetVolume(ui.get_volume() as f64),
    );
    audio_settings::install(&state, &ui);
    let picker_busy = Rc::new(PickerState::default());
    #[cfg(feature = "experimental-jams")]
    jam::install(&state, &ui, &picker_busy);
    let (tx, rx) = mpsc::sync_channel(2);
    let (library_tx, library_rx) = mpsc::sync_channel::<LibraryResult>(2);
    music_feedback::install(&state, &ui, &library_tx);
    about_links::install(&ui);
    app_prompts::install(
        &state,
        &ui,
        !test_mode
            && !std::env::args().any(|a| {
                a.starts_with("--smoke") || a.starts_with("--drive") || a.starts_with("--benchmark")
            }),
    );
    let _lyrics = lyrics::install(&state, &ui);
    {
        let state = state.clone();
        let weak = ui.as_weak();
        let tx = library_tx.clone();
        ui.on_load_related(move || {
            let Some(ui) = weak.upgrade() else {
                return;
            };
            let mut s = state.borrow_mut();
            s.related_tracks.clear();
            ui.set_related_rows(ModelRc::default());
            if s.library_worker.is_some() || !s.account_verified || !local_controls_allowed(&s) {
                ui.set_related_note("Wait for the current request, then reopen Related.".into());
                return;
            }
            let Some(video_id) = current_video_id(&s) else {
                ui.set_related_note("Play a YouTube Music song to see related tracks.".into());
                return;
            };
            request_library(&mut s, &ui, &tx, tide_provider::Request::Radio { video_id });
            if s.library_worker.is_some() {
                s.library_action = LibraryAction::Related {
                    generation: s.generation,
                };
                ui.set_related_note("Finding related songs…".into());
            } else {
                ui.set_related_note("Connect YouTube Music to see related tracks.".into());
            }
        });
    }
    {
        let state = state.clone();
        let weak = ui.as_weak();
        ui.on_queue_related(move |index| {
            let Some(ui) = weak.upgrade() else {
                return;
            };
            let mut s = state.borrow_mut();
            if !ui.get_related_open() || !s.account_verified || !local_controls_allowed(&s) {
                return;
            }
            if let Some(track) = usize::try_from(index)
                .ok()
                .and_then(|index| s.related_tracks.get(index))
                .cloned()
            {
                let before = s.settings.queue.tracks.len();
                queue_choice(&mut s, &ui, track, false);
                ui.set_related_note(
                    if s.settings.queue.tracks.len() > before {
                        "Added to your queue."
                    } else {
                        "Your queue is full."
                    }
                    .into(),
                );
            }
        });
    }
    {
        let state = state.clone();
        let weak = ui.as_weak();
        let tx = library_tx.clone();
        ui.on_play_radio(move || {
            if !local_controls_allowed(&state.borrow()) {
                return;
            }
            if let Some(u) = weak.upgrade() {
                let mut s = state.borrow_mut();
                advance_playback_intent(&mut s, &u);
                s.settings.autoplay = true;
                u.set_autoplay_enabled(true);
                save(&s.settings);
                request_radio(&mut s, &u, &tx, true);
            }
        });
    }
    {
        let state = state.clone();
        let weak = ui.as_weak();
        let tx = library_tx.clone();
        ui.on_shuffle_playlist(move |index| {
            if !local_controls_allowed(&state.borrow()) {
                return;
            }
            if let Some(u) = weak.upgrade() {
                let mut s = state.borrow_mut();
                if s.library_worker.is_some() {
                    return;
                }
                if let Some(playlist) = usize::try_from(index)
                    .ok()
                    .and_then(|index| s.library_playlists.get(index))
                    .cloned()
                {
                    request_library(
                        &mut s,
                        &u,
                        &tx,
                        tide_provider::Request::PlaylistShuffle {
                            id: Some(playlist.id),
                        },
                    );
                }
            }
        });
    }
    ui.set_account_index(
        state
            .borrow()
            .provider
            .as_ref()
            .map(|provider| provider.account_index() as i32)
            .unwrap_or(0),
    );
    let startup_account = std::env::args()
        .collect::<Vec<_>>()
        .windows(2)
        .find(|pair| pair[0] == "--account-index")
        .and_then(|pair| pair[1].parse::<u32>().ok())
        .filter(|index| *index < 10);
    if ui.get_account_connected()
        && !std::env::args().any(|a| a == "--connect-account")
        && startup_account.is_none()
    {
        request_library(
            &mut state.borrow_mut(),
            &ui,
            &library_tx,
            tide_provider::Request::LibraryStart,
        );
    }
    if let Some(index) = startup_account.filter(|_| !test_mode) {
        ui.set_account_open(true);
        request_library(
            &mut state.borrow_mut(),
            &ui,
            &library_tx,
            tide_provider::Request::SwitchAccount { index },
        );
    }
    {
        let state = state.clone();
        let weak = ui.as_weak();
        let tx = library_tx.clone();
        let picker_busy = picker_busy.clone();
        ui.on_switch_account(move |index| {
            if !local_controls_allowed(&state.borrow()) {
                return;
            }
            if let Some(u) = weak.upgrade() {
                if (0..10).contains(&index) {
                    picker_busy.cancel_account();
                    request_library(
                        &mut state.borrow_mut(),
                        &u,
                        &tx,
                        tide_provider::Request::SwitchAccount {
                            index: index as u32,
                        },
                    );
                }
            }
        });
    }
    {
        let state = state.clone();
        let weak = ui.as_weak();
        let tx = library_tx.clone();
        let picker_busy = picker_busy.clone();
        ui.on_connect_account(move || {
            if !local_controls_allowed(&state.borrow()) {
                return;
            }
            if let Some(u) = weak.upgrade() {
                connect_picker(&picker_busy, state.clone(), &u, tx.clone());
            }
        });
    }
    ui.set_zen_available(zen_profiles_dir().is_some());
    {
        // One click for people already signed in to YouTube Music in Zen,
        // including Family Link accounts that Google keeps out of embedded
        // sign-in windows. The helper picks the signed-in profile and the
        // session is verified online before it replaces anything.
        let state = state.clone();
        let weak = ui.as_weak();
        let tx = library_tx.clone();
        ui.on_connect_zen(move || {
            if !local_controls_allowed(&state.borrow()) {
                return;
            }
            let Some(u) = weak.upgrade() else {
                return;
            };
            let mut s = state.borrow_mut();
            if s.library_worker.is_some() {
                u.set_account_status(
                    "A request is still in progress. Try connecting again.".into(),
                );
                return;
            }
            let index = u.get_account_index().clamp(0, 9) as u32;
            request_library(
                &mut s,
                &u,
                &tx,
                tide_provider::Request::Connect {
                    database: None,
                    index,
                },
            );
        });
    }
    {
        let state = state.clone();
        let picker_busy = picker_busy.clone();
        ui.on_cancel_account(move || {
            if !local_controls_allowed(&state.borrow()) {
                return;
            }
            picker_busy.cancel_account();
            state.borrow().library_cancel.store(true, Ordering::Release);
        });
    }
    {
        let state = state.clone();
        let weak = ui.as_weak();
        let tx = library_tx.clone();
        let picker_busy = picker_busy.clone();
        ui.on_import_account(move || {
            if !local_controls_allowed(&state.borrow()) {
                return;
            }
            let state = Rc::downgrade(&state);
            let revision = picker_busy.account_revision.get();
            let selection = picker_busy.clone();
            let weak = weak.clone();
            let tx = tx.clone();
            let error_ui = weak.upgrade();
            let result = spawn_picker(&picker_busy, async move {
                let file = rfd::AsyncFileDialog::new()
                    .set_title("Import a YouTube Music session (Copy as cURL, headers, or JSON)")
                    .add_filter(
                        "Session files (cURL, headers, JSON)",
                        &["txt", "json", "curl", "sh"],
                    )
                    .pick_file()
                    .await;
                if selection.account_revision.get() != revision {
                    return;
                }
                let (Some(file), Some(u), Some(state)) = (file, weak.upgrade(), state.upgrade())
                else {
                    return;
                };
                let mut s = state.borrow_mut();
                if s.library_worker.is_some() || s.pending_saved_connection.is_some() {
                    u.set_account_status(
                        "A request is still in progress. Try importing again.".into(),
                    );
                    return;
                }
                let Some(provider) = s.provider.clone() else {
                    u.set_account_status("Secure account storage is unavailable".into());
                    return;
                };
                let path = file.path().to_owned();
                s.library_cancel.store(false, Ordering::Release);
                s.library_action = LibraryAction::Connect;
                s.library_request = None;
                s.queued_library_request = None;
                let cancel = s.library_cancel.clone();
                let tx = tx.clone();
                u.set_account_busy(true);
                u.set_account_status("Verifying your imported YouTube Music session…".into());
                s.library_worker = Some(std::thread::spawn(move || {
                    let result = match provider.import_session_file_verified(&path, cancel) {
                        Ok(()) => Ok(tide_provider::Response::Connected),
                        Err(tide_provider::SessionImportError::InvalidHeaders) => Err(
                            "That file did not contain valid YouTube Music cookies, Copy as cURL, or browser JSON."
                                .into(),
                        ),
                        Err(tide_provider::SessionImportError::SessionRejected) => Err(
                            "YouTube Music rejected that session. Copy a fresh request from a signed-in music.youtube.com tab."
                                .into(),
                        ),
                        Err(tide_provider::SessionImportError::VerificationUnavailable) => Err(
                            "YouTube Music could not verify that session right now. Check your connection and try again."
                                .into(),
                        ),
                        Err(tide_provider::SessionImportError::SessionChanged) => Err(
                            "Your saved connection changed during import. Retry if needed."
                                .into(),
                        ),
                        Err(tide_provider::SessionImportError::StorageError) => Err(
                            "Tide could not read the file or save the verified session."
                                .into(),
                        ),
                        Err(tide_provider::SessionImportError::Cancelled) => {
                            Err("Session import canceled.".into())
                        }
                    };
                    let _ = tx.try_send(result);
                }));
            });
            if let (Err(error), Some(u)) = (result, error_ui) {
                u.set_account_status(error.into());
            }
        });
    }
    {
        let state = state.clone();
        let weak = ui.as_weak();
        let tx = library_tx.clone();
        ui.on_refresh_library(move || {
            if let Some(u) = weak.upgrade() {
                let mut s = state.borrow_mut();
                if local_controls_allowed(&s) {
                    if let Some(saved) = s.rejected_saved_connection.take() {
                        stage_saved_connection(&mut s, &u, saved);
                        return;
                    }
                }
                library_browse::refresh(&mut s, &u, &tx);
            }
        });
    }
    {
        let state = state.clone();
        let weak = ui.as_weak();
        let tx = library_tx.clone();
        ui.on_refresh_recommendations(move || {
            if let Some(u) = weak.upgrade() {
                request_library(
                    &mut state.borrow_mut(),
                    &u,
                    &tx,
                    tide_provider::Request::Home,
                );
            }
        });
    }
    {
        let state = state.clone();
        let weak = ui.as_weak();
        let tx = library_tx.clone();
        ui.on_open_supermix(move || {
            if let Some(u) = weak.upgrade() {
                let mut s = state.borrow_mut();
                if s.pending_saved_connection.is_some() {
                    return;
                }
                u.set_jam_open(false);
                u.set_queue_open(false);
                request_library(&mut s, &u, &tx, tide_provider::Request::Supermix);
            }
        });
    }
    {
        let state = state.clone();
        let weak = ui.as_weak();
        let tx = library_tx.clone();
        ui.on_play_liked(move || {
            if let Some(u) = weak.upgrade() {
                let mut s = state.borrow_mut();
                if s.pending_saved_connection.is_some() {
                    return;
                }
                u.set_jam_open(false);
                u.set_queue_open(false);
                request_library(&mut s, &u, &tx, tide_provider::Request::Liked { page: 0 });
            }
        });
    }
    {
        let state = state.clone();
        let weak = ui.as_weak();
        let tx = library_tx.clone();
        ui.on_select_library_playlist(move |index| {
            if let Some(u) = weak.upgrade() {
                let mut s = state.borrow_mut();
                if let Some(p) = usize::try_from(index)
                    .ok()
                    .and_then(|i| s.library_playlists.get(i))
                    .cloned()
                {
                    request_library(
                        &mut s,
                        &u,
                        &tx,
                        tide_provider::Request::Playlist { id: p.id, page: 0 },
                    );
                }
            }
        });
    }
    {
        let state = state.clone();
        let weak = ui.as_weak();
        let tx = library_tx.clone();
        let album_state = state.clone();
        let album_weak = weak.clone();
        let album_tx = tx.clone();
        ui.on_open_artist_release(move |index| {
            if let Some(u) = album_weak.upgrade() {
                artists::open_release(&mut album_state.borrow_mut(), &u, &album_tx, index);
            }
        });
        ui.on_select_recommendation(move |index| {
            if let Some(u) = weak.upgrade() {
                let mut s = state.borrow_mut();
                if let Some(card) = usize::try_from(index)
                    .ok()
                    .and_then(|i| s.recommendations.get(i))
                    .cloned()
                {
                    open_provider_card(&mut s, &u, &tx, card);
                }
            }
        });
    }
    {
        let state = state.clone();
        let weak = ui.as_weak();
        let picker_busy = picker_busy.clone();
        ui.on_disconnect_account(move || {
            if !local_controls_allowed(&state.borrow()) {
                return;
            }
            picker_busy.cancel_account();
            if let Some(u) = weak.upgrade() {
                let mut s = state.borrow_mut();
                library_start::drop_play(&mut s, &u);
                if s.library_worker.is_some() {
                    return;
                }
                let result = s
                    .provider
                    .as_ref()
                    .map(|p| p.disconnect())
                    .unwrap_or(Ok(()));
                match result {
                    Ok(()) => {
                        configure_account_playback(&mut s, &u);
                        s.settings.saved_dislikes = Default::default();
                        save(&s.settings);
                        s.library_playlists.clear();
                        library_browse::reset(&mut s, &u);
                        s.recommendations.clear();
                        s.discovery.clear();
                        refresh_library_models(&s, &u);
                        u.set_account_connected(false);
                        u.set_account_name("".into());
                        u.set_account_status("Disconnected · session removed from Tide".into());
                    }
                    Err(error) => u.set_account_status(error.into()),
                }
            }
        });
    }
    {
        let state = state.clone();
        let weak = ui.as_weak();
        ui.on_play_detail(move || {
            if !local_controls_allowed(&state.borrow()) {
                return;
            }
            if let Some(u) = weak.upgrade() {
                let mut s = state.borrow_mut();
                start_detail_tracks(&mut s, &u, 0, false);
            }
        });
    }
    {
        let state = state.clone();
        let weak = ui.as_weak();
        let tx = library_tx.clone();
        ui.on_shuffle_detail(move || {
            if !local_controls_allowed(&state.borrow()) {
                return;
            }
            if let Some(u) = weak.upgrade() {
                let mut s = state.borrow_mut();
                if !u.get_detail_open() || u.get_detail_busy() {
                    return;
                }
                if detail_collection_shuffle(&s, &u) {
                    let id = match &s.detail_playlist_page {
                        Some(tide_provider::Request::Playlist { id, .. }) => Some(id.clone()),
                        Some(tide_provider::Request::Liked { .. }) => None,
                        _ => return,
                    };
                    request_library(
                        &mut s,
                        &u,
                        &tx,
                        tide_provider::Request::PlaylistShuffle { id },
                    );
                    return;
                }
                start_detail_tracks(&mut s, &u, 0, true);
            }
        });
    }
    {
        let state = state.clone();
        let weak = ui.as_weak();
        let tx = library_tx.clone();
        ui.on_change_playlist_page(move |forward| {
            let Some(u) = weak.upgrade() else { return };
            let mut s = state.borrow_mut();
            if u.get_detail_is_artist()
                || !u.get_detail_open()
                || u.get_detail_busy()
                || u.get_collection_busy()
                || s.detail_playlist_refresh != PlaylistPageRefresh::Current
                || (forward && !u.get_next_page())
                || (!forward && !u.get_previous_page())
            {
                return;
            }
            if let Some(mut request) = s.detail_playlist_page.clone() {
                match &mut request {
                    tide_provider::Request::Playlist { page, .. }
                    | tide_provider::Request::Liked { page } => {
                        *page = if forward {
                            page.saturating_add(1)
                        } else {
                            page.saturating_sub(1)
                        };
                    }
                    _ => return,
                }
                request_library(&mut s, &u, &tx, request);
            }
        });
    }
    {
        let state = state.clone();
        let weak = ui.as_weak();
        ui.on_select_detail_track(move |index| {
            if let Some(u) = weak.upgrade() {
                let mut s = state.borrow_mut();
                if let Ok(index) = usize::try_from(index) {
                    start_detail_tracks(&mut s, &u, index, false);
                }
            }
        });
    }
    {
        let state = state.clone();
        let weak = ui.as_weak();
        ui.on_select_search_track(move |index| {
            if let Some(u) = weak.upgrade() {
                let mut s = state.borrow_mut();
                if let Some(track) = usize::try_from(index)
                    .ok()
                    .and_then(|i| s.search_tracks.get(i))
                    .cloned()
                {
                    remember_pick(&mut s.settings, &track);
                    u.set_recent_picks(picks_model(&s.settings));
                    if !start_tracks(&mut s, &u, vec![track], 0, false) {
                        save(&s.settings);
                    }
                }
            }
        });
    }
    {
        let state = state.clone();
        let weak = ui.as_weak();
        ui.on_queue_search_track(move |index, next| {
            if let Some(u) = weak.upgrade() {
                let mut s = state.borrow_mut();
                if let Some(t) = usize::try_from(index)
                    .ok()
                    .and_then(|i| s.search_tracks.get(i))
                    .cloned()
                {
                    queue_choice(&mut s, &u, t, next);
                }
            }
        });
    }
    {
        let state = state.clone();
        let weak = ui.as_weak();
        ui.on_queue_search_card(move |index, next| {
            if let Some(u) = weak.upgrade() {
                let mut s = state.borrow_mut();
                if let Some(t) = usize::try_from(index)
                    .ok()
                    .and_then(|i| search_results::song(&s, i))
                {
                    queue_choice(&mut s, &u, t, next);
                }
            }
        });
    }
    {
        let state = state.clone();
        let weak = ui.as_weak();
        ui.on_queue_detail_track(move |index, next| {
            if let Some(u) = weak.upgrade() {
                let mut s = state.borrow_mut();
                if let Some(t) = usize::try_from(index)
                    .ok()
                    .and_then(|i| s.detail_tracks.get(i))
                    .cloned()
                {
                    queue_choice(&mut s, &u, t, next);
                }
            }
        });
    }
    {
        let state = state.clone();
        let weak = ui.as_weak();
        ui.on_requeue_track(move |index, next| {
            if !local_controls_allowed(&state.borrow()) {
                return;
            }
            if let Some(u) = weak.upgrade() {
                let mut s = state.borrow_mut();
                if let Some(t) = usize::try_from(index)
                    .ok()
                    .and_then(|i| s.settings.queue.tracks.get(i))
                    .cloned()
                {
                    if usize::try_from(index)
                        .ok()
                        .is_some_and(|i| s.settings.queue.current.is_none_or(|current| i > current))
                    {
                        s.settings.queue.remove(index as usize);
                    }
                    queue_choice(&mut s, &u, t, next);
                }
            }
        });
    }
    {
        let state = state.clone();
        let weak = ui.as_weak();
        ui.on_queue_recommendation(move |index, next| {
            if let Some(u) = weak.upgrade() {
                let mut s = state.borrow_mut();
                if let Some(c) = usize::try_from(index)
                    .ok()
                    .and_then(|i| s.recommendations.get(i))
                    .filter(|c| c.kind == "song")
                    .cloned()
                {
                    queue_choice(&mut s, &u, recommendation_track(&c), next);
                }
            }
        });
    }
    {
        let state = state.clone();
        let weak = ui.as_weak();
        let tx = library_tx.clone();
        ui.on_open_artist(move |source, index| {
            let Some(u) = weak.upgrade() else {
                return;
            };
            let mut s = state.borrow_mut();
            let i = usize::try_from(index).ok();
            let track = match source {
                0 => i.and_then(|i| s.settings.queue.tracks.get(i)).cloned(),
                1 => i.and_then(|i| s.detail_tracks.get(i)).cloned(),
                2 => i.and_then(|i| s.search_tracks.get(i)).cloned(),
                3 => i
                    .and_then(|i| s.recommendations.get(i))
                    .filter(|c| c.kind == "song")
                    .map(recommendation_track),
                4 => s
                    .settings
                    .queue
                    .current
                    .and_then(|i| s.settings.queue.tracks.get(i))
                    .cloned(),
                5 => i.and_then(|index| library_browse::song(&s, index)),
                6 => i.and_then(|index| search_results::song(&s, index)),
                _ => None,
            };
            if let Some(track) = track.filter(|_| !wait_for_rest(&mut s, &u)) {
                artists::open(&mut s, &u, &tx, track);
            }
        });
    }
    {
        let state = state.clone();
        let weak = ui.as_weak();
        let tx = library_tx.clone();
        ui.on_choose_artist(move |index| {
            let Some(u) = weak.upgrade() else {
                return;
            };
            let Some(artist) = usize::try_from(index)
                .ok()
                .and_then(|i| u.get_artist_choices().row_data(i))
            else {
                return;
            };
            let artist = tide_core::Artist {
                id: artist.id.to_string(),
                name: artist.name.to_string(),
            };
            if !artist.is_valid() {
                return;
            }
            let mut s = state.borrow_mut();
            u.set_artist_picker_open(false);
            u.set_detail_title(artist.name.into());
            u.set_detail_busy(true);
            request_library(
                &mut s,
                &u,
                &tx,
                tide_provider::Request::Artist { id: artist.id },
            );
        });
    }
    {
        let state = state.clone();
        let weak = ui.as_weak();
        ui.on_back_detail(move || {
            if let Some(u) = weak.upgrade() {
                artists::back(&mut state.borrow_mut(), &u);
            }
        });
    }
    {
        let weak = ui.as_weak();
        let state = state.clone();
        ui.on_close_detail(move || {
            if let Some(u) = weak.upgrade() {
                if artists::back_from_release(&mut state.borrow_mut(), &u) {
                    return;
                }
                if u.get_detail_open() {
                    u.set_forward_collection(!u.get_detail_is_artist() && !u.get_detail_busy());
                    u.set_playlist_manage_mode(0);
                }
                u.set_detail_open(false);
                u.set_artist_picker_open(false);
                let mut s = state.borrow_mut();
                s.artist_origin = None;
                artists::forget_queued(&mut s);
            }
        });
    }
    {
        let weak = ui.as_weak();
        ui.on_skip_error(move || {
            if let Some(u) = weak.upgrade() {
                u.invoke_next_track();
            }
        });
        let weak = ui.as_weak();
        let error_state = state.clone();
        ui.on_dismiss_error(move || {
            if let Some(u) = weak.upgrade() {
                error_state.borrow_mut().command_error = None;
                u.set_error_message("".into());
                u.set_error_retryable(false);
                u.set_playback_error_action("".into());
            }
        });
    }
    {
        let weak = ui.as_weak();
        let state = state.clone();
        ui.on_close_search(move || {
            if let Some(u) = weak.upgrade() {
                let mut s = state.borrow_mut();
                s.search_cancel.store(true, Ordering::Release);
                s.search_generation = s.search_generation.wrapping_add(1);
                s.search_worker = None;
                u.set_search_busy(false);
                // Forward can reopen these results, whose next page was canceled.
                if u.get_search_more() == search_results::more::LOADING {
                    u.set_search_more(search_results::more::READY);
                }
                u.set_search_open(false);
            }
        });
    }
    {
        let state = state.clone();
        let weak = ui.as_weak();
        let tx = library_tx.clone();
        ui.on_retry_error(move || {
            if !local_controls_allowed(&state.borrow()) {
                return;
            }
            if let Some(u) = weak.upgrade() {
                let mut s = state.borrow_mut();
                if s.account_error {
                    u.set_account_open(true);
                } else {
                    if s.library_worker.is_some() && s.library_retry.is_some() {
                        return;
                    }
                    u.set_error_message("".into());
                    if !u.get_error_retryable() {
                        s.command_error = None;
                        return;
                    }
                    if s.engine
                        .as_ref()
                        .is_some_and(|e| e.snapshot().error.is_some())
                    {
                        let snapshot = s.engine.as_ref().unwrap().snapshot();
                        if snapshot.generation == s.generation && play(&mut s, &u) {
                            send(&mut s, &u, PlaybackCommand::Seek(snapshot.position));
                            send(&mut s, &u, PlaybackCommand::SetPaused(snapshot.paused));
                            u.set_paused(snapshot.paused);
                        }
                    } else if let Some((request, intent)) = s.library_retry.take() {
                        if intent.is_none_or(|intent| intent == s.playback_intent) {
                            request_library(&mut s, &u, &tx, request);
                        }
                    } else if matches!(s.library_action, LibraryAction::Radio { .. })
                        && s.account_verified
                    {
                        s.radio_requests.reset();
                        s.radio_resume_when_ready = !s.active_playback && s.settings.autoplay;
                        request_radio(&mut s, &u, &tx, false);
                    } else {
                        play(&mut s, &u);
                    }
                }
            }
        });
    }
    {
        let state = state.clone();
        let weak = ui.as_weak();
        let tx = library_tx.clone();
        ui.on_start_track_radio(move |context, index| {
            if !local_controls_allowed(&state.borrow()) {
                return;
            }
            if let Some(u) = weak.upgrade() {
                let mut s = state.borrow_mut();
                let index = usize::try_from(index).ok();
                let track = index.and_then(|i| match context {
                    0 => s.settings.queue.tracks.get(i).cloned(),
                    1 => s.detail_tracks.get(i).cloned(),
                    2 => s.search_tracks.get(i).cloned(),
                    3 => s
                        .recommendations
                        .get(i)
                        .filter(|c| c.kind == "song")
                        .map(recommendation_track),
                    5 => library_browse::song(&s, i),
                    6 => search_results::song(&s, i),
                    _ => None,
                });
                if let Some(track) = track {
                    if wait_for_rest(&mut s, &u) {
                        return;
                    }
                    if s.library_worker.is_some() {
                        music_feedback::notice(
                            &mut s,
                            &u,
                            "Wait for the current music request, then try radio again",
                        );
                        return;
                    }
                    let Some(video_id) = source_video_id(&track.source) else {
                        music_feedback::notice(
                            &mut s,
                            &u,
                            "Song radio is available for YouTube Music tracks.",
                        );
                        return;
                    };
                    if !s.account_verified {
                        music_feedback::notice(
                            &mut s,
                            &u,
                            "Connect YouTube Music in Account to preview song radio.",
                        );
                        return;
                    }
                    request_library_view(
                        &mut s,
                        &u,
                        &tx,
                        tide_provider::Request::Radio { video_id },
                        Some(track),
                    );
                    if u.get_detail_navigation() == "radio" {
                        u.set_queue_open(false);
                    }
                }
            }
        });
    }
    {
        let state = state.clone();
        let weak = ui.as_weak();
        ui.on_reorder_queue_track(move |index, target| {
            if !local_controls_allowed(&state.borrow()) {
                return;
            }
            if let Some(u) = weak.upgrade() {
                let mut s = state.borrow_mut();
                if let (Ok(index), Ok(target)) = (usize::try_from(index), usize::try_from(target)) {
                    if s.settings.queue.move_upcoming_to(index, target) {
                        advance_playback_intent(&mut s, &u);
                        refresh(&u, &s);
                        save(&s.settings);
                    }
                }
            }
        });
    }
    {
        let weak = ui.as_weak();
        ui.on_open_account_help(move || {
            if let Err(error) = platform::open_web_page(
                "https://github.com/yotam1001/tide-music/blob/main/docs/ACCOUNT_SETUP.md",
            ) {
                if let Some(u) = weak.upgrade() {
                    u.set_account_status(error.into());
                }
            }
        });
    }
    {
        let refresh_companion = |u: &AppWindow| {
            let Ok(exe) = std::env::current_exe() else {
                u.set_companion_setup_available(false);
                return;
            };
            let status = tide_provider::browser_companion::status(&exe);
            u.set_companion_setup_available(
                cfg!(any(target_os = "macos", target_os = "linux")) && status.host_path.is_some(),
            );
            u.set_companion_extension_bundled(status.extension_dir.is_some());
            let summary = if status.registered_browsers.is_empty() {
                "Connected browsers: none yet".to_string()
            } else {
                let labels: Vec<&str> = status
                    .registered_browsers
                    .iter()
                    .map(|browser| browser.label())
                    .collect();
                format!("Connected browsers: {}", labels.join(", "))
            };
            u.set_companion_registered_summary(summary.into());
            if u.get_companion_extension_id().is_empty() {
                if let Some(first_id) = status.allowed_extension_ids.first() {
                    u.set_companion_extension_id(first_id.clone().into());
                }
            }
        };
        refresh_companion(&ui);
        let state_reg = state.clone();
        let weak = ui.as_weak();
        ui.on_register_companion_browser(move |browser_index, extension_id| {
            if !local_controls_allowed(&state_reg.borrow()) {
                return;
            }
            let Some(u) = weak.upgrade() else {
                return;
            };
            let Some(&browser) = tide_provider::browser_companion::MacBrowser::ALL
                .get(usize::try_from(browser_index).unwrap_or(usize::MAX))
            else {
                u.set_companion_setup_status("Select a supported browser first.".into());
                return;
            };
            let Ok(exe) = std::env::current_exe() else {
                u.set_companion_setup_status("Could not locate Tide’s executable.".into());
                return;
            };
            let trimmed = extension_id.trim();
            let ext_arg = (!trimmed.is_empty()).then_some(trimmed);
            match tide_provider::browser_companion::register_macos_browser(&exe, browser, ext_arg) {
                Ok(message) => {
                    refresh_companion(&u);
                    u.set_companion_setup_status(message.into());
                }
                Err(error) => u.set_companion_setup_status(error.into()),
            }
        });
        let state_unreg = state.clone();
        let weak = ui.as_weak();
        ui.on_unregister_companion_browser(move |browser_index| {
            if !local_controls_allowed(&state_unreg.borrow()) {
                return;
            }
            let Some(u) = weak.upgrade() else {
                return;
            };
            let Some(&browser) = tide_provider::browser_companion::MacBrowser::ALL
                .get(usize::try_from(browser_index).unwrap_or(usize::MAX))
            else {
                u.set_companion_setup_status("Select a supported browser first.".into());
                return;
            };
            match tide_provider::browser_companion::unregister_macos_browser(browser) {
                Ok(true) => {
                    refresh_companion(&u);
                    u.set_companion_setup_status(
                        format!(
                            "Removed Tide browser companion registration for {}.",
                            browser.label()
                        )
                        .into(),
                    );
                }
                Ok(false) => {
                    refresh_companion(&u);
                    u.set_companion_setup_status(
                        format!("{} was not registered.", browser.label()).into(),
                    );
                }
                Err(error) => u.set_companion_setup_status(error.into()),
            }
        });
        let weak = ui.as_weak();
        ui.on_reveal_companion_extension(move || {
            let Some(u) = weak.upgrade() else {
                return;
            };
            let target = std::env::current_exe()
                .ok()
                .and_then(|exe| tide_provider::browser_companion::bundled_extension_dir(&exe))
                .map(|root| {
                    let sub = if u.get_companion_browser_index() == 4 {
                        root.join("firefox")
                    } else {
                        root.join("chromium")
                    };
                    if sub.is_dir() {
                        sub
                    } else {
                        root
                    }
                });
            let Some(dir) = target else {
                u.set_companion_setup_status(
                    "Bundled browser companion extension folder was not found.".into(),
                );
                return;
            };
            if let Err(error) = platform::reveal_in_file_manager(&dir) {
                u.set_companion_setup_status(error.into());
            }
        });
        let weak = ui.as_weak();
        ui.on_open_ytmusic_browser(move || {
            if let Err(error) = platform::open_web_page("https://music.youtube.com/") {
                if let Some(u) = weak.upgrade() {
                    u.set_companion_setup_status(error.into());
                }
            }
        });
    }
    {
        let state = state.clone();
        let weak = ui.as_weak();
        let tx = tx.clone();
        ui.on_add_source(move |input| {
            let Some(ui) = weak.upgrade() else {
                return;
            };
            let input = input.trim();
            if input.is_empty() {
                return;
            }
            if input.len() > 2048 {
                music_feedback::notice(&mut state.borrow_mut(), &ui, "Link or query too long");
                return;
            }
            let mut state = state.borrow_mut();
            if input.starts_with("http://")
                || input.starts_with("https://")
                || Path::new(input).is_file()
            {
                #[cfg(feature = "experimental-jams")]
                if jam::following(&state) {
                    jam::request_source(&state, &ui, input);
                    return;
                }
                if add(&mut state, &ui, input.into()) {
                    ui.set_source_input("".into());
                }
            } else if input.contains("://") {
                music_feedback::notice(
                    &mut state,
                    &ui,
                    "Only http/https links and local files are supported",
                );
            } else {
                remember_search(&mut state.settings, input);
                ui.set_recent_searches(recent_model(&state.settings));
                save(&state.settings);
                search_results::start(&mut state, &ui, &tx, input.to_owned(), ui.get_search_kind());
            }
        });
    }
    {
        let detail_state = state.clone();
        let weak = ui.as_weak();
        ui.on_filter_detail(move || {
            if let Some(u) = weak.upgrade() {
                u.set_detail_artwork_y(0.0);
                refresh_content_models(&detail_state.borrow(), &u);
            }
        });
        let state = state.clone();
        let weak = ui.as_weak();
        ui.on_filter_queue(move || {
            if let Some(u) = weak.upgrade() {
                u.set_queue_artwork_y(0.0);
                refresh(&u, &state.borrow());
            }
        });
    }
    // All callbacks work on one queue and one playback engine, regardless of view.
    macro_rules! bind {
        ($method:ident, |$s:ident, $u:ident| $body:block) => {{
            let state = state.clone();
            let weak = ui.as_weak();
            ui.$method(move || {
                if let Some($u) = weak.upgrade() {
                    let mut $s = state.borrow_mut();
                    if !local_controls_allowed(&$s) {
                        return;
                    }
                    $body
                }
            });
        }};
    }
    // Preferences that never touch playback or the queue also work for a Jam
    // guest. `save` waits while the queue is borrowed; leaving the Jam saves.
    macro_rules! bind_preference {
        ($method:ident, |$s:ident, $u:ident| $body:block) => {{
            let state = state.clone();
            let weak = ui.as_weak();
            ui.$method(move || {
                if let Some($u) = weak.upgrade() {
                    let mut $s = state.borrow_mut();
                    $body
                }
            });
        }};
    }
    bind_preference!(on_toggle_tint_window, |s, u| {
        s.settings.tint_window = !s.settings.tint_window;
        u.set_tint_window(s.settings.tint_window);
        save(&s.settings);
    });
    bind_preference!(on_toggle_animations, |s, u| {
        s.settings.animations = !s.settings.animations;
        u.set_animations_enabled(s.settings.animations);
        u.global::<ControlMotion>()
            .set_enabled(s.settings.animations);
        save(&s.settings);
    });
    bind_preference!(on_clear_recent_searches, |s, u| {
        s.settings.recent_searches.clear();
        s.settings.recent_picks.clear();
        u.set_recent_searches(recent_model(&s.settings));
        u.set_recent_picks(picks_model(&s.settings));
        u.set_suggested_picks(ModelRc::default());
        save(&s.settings);
    });
    {
        let state = state.clone();
        let weak = ui.as_weak();
        ui.on_play_recent_pick(move |index| {
            if let Some(u) = weak.upgrade() {
                let mut s = state.borrow_mut();
                if let Some(track) = usize::try_from(index)
                    .ok()
                    .and_then(|i| s.settings.recent_picks.get(i))
                    .cloned()
                {
                    remember_pick(&mut s.settings, &track);
                    u.set_recent_picks(picks_model(&s.settings));
                    u.set_suggested_picks(ModelRc::default());
                    if !start_tracks(&mut s, &u, vec![track], 0, false) {
                        save(&s.settings);
                    }
                }
            }
        });
    }
    {
        // Opening Now Playing fetches its large cover; closing drops it.
        let state = state.clone();
        let weak = ui.as_weak();
        ui.on_now_playing_toggled(move || {
            if let Some(u) = weak.upgrade() {
                patch_queue_artwork(&u, &state.borrow());
            }
        });
    }
    {
        // Immediately refresh visible artwork/models on page switches instead of
        // waiting up to 250 ms for the next timer tick.
        let state = state.clone();
        let weak = ui.as_weak();
        ui.on_page_switched(move || {
            // Slint can report the change while a command still holds the state;
            // the regular timer then refreshes the page.
            if let (Some(u), Ok(s)) = (weak.upgrade(), state.try_borrow()) {
                if u.get_detail_open() {
                    patch_detail_artwork(&s, &u);
                } else if u.get_search_open() {
                    refresh_search_models(&s, &u);
                } else {
                    refresh_library_models(&s, &u);
                }
                if u.get_queue_open() || u.get_jam_queue_visible() {
                    patch_queue_artwork(&u, &s);
                }
            }
        });
    }
    bind!(on_cycle_sleep_timer, |s, u| {
        let now = Instant::now();
        s.sleep_timer = next_sleep_timer(s.sleep_timer, now);
        u.set_sleep_label(sleep_label(s.sleep_timer, now).into());
    });
    bind!(on_toggle_pause, |s, u| {
        if library_start::drop_play(&mut s, &u) {
            return;
        }
        if s.connection_resume.is_none() && !s.active_playback && s.settings.queue.current.is_some()
        {
            resume_or_play(&mut s, &u);
        } else {
            send(&mut s, &u, PlaybackCommand::TogglePause);
        }
    });
    {
        let state = state.clone();
        let weak = ui.as_weak();
        let tx = library_tx.clone();
        ui.on_next_track(move || {
            if let Some(u) = weak.upgrade() {
                let mut s = state.borrow_mut();
                #[cfg(feature = "experimental-jams")]
                if jam::following(&s) {
                    jam::request_skip(&s, &u);
                    return;
                }
                next_track(&mut s, &u, &tx);
            }
        });
    }
    bind!(on_previous_track, |s, u| {
        let previous = s.settings.queue.current;
        if s.settings.queue.previous_track().is_some() && !play(&mut s, &u) {
            s.settings.queue.current = previous;
            refresh(&u, &s);
        }
    });
    bind!(on_shuffle_queue, |s, u| {
        advance_playback_intent(&mut s, &u);
        let seed = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map_or(1, |t| t.as_nanos() as u64);
        s.settings.queue.shuffle_upcoming(seed);
        refresh(&u, &s);
        save(&s.settings);
        u.set_status_text("Upcoming tracks shuffled".into());
    });
    bind!(on_toggle_repeat, |s, u| {
        s.settings.repeat = !s.settings.repeat;
        u.set_repeat_enabled(s.settings.repeat);
        refresh(&u, &s);
        save(&s.settings);
    });
    bind_preference!(on_switch_mode, |s, u| {
        s.settings.follow_windows_theme = false;
        u.set_follow_windows_theme(false);
        s.settings.light_mode = !u.get_light_mode();
        u.set_light_mode(s.settings.light_mode);
        save(&s.settings);
    });
    bind_preference!(on_toggle_follow_windows_theme, |s, u| {
        s.settings.follow_windows_theme = !s.settings.follow_windows_theme;
        u.set_follow_windows_theme(s.settings.follow_windows_theme);
        u.set_light_mode(preferred_light_mode(&s.settings));
        save(&s.settings);
    });
    {
        let state = state.clone();
        let weak = ui.as_weak();
        ui.on_poll_windows_theme(move || {
            if let Some(ui) = weak.upgrade() {
                let theme = preferred_light_mode(&state.borrow().settings);
                if ui.get_light_mode() != theme {
                    ui.set_light_mode(theme);
                }
            }
        });
    }
    {
        let state = state.clone();
        let weak = ui.as_weak();
        ui.on_home_shelf_scrolled(move |start, first| {
            if let Some(u) = weak.upgrade() {
                let (Ok(start), Ok(first)) = (usize::try_from(start), usize::try_from(first))
                else {
                    return;
                };
                let mut s = state.borrow_mut();
                if s.home_shelf_first.get(&start) != Some(&first) {
                    s.home_shelf_first.insert(start, first);
                    refresh_library_models(&s, &u);
                }
            }
        });
    }
    {
        let state = state.clone();
        let weak = ui.as_weak();
        ui.on_library_filter_changed(move || {
            if let Some(u) = weak.upgrade() {
                u.set_library_artwork_y(0.0);
                refresh_library_models(&state.borrow(), &u);
            }
        });
    }
    bind_preference!(on_toggle_library_view, |s, u| {
        s.settings.library_grid = !u.get_library_grid();
        u.set_library_grid(s.settings.library_grid);
        u.set_library_artwork_y(0.0);
        refresh_library_models(&s, &u);
        save(&s.settings);
    });
    // The full window's state before compact mode: maximized, or its size.
    // None (e.g. Tide started in compact mode) returns to full screen.
    let before_compact: Rc<Cell<Option<(bool, slint::LogicalSize)>>> = Rc::new(Cell::new(None));
    let compact_memory = before_compact.clone();
    bind_preference!(on_toggle_compact, |s, u| {
        s.settings.compact_mode = !u.get_compact_mode();
        u.set_compact_mode(s.settings.compact_mode);
        if !u.get_collapsed() {
            if s.settings.compact_mode {
                compact_memory.set(Some((
                    u.window().is_maximized(),
                    u.window().size().to_logical(u.window().scale_factor()),
                )));
                resize_after_unmaximize(&u, slint::LogicalSize::new(780.0, 720.0));
            } else {
                restore_window(&u, compact_memory.take());
            }
        }
        save(&s.settings);
    });
    bind_preference!(on_toggle_trackpad_swipe, |s, u| {
        s.settings.trackpad_swipe = !s.settings.trackpad_swipe;
        u.set_trackpad_swipe(s.settings.trackpad_swipe);
        save(&s.settings);
    });
    bind_preference!(on_toggle_swipe_reversed, |s, u| {
        s.settings.swipe_reversed = !s.settings.swipe_reversed;
        u.set_swipe_reversed(s.settings.swipe_reversed);
        save(&s.settings);
    });
    {
        let state = state.clone();
        let weak = ui.as_weak();
        ui.on_open_touchpad_settings(move || {
            if let (Err(error), Some(u)) = (tide_windows::open_touchpad_settings(), weak.upgrade())
            {
                music_feedback::notice(&mut state.borrow_mut(), &u, &error);
            }
        });
    }
    bind_preference!(on_toggle_close_to_tray, |s, u| {
        s.settings.close_to_tray = !s.settings.close_to_tray;
        u.set_close_to_tray(s.settings.close_to_tray);
        save(&s.settings);
    });
    bind_preference!(on_toggle_notify_song_change, |s, u| {
        s.settings.notify_song_change = !s.settings.notify_song_change;
        u.set_notify_song_change(s.settings.notify_song_change);
        save(&s.settings);
    });
    bind_preference!(on_toggle_media_controls, |s, u| {
        s.settings.media_controls = !s.settings.media_controls;
        u.set_media_controls_enabled(s.settings.media_controls);
        save(&s.settings);
    });
    {
        // The mini player's size button: mini, then the smaller mini.
        let weak = ui.as_weak();
        ui.on_shrink_mini(move || {
            if let Some(u) = weak.upgrade() {
                if u.get_collapsed() && !u.get_mini_small() {
                    u.set_mini_small(true);
                    resize_after_unmaximize(&u, mini_size(&u));
                }
            }
        });
    }
    bind_preference!(on_toggle_mini_pin, |s, u| {
        s.settings.mini_pinned = !s.settings.mini_pinned;
        u.set_mini_pinned(s.settings.mini_pinned);
        save(&s.settings);
    });
    {
        let state = state.clone();
        let weak = ui.as_weak();
        ui.on_change_mini_opacity(move |value| {
            if let Some(u) = weak.upgrade() {
                let mut s = state.borrow_mut();
                s.settings.mini_opacity = if value.is_finite() {
                    value.round().clamp(60.0, 100.0) as u8
                } else {
                    100
                };
                u.set_mini_opacity(s.settings.mini_opacity as f32);
                s.volume_save_pending = true;
            }
        });
    }
    bind_preference!(on_toggle_discord_presence, |s, u| {
        // Normal users connect to Tide's registered app, without developer setup.
        s.settings.discord_application_id = default_discord_application_id();
        u.set_discord_application_id(s.settings.discord_application_id.clone().into());
        s.settings.discord_presence = !s.settings.discord_presence;
        u.set_discord_presence_enabled(s.settings.discord_presence);
        save(&s.settings);
    });
    bind_preference!(on_toggle_update_checks, |s, u| {
        s.settings.check_updates = !s.settings.check_updates;
        u.set_auto_update_checks(s.settings.check_updates);
        save(&s.settings);
    });
    {
        let state = state.clone();
        let weak = ui.as_weak();
        ui.on_set_volume_step(move |index| {
            if let Some(ui) = weak.upgrade().filter(|_| (0..=3).contains(&index)) {
                let mut state = state.borrow_mut();
                state.settings.volume_step_index = index;
                ui.set_volume_step_index(index);
                save(&state.settings);
            }
        });
    }
    bind!(on_toggle_skip_disliked, |s, u| {
        s.settings.skip_disliked = !s.settings.skip_disliked;
        u.set_skip_disliked(s.settings.skip_disliked);
        refresh(&u, &s);
        save(&s.settings);
    });
    bind!(on_toggle_autoplay, |s, u| {
        s.settings.autoplay = !s.settings.autoplay;
        u.set_autoplay_enabled(s.settings.autoplay);
        if s.settings.autoplay {
            s.radio_requests.reset();
        } else {
            s.radio_resume_when_ready = false;
            advance_playback_intent(&mut s, &u);
            s.settings.queue.remove_autoplay_upcoming();
            refresh(&u, &s);
        }
        save(&s.settings);
    });
    {
        let state = state.clone();
        let weak = ui.as_weak();
        ui.on_remove_queue_track(move |index| {
            if !local_controls_allowed(&state.borrow()) {
                return;
            }
            if let Some(u) = weak.upgrade() {
                let mut s = state.borrow_mut();
                let Ok(index) = usize::try_from(index) else {
                    return;
                };
                let was_current = s.settings.queue.current == Some(index);
                if s.settings.queue.remove(index).is_none() {
                    return;
                }
                advance_playback_intent(&mut s, &u);
                if s.settings.queue.current.is_some_and(|current| {
                    s.settings.queue.tracks.len().saturating_sub(current + 1) <= 2
                }) {
                    let generation = s.generation;
                    s.radio_requests.queue_depleted(generation);
                }
                if was_current {
                    s.settings.playback_bookmark = None;
                    s.radio_resume_when_ready = false;
                }
                if was_current && s.active_playback {
                    // A rejected successor (for example a moved local file)
                    // leaves the old generation running, so stop it rather
                    // than let the removed song play under the new title.
                    let started = s.settings.queue.tracks.get(index).is_some() && play(&mut s, &u);
                    if !started {
                        let error = s.command_error.clone();
                        crossfade::Crossfade::cancel(&mut s);
                        send(&mut s, &u, PlaybackCommand::Stop);
                        if let Some(error) = error {
                            // Keep the load failure visible after stopping.
                            s.command_error = Some(error.clone());
                            u.set_status_text(error.into());
                        }
                        s.active_playback = false;
                        u.set_paused(true);
                        u.set_position(0.0);
                        u.set_duration(0.0);
                    }
                } else if was_current {
                    // The bar still showed the removed song's saved time.
                    u.set_position(0.0);
                    u.set_duration(0.0);
                }
                refresh(&u, &s);
                save(&s.settings);
            }
        });
    }
    bind!(on_clear_queue, |s, u| {
        advance_playback_intent(&mut s, &u);
        if s.engine.is_some() && !send(&mut s, &u, PlaybackCommand::Stop) {
            return;
        }
        s.settings.queue = Queue::default();
        s.settings.playback_bookmark = None;
        s.connection_resume = None;
        s.queue_context = None;
        u.set_queue_source("".into());
        s.active_playback = false;
        s.radio_resume_when_ready = false;
        refresh(&u, &s);
        u.set_position(0.0);
        u.set_duration(0.0);
        u.set_paused(true);
        u.set_status_text("Queue cleared".into());
        save(&s.settings);
    });
    {
        let weak = ui.as_weak();
        let restored_size = Rc::new(RefCell::new(slint::LogicalSize::new(1140.0, 800.0)));
        let restored_maximized = Rc::new(Cell::new(false));
        ui.on_collapse_player(move || {
            if let Some(u) = weak.upgrade() {
                let c = !u.get_collapsed();
                if c {
                    *restored_size.borrow_mut() =
                        u.window().size().to_logical(u.window().scale_factor());
                    restored_maximized.set(u.window().is_maximized());
                }
                // Each trip to the mini player starts at its standard size.
                u.set_mini_small(false);
                u.set_collapsed(c);
                if c {
                    resize_after_unmaximize(&u, mini_size(&u));
                } else {
                    let size = *restored_size.borrow();
                    // Compact mode may have been chosen meanwhile; it never maximizes.
                    restore_window(
                        &u,
                        Some((
                            restored_maximized.get() && !u.get_compact_mode(),
                            slint::LogicalSize::new(size.width.max(650.0), size.height.max(420.0)),
                        )),
                    );
                }
                u.window().request_redraw();
            }
        });
    }
    {
        let state = state.clone();
        let weak = ui.as_weak();
        ui.on_select_track(move |i| {
            if !local_controls_allowed(&state.borrow()) {
                return;
            }
            if let Some(u) = weak.upgrade() {
                let mut s = state.borrow_mut();
                if i >= 0 {
                    select_and_play(&mut s, &u, i as usize);
                }
            }
        });
    }
    {
        let state = state.clone();
        let weak = ui.as_weak();
        ui.on_seek(move |p| {
            if !local_controls_allowed(&state.borrow()) {
                return;
            }
            if let Some(u) = weak.upgrade() {
                let mut s = state.borrow_mut();
                if s.active_playback || s.connection_resume.is_some() {
                    send(&mut s, &u, PlaybackCommand::Seek(p as f64));
                } else if u.get_duration() > 0.0 {
                    if let Some(position) = seek_before_playback(&mut s.settings, p as f64) {
                        u.set_position(position as f32);
                        save(&s.settings);
                    }
                }
            }
        });
    }
    {
        let state = state.clone();
        let weak = ui.as_weak();
        ui.on_media_command(move |action, value| {
            let Some(u) = weak.upgrade() else {
                return;
            };
            // The mini player is only a view, so a Jam guest may open it too.
            if action == 7 {
                if !u.get_collapsed() {
                    u.invoke_collapse_player();
                }
                return;
            }
            if !local_controls_allowed(&state.borrow()) && action != 3 {
                return;
            }
            if u.get_shortcut_recording_index() >= 0 {
                return;
            }
            // Hardware transport controls follow exactly the same path as the
            // player buttons, including autoplay when Next reaches queue end.
            match action {
                2 => {
                    u.invoke_toggle_pause();
                    return;
                }
                3 => {
                    u.invoke_next_track();
                    return;
                }
                4 => {
                    u.invoke_previous_track();
                    return;
                }
                // Also moves a restored song that has not started yet.
                6 => {
                    u.invoke_seek(value);
                    return;
                }
                _ => {}
            }
            let mut s = state.borrow_mut();
            match action {
                0 => {
                    if s.connection_resume.is_none()
                        && !s.active_playback
                        && s.settings.queue.current.is_some()
                    {
                        resume_or_play(&mut s, &u);
                    } else {
                        send(&mut s, &u, PlaybackCommand::SetPaused(false));
                    }
                }
                1 => {
                    send(&mut s, &u, PlaybackCommand::SetPaused(true));
                }
                5 if send(&mut s, &u, PlaybackCommand::Stop) => {
                    s.active_playback = false;
                    s.radio_resume_when_ready = false;
                    u.set_paused(true);
                    u.set_position(0.0);
                    u.set_duration(0.0);
                    u.set_status_text("Stopped".into());
                }
                _ => {}
            }
        });
    }
    {
        let state = state.clone();
        let weak = ui.as_weak();
        ui.on_change_volume(move |v| {
            if let Some(u) = weak.upgrade() {
                let mut s = state.borrow_mut();
                let v = if v.is_finite() {
                    v.clamp(0.0, 100.0)
                } else {
                    return;
                };
                u.set_volume(v);
                s.settings.volume = Some(v as f64);
                send(&mut s, &u, PlaybackCommand::SetVolume(v as f64));
                s.volume_save_pending = true;
            }
        });
    }
    if std::env::args().any(|argument| argument == "--connect-account") {
        ui.set_account_open(true);
    }
    #[cfg(feature = "experimental-jams")]
    if jam_ownership_smoke {
        jam::ownership_smoke(&state, &ui, &picker_busy);
        drop(state.borrow_mut().engine.take());
        return Ok(());
    }
    ui.show()?;
    {
        use slint::winit_030::{
            winit::event::{ElementState, MouseButton, WindowEvent},
            EventResult, WinitWindowAccessor,
        };
        let weak = ui.as_weak();
        // Opt-in window diagnostics (TIDE_WINDOW_TRACE=<file>): geometry,
        // focus and visibility events only, no content or input.
        let trace = std::env::var_os("TIDE_WINDOW_TRACE");
        let started = std::time::Instant::now();
        ui.window().on_winit_window_event(move |window, event| {
            if let Some(path) = &trace {
                let line = match event {
                    WindowEvent::Resized(size) => {
                        Some(format!("resized {}x{}", size.width, size.height))
                    }
                    WindowEvent::Moved(at) => Some(format!("moved {},{}", at.x, at.y)),
                    WindowEvent::ScaleFactorChanged { scale_factor, .. } => {
                        Some(format!("scale {scale_factor}"))
                    }
                    WindowEvent::Focused(focused) => Some(format!("focused {focused}")),
                    WindowEvent::Occluded(occluded) => Some(format!("occluded {occluded}")),
                    _ => None,
                };
                if let Some(line) = line {
                    let size = window.size();
                    if let Ok(mut file) = std::fs::OpenOptions::new()
                        .create(true)
                        .append(true)
                        .open(path)
                    {
                        use std::io::Write;
                        let _ = writeln!(
                            file,
                            "{:>8} {line} (logical {}x{}, compact {}, mini {})",
                            started.elapsed().as_millis(),
                            size.width as f32 / window.scale_factor(),
                            size.height as f32 / window.scale_factor(),
                            weak.upgrade().is_some_and(|u| u.get_compact_mode()),
                            weak.upgrade().is_some_and(|u| u.get_collapsed()),
                        );
                    }
                }
            }
            // Decorative motion stops while another app has focus or Tide is
            // minimized or in the tray; the software renderer would otherwise
            // keep drawing frames nobody is looking at.
            if let WindowEvent::Focused(focused) = event {
                if let Some(ui) = weak.upgrade() {
                    ui.global::<ControlMotion>().set_backgrounded(!*focused);
                }
                return EventResult::Propagate;
            }
            let WindowEvent::MouseInput {
                state: ElementState::Released,
                button,
                ..
            } = event
            else {
                return EventResult::Propagate;
            };
            let forward = match button {
                MouseButton::Back => false,
                MouseButton::Forward => true,
                _ => return EventResult::Propagate,
            };
            if weak
                .upgrade()
                .is_some_and(|ui| ui.invoke_navigate_browse(forward))
            {
                EventResult::PreventDefault
            } else {
                EventResult::Propagate
            }
        });
    }
    let media = Rc::new(RefCell::new(None::<platform::MediaSession>));
    let media_enabled =
        cfg!(native_shell) && !test_mode && listening_seconds.is_none() && !smoke_autoplay;
    #[cfg(native_shell)]
    let shortcuts = Rc::new(RefCell::new(None::<platform::shortcuts::GlobalShortcuts>));
    #[cfg(native_shell)]
    if media_enabled {
        let weak = ui.as_weak();
        match platform::shortcuts::GlobalShortcuts::new(move |action| {
            let code = match action {
                platform::MediaAction::Toggle => 2,
                platform::MediaAction::Next => 3,
                platform::MediaAction::Previous => 4,
                _ => return,
            };
            let _ = weak.upgrade_in_event_loop(move |u| u.invoke_media_command(code, 0.0));
        }) {
            Ok(mut manager) => {
                let result =
                    platform::shortcuts::parse_bindings(&state.borrow().settings.shortcuts)
                        .and_then(|bindings| manager.apply(bindings));
                if let Err(error) = result {
                    ui.set_shortcut_status(error.into());
                }
                *shortcuts.borrow_mut() = Some(manager);
            }
            Err(error) => ui.set_shortcut_status(error.into()),
        }
    }
    library_browse::wire(&ui, state.clone(), library_tx.clone());
    search_results::wire(&ui, state.clone(), tx.clone(), library_tx.clone());
    let _native_login = native_login::wire(&ui, state.clone());
    #[cfg(native_shell)]
    shortcut_capture::wire(&ui, state.clone(), shortcuts.clone());
    let output_timer = slint::Timer::default();
    #[cfg(native_shell)]
    if media_enabled && state.borrow().engine.is_some() {
        match platform::OutputWatcher::new() {
            Ok(watcher) => {
                let state = state.clone();
                let weak = ui.as_weak();
                let mut recovery = output_recovery::OutputRecovery::default();
                output_timer.start(
                    slint::TimerMode::Repeated,
                    Duration::from_millis(250),
                    move || {
                        let Some(u) = weak.upgrade() else {
                            return;
                        };
                        let mut s = state.borrow_mut();
                        let now = Instant::now();
                        if let Some(available) = watcher.take_available() {
                            recovery.changed(
                                available && s.settings.audio_device == "auto",
                                s.generation,
                                now,
                            );
                        }
                        if !recovery.is_pending() {
                            return;
                        }
                        let Some(engine) = &s.engine else {
                            return;
                        };
                        if let Some((position, paused)) =
                            recovery.resume(s.generation, &engine.snapshot(), now)
                        {
                            if play_at(&mut s, &u, position) {
                                send(&mut s, &u, PlaybackCommand::SetPaused(paused));
                                if u.get_paused() != paused {
                                    u.set_paused(paused);
                                }
                            }
                        }
                    },
                );
            }
            Err(error) => ui.set_status_text(error.into()),
        }
    }
    // Prepare as soon as current playback is loaded, rather than waiting until
    // EOF approaches. Keep the candidate through Pause so an early skip can
    // use it. The resolver deduplicates requests and retains only one stream.
    let preparation_timer = slint::Timer::default();
    if state.borrow().engine.is_some() {
        let state = state.clone();
        let weak = ui.as_weak();
        let mut likely: Option<(String, Instant)> = None;
        let automated = test_mode
            || state.borrow().settings.transient
            || connection_smoke.is_some()
            || smoke_autoplay
            || smoke_early_skip
            || listening_seconds.is_some();
        let mut restored = if automated {
            RestoredPreparation::Done
        } else {
            RestoredPreparation::Waiting(None)
        };
        preparation_timer.start(
            slint::TimerMode::Repeated,
            Duration::from_millis(250),
            move || {
                let mut s = state.borrow_mut();
                sync_playback_cookies(&mut s);
                let Some(engine) = &s.engine else {
                    return;
                };
                let p = engine.snapshot();
                let eligible = preparation_eligible(s.active_playback, s.generation, &p);
                let allowed = local_controls_allowed(&s);
                let next_index = if eligible && allowed {
                    next_queue_index(&s)
                } else {
                    None
                };
                let source = |index: usize| s.settings.queue.tracks[index].source.as_str();
                let next = next_index.map(source);
                // Not while paused: nobody is about to skip twice.
                let second = next_index
                    .filter(|_| !p.paused)
                    .and_then(|index| second_queue_index(&s, index))
                    .map(source);
                // Extraction takes seconds, so start it for the song most
                // likely to be clicked while the listener is still choosing.
                let candidate = weak
                    .upgrade()
                    .filter(|_| allowed && !test_mode)
                    .and_then(|u| likely_choice(&s, &u));
                if likely.as_ref().map(|(source, _)| source) != candidate.as_ref() {
                    likely = candidate.map(|source| (source, Instant::now()));
                }
                let guess = likely
                    .as_ref()
                    .filter(|(_, since)| LIKELY_WINDOW.contains(&since.elapsed()))
                    .map(|(source, _)| source.as_str());
                let resume = if restored == RestoredPreparation::Done {
                    None
                } else {
                    let in_sight = weak.upgrade().is_some_and(|u| {
                        let window = u.window();
                        window.is_visible() && !window.is_minimized()
                    });
                    restored.poll(
                        restored_song(&s),
                        guess,
                        in_sight && s.library_worker.is_none(),
                        platform::suits_optional_work,
                        |source| engine.next_is_preparing(source),
                        Instant::now(),
                    )
                };
                // While a skipped-to song loads, leave the preparation of the
                // one after it running: the next press may want it.
                if s.active_playback
                    && allowed
                    && p.loading
                    && guess.is_none_or(|guess| engine.next_is_prepared(guess))
                {
                    return;
                }
                // The queue comes first, then the likely click, then the song
                // after next. Finished streams stay available meanwhile.
                let wanted = [next, guess, second]
                    .into_iter()
                    .flatten()
                    .find(|source| !engine.next_is_prepared(source))
                    .or(next)
                    .or(guess)
                    .or(resume.as_deref());
                let _ = engine.prepare_next(wanted);
            },
        );
    }
    // Publish confirmed playback state promptly so Windows chooses the correct
    // Play/Pause action even when the user presses a media key twice quickly.
    // Metadata and timeline writes are cached inside MediaSession.
    let window_fit_timer = slint::Timer::default();
    // macOS keeps windows on screen across display changes itself; polling
    // the usable area would also react to the temporary areas a Space swipe
    // reports.
    #[cfg(all(native_shell, not(target_os = "macos")))]
    if !test_mode && listening_seconds.is_none() && !smoke_autoplay_depletion {
        let weak = ui.as_weak();
        let mut fitted = None;
        window_fit_timer.start(
            slint::TimerMode::Repeated,
            Duration::from_millis(100),
            move || {
                let Some(u) = weak.upgrade() else {
                    return;
                };
                let Some(hwnd) = platform::native_view(u.window()) else {
                    return;
                };
                let Ok(work) = platform::window_work_area(hwnd) else {
                    fitted = None;
                    return;
                };
                let mode = (
                    u.window().scale_factor(),
                    u.get_compact_mode(),
                    u.get_collapsed(),
                    work,
                );
                if fitted == Some(mode) {
                    return;
                }
                if platform::fit_window_to_work_area(hwnd, work).is_ok() {
                    fitted = Some(mode);
                }
            },
        );
    }
    let discord_timer = slint::Timer::default();
    if media_enabled {
        let weak = ui.as_weak();
        let state = state.clone();
        let mut presence = discord::Presence::default();
        discord_timer.start(
            slint::TimerMode::Repeated,
            Duration::from_secs(1),
            move || {
                let Some(u) = weak.upgrade() else {
                    return;
                };
                let s = state.borrow();
                let active = s.engine.as_ref().map(|e| e.snapshot()).is_some_and(|p| {
                    s.active_playback
                        && p.generation == s.generation
                        && !p.paused
                        && !p.loading
                        && !p.ended
                        && p.error.is_none()
                });
                let activity = active
                    .then(|| discord::Activity::new(&u.get_track_title(), &u.get_track_artist()))
                    .flatten();
                let status = presence.update(
                    s.settings.discord_presence && !s.settings.transient,
                    &s.settings.discord_application_id,
                    activity,
                );
                if u.get_discord_status() != status {
                    u.set_discord_status(status.into());
                }
            },
        );
    }
    let mini_timer = slint::Timer::default();
    #[cfg(native_shell)]
    if !test_mode && listening_seconds.is_none() && !smoke_autoplay {
        let weak = ui.as_weak();
        let mut applied = None;
        let mut native_mini = platform::mini::MiniWindow::default();
        mini_timer.start(
            slint::TimerMode::Repeated,
            Duration::from_millis(100),
            move || {
                let Some(u) = weak.upgrade() else {
                    return;
                };
                let mini = u.get_collapsed();
                let pinned = mini && u.get_mini_pinned();
                let opacity = if mini {
                    (u.get_mini_opacity().clamp(60.0, 100.0) * 2.55).round() as u8
                } else {
                    255
                };
                let desired = (pinned, opacity);
                if applied == Some(desired) {
                    return;
                }
                let Some(view) = platform::native_view(u.window()) else {
                    return;
                };
                if native_mini.apply(view, pinned, opacity).is_ok() {
                    applied = Some(desired);
                }
            },
        );
    }
    let media_timer = slint::Timer::default();
    if media_enabled {
        let state = state.clone();
        let weak = ui.as_weak();
        let media = media.clone();
        let mut registration_attempts = 0;
        let mut system_artwork = system_artwork::Publisher::default();
        media_timer.start(
            slint::TimerMode::Repeated,
            Duration::from_millis(100),
            move || {
                let Some(u) = weak.upgrade() else {
                    return;
                };
                if !u.get_media_controls_enabled() {
                    media.borrow_mut().take();
                    system_artwork.reset();
                    registration_attempts = 0;
                    return;
                }
                // Winit creates the native window after the event loop starts.
                // ui.show() alone does not make its handle available at startup.
                if media.borrow().is_none() && registration_attempts < 20 {
                    registration_attempts += 1;
                    match start_window_media(&u) {
                        Ok(session) => *media.borrow_mut() = Some(session),
                        Err(error) if registration_attempts == 20 => {
                            u.set_status_text(format!("Media controls unavailable: {error}").into())
                        }
                        Err(_) => {}
                    }
                }
                let s = state.borrow();
                let snapshot = s
                    .engine
                    .as_ref()
                    .map(|engine| engine.snapshot())
                    .filter(|p| s.active_playback && p.generation == s.generation);
                let (playing, position, duration) = if let Some(p) = snapshot {
                    if u.get_paused() != p.paused {
                        u.set_paused(p.paused);
                    }
                    (!p.paused && !p.ended, p.position, p.duration)
                } else {
                    // Pressing Pause on a media key can take back a held Play.
                    let waiting = s.waiting_play.is_some();
                    (waiting, u.get_position() as f64, u.get_duration() as f64)
                };
                if let Some(session) = media.borrow_mut().as_mut() {
                    #[cfg(native_shell)]
                    session.set_close_to_tray(s.settings.close_to_tray);
                    let _ = session.update(
                        &u.get_track_title(),
                        &u.get_track_artist(),
                        &u.get_track_album(),
                        playing,
                        position,
                        duration,
                    );
                    let track = s
                        .settings
                        .queue
                        .current
                        .and_then(|i| s.settings.queue.tracks.get(i));
                    system_artwork.update(
                        session,
                        track.map(|track| track.source.as_str()).unwrap_or(""),
                        track
                            .and_then(|track| track.artwork_url.as_deref())
                            .unwrap_or(""),
                        &u.get_track_artwork(),
                    );
                }
            },
        );
    }
    let timer = slint::Timer::default();
    {
        let state = state.clone();
        let weak = ui.as_weak();
        let library_tx = library_tx.clone();
        let mut last_queue_view = None;
        let mut last_library_view = None;
        let mut last_detail_view = None;
        let mut last_search_view = None;
        let mut last_picker_view = None;
        let mut last_volume_save = Instant::now();
        let mut last_bookmark_check = Instant::now();
        let mut last_greeting_check = Instant::now();
        let mut connection_monitor = connection::Monitor::new();
        let picker_busy = picker_busy.clone();
        timer.start(
            slint::TimerMode::Repeated,
            Duration::from_millis(250),
            move || {
                let Some(u) = weak.upgrade() else {
                    return;
                };
                if last_greeting_check.elapsed() >= Duration::from_secs(60) {
                    last_greeting_check = Instant::now();
                    let text = greeting(platform::local_hour());
                    if u.get_greeting() != text {
                        u.set_greeting(text.into());
                    }
                }
                let mut s = state.borrow_mut();
                if s.pending_saved_connection.is_none() {
                    if let Some(saved) = connection_monitor.poll(s.provider.as_ref(), &s.saved_connection) {
                        if s.rejected_saved_connection.as_ref() != Some(&saved) {
                            picker_busy.cancel_account();
                            stage_saved_connection(&mut s, &u, saved);
                        }
                    }
                }
                if s.volume_save_pending && last_volume_save.elapsed() >= Duration::from_secs(1) {
                    s.volume_save_pending = false;
                    save(&s.settings);
                    last_volume_save = Instant::now();
                }
                if loading_rest(&s) && !u.get_detail_open() {
                    // The listener left: the rest of that playlist is not needed.
                    s.library_cancel.store(true, Ordering::Release);
                }
                while let Ok(result) = library_rx.try_recv() {
                    if let Ok(tide_provider::Response::Partial { tracks, total, .. }) = result {
                        show_partial_playlist(&mut s, &u, playable_tracks(tracks), total);
                        continue;
                    }
                    u.set_home_refreshing(false);
                    if let Some(worker) = s.library_worker.take() {
                        let _ = worker.join();
                    }
                    if !local_controls_allowed(&s) && !matches!(s.library_action, LibraryAction::Replace | LibraryAction::Preview { .. } | LibraryAction::Artist) { continue; }
                    if s.pending_saved_connection.is_some() { continue; }
                    if !matches!(&result, Ok(tide_provider::Response::Connected)) {
                        match s.provider.as_ref().map(|p| p.saved_connection()).transpose() {
                            Ok(current) => {
                                let current = current.flatten();
                                if current != s.saved_connection {
                                    stage_saved_connection(&mut s, &u, current);
                                    continue;
                                }
                            }
                            Err(_) => {
                                let saved = s.saved_connection.clone();
                                stage_saved_connection(&mut s, &u, saved);
                                continue;
                            }
                        }
                    }
                    u.set_account_busy(false);
                    u.set_detail_busy(false);
                    let chosen = s.detail_play_when_complete.take();
                    if s.detail_partial
                        && result.is_err()
                        && s.library_cancel.load(Ordering::Acquire)
                        && s.queued_library_request.is_none()
                    {
                        // Cancelled because its page was left; not a failure.
                        if u.get_account_status() == FETCHING_MUSIC {
                            u.set_account_status("".into());
                        }
                        continue;
                    }
                    let playback_session_updated = sync_playback_cookies(&mut s);
                    if u.get_account_status() == FETCHING_MUSIC {
                        u.set_account_status("".into());
                    }
                    if !s.library_action.shuffle_is_current(s.playback_intent) {
                        continue;
                    }
                    if matches!(
                        &result,
                        Ok(tide_provider::Response::Library { .. }
                            | tide_provider::Response::Tracks { .. }
                            | tide_provider::Response::Home { .. }
                            | tide_provider::Response::Explore { .. }
                            | tide_provider::Response::Mood { .. }
                            | tide_provider::Response::Browse { .. }
                            | tide_provider::Response::Artist { .. }
                            | tide_provider::Response::Artists { .. })
                    ) {
                        if !matches!(s.library_action, LibraryAction::Radio { .. })
                            && s.library_retry.take().is_some()
                            && !s.engine.as_ref().is_some_and(|engine| engine.snapshot().error.is_some())
                        {
                            u.set_error_message("".into());
                            u.set_error_retryable(false);
                        }
                        if let (Some(provider), Some(lease), Some(connection)) = (&s.provider, &s.cookie_lease, &s.saved_connection) {
                            if provider.refresh_cookie_lease_for_connection(lease, connection).is_err() {
                                u.set_account_status("Account data loaded; playback session update will be retried on the next refresh.".into());
                            }
                        }
                    }
                    // A detail page the listener already left: skip it, even
                    // when it was cancelled or failed, and open the newer page
                    // now. The playback session refresh above still applies.
                    if s.queued_library_request.is_some()
                        && matches!(s.library_action, LibraryAction::Preview { radio_seed: None, .. } | LibraryAction::Artist)
                        && s.library_request.as_ref().is_some_and(is_navigation)
                    {
                        if let Some(next) = s.queued_library_request.take() {
                            request_library_view(&mut s, &u, &library_tx, next, None);
                        }
                        continue;
                    }
                    if let LibraryAction::Related { generation } = s.library_action {
                        if generation == s.generation && u.get_related_open() && s.account_verified {
                            if let Ok(tide_provider::Response::Tracks { tracks, .. }) = result {
                                s.related_tracks = tracks.into_iter().take(25)
                                    .filter(|track| source_video_id(&track.source).is_some() && !skip_disliked(&s, track))
                                    .collect();
                                u.set_related_rows(ModelRc::new(VecModel::from(s.related_tracks.iter()
                                    .map(|track| TrackRow { key: song_row_key(&track.source), title: track.title.clone().into(), artist: track.artist.clone().into(), ..Default::default() })
                                    .collect::<Vec<_>>())));
                                u.set_related_note(if s.related_tracks.is_empty() { "No related songs were returned." } else { "Add songs without changing what’s playing." }.into());
                            } else {
                                u.set_related_note("Related songs couldn’t load. Close and reopen Related to retry.".into());
                            }
                        }
                        continue;
                    }
                    match result {
                        Ok(tide_provider::Response::Connected) => {
                            stage_current_saved_connection(&mut s, &u);
                        }
                        Ok(tide_provider::Response::Library {
                            account,
                            playlists,
                            truncated,
                            more,
                        }) => {
                            s.account_verified = true;
                            u.set_account_verified(true);
                            s.account_error = false;
                            u.set_error_is_account(false);
                            u.set_error_message("".into());
                            s.library_playlists = order_library(playlists.into_iter().take(tide_core::MAX_LIBRARY_ITEMS).collect());
                            // Another section may have been chosen meanwhile;
                            // its own reply is still to come.
                            if s.library_browse.section.is_none() {
                                u.set_library_loaded(true);
                                u.set_library_artwork_y(0.0);
                            }
                            u.set_account_name(account.into());
                            refresh_library_models(&s, &u);
                            u.set_account_status(library_start::library_status(truncated, more.is_some()).into());
                            s.library_rest.continue_from(more);
                            library_start::show_note(&s, &u);
                            s.command_error = None;
                            if let Some((generation, source, position, paused)) = s.connection_resume.take() {
                                let unchanged = generation == s.generation && s.settings.queue.current
                                    .and_then(|index| s.settings.queue.tracks.get(index))
                                    .is_some_and(|track| track.source == source);
                                if unchanged && play(&mut s, &u) {
                                    send(&mut s, &u, PlaybackCommand::Seek(position));
                                    send(&mut s, &u, PlaybackCommand::SetPaused(paused));
                                }
                            }
                            library_start::play_held(&mut s, &u);
                            // Starting Home clears the queue, so keep a page the
                            // listener chose while the Library was loading.
                            let chosen = s.queued_library_request.take();
                            request_library(&mut s, &u, &library_tx, tide_provider::Request::Home);
                            s.queued_library_request = chosen;
                        }
                        Ok(tide_provider::Response::Explore { cards, categories, categories_available, truncated }) => {
                            library_browse::receive_explore(&mut s, &u, &library_tx, cards, categories, categories_available, truncated);
                        }
                        Ok(tide_provider::Response::Mood { cards, truncated }) => {
                            // A newer category may have been chosen meanwhile.
                            if matches!(&s.library_request, Some(tide_provider::Request::Mood { params })
                                if library_browse::shows_category(&s, params))
                            {
                                library_browse::receive(&mut s, &u, tide_provider::BrowseSection::Explore, cards, truncated);
                            }
                        }
                        Ok(tide_provider::Response::Browse { section, cards, truncated }) => {
                            library_browse::receive(&mut s, &u, section, cards, truncated);
                        }
                        Ok(tide_provider::Response::Home { cards }) => {
                            let selected = s.discovery.select(cards);
                            if selected.is_empty() {
                                u.set_account_status("No playable recommendations returned. Your current selection is kept; try Refresh again later.".into());
                                continue;
                            }
                            s.recommendations = selected;
                            s.home_shelf_first.clear();
                            u.set_home_artwork_y(0.0);
                            refresh_library_models(&s, &u);
                            u.set_account_status(
                                "Your YouTube Music recommendations are refreshed".into(),
                            );
                        }
                        Ok(tide_provider::Response::Artists { artists }) => {
                            artists::resolved(&mut s, &u, &library_tx, artists);
                        }
                        Ok(tide_provider::Response::Artist { name, tracks, truncated, artwork_url, releases }) => {
                            if matches!(s.library_action, LibraryAction::Artist) && u.get_detail_open() && u.get_detail_is_artist() {
                                s.artist_page = artists::Page { artwork_url, releases };
                                s.detail_tracks = tracks.into_iter().take(50).collect();
                                u.set_detail_title(name.chars().filter(|c| !c.is_control()).take(300).collect::<String>().into());
                                u.set_detail_busy(false);
                                u.set_detail_note(if truncated { "Showing the first 50 top songs from YouTube Music" } else { "Top songs from YouTube Music" }.into());
                                refresh_content_models(&s, &u);
                            }
                        }
                        Ok(tide_provider::Response::Tracks { tracks, truncated, playlist, total }) => {
                            let tracks = playable_tracks(tracks);
                            if let LibraryAction::Radio {
                                seed,
                                generation,
                                replace_upcoming,
                            } = s.library_action.clone()
                            {
                                if generation != s.generation
                                    || current_video_id(&s).as_deref() != Some(seed.as_str())
                                    || (!s.settings.autoplay && !replace_upcoming)
                                {
                                    continue;
                                }
                                let mut tracks = tracks;
                                tracks.retain(|track| !skip_disliked(&s, track));
                                if tracks.is_empty() {
                                    library_failure(&mut s, &u, false);
                                    continue;
                                }
                                for track in &mut tracks {
                                    track.recommended = true;
                                }
                                let added = s.settings.queue.apply_radio(tracks, replace_upcoming);
                                if added == 0 {
                                    library_failure(&mut s, &u, false);
                                    continue;
                                }
                                s.radio_requests.succeeded();
                                let old_len = s.settings.queue.tracks.len() - added;
                                let added_ids: Vec<String> = s.settings.queue.tracks[old_len..]
                                    .iter()
                                    .filter_map(|track| source_video_id(&track.source))
                                    .collect();
                                s.autoplay_recent.extend(added_ids);
                                while s.autoplay_recent.len() > 300 {
                                    s.autoplay_recent.pop_front();
                                }
                                if !s.active_playback && s.radio_resume_when_ready {
                                    s.settings.queue.select(old_len);
                                    play(&mut s, &u);
                                }
                                s.radio_resume_when_ready = false;
                                refresh(&u, &s);
                                save(&s.settings);
                                u.set_account_status(
                                    format!("Added {added} recommended songs to the queue").into(),
                                );
                                continue;
                            }
                            if let LibraryAction::Preview { radio_seed: Some(seed), .. } = &s.library_action {
                                if u.get_detail_open() && u.get_detail_navigation() == "radio" {
                                    let seed = seed.clone();
                                    let mut seen = std::collections::HashSet::from([seed.source.clone()]);
                                    let mix: Vec<_> = tracks.into_iter()
                                        .filter(|track| !skip_disliked(&s, track) && seen.insert(track.source.clone()))
                                        .collect();
                                    if mix.is_empty() {
                                        u.set_detail_note("YouTube Music did not return more songs for this radio.".into());
                                    } else {
                                        s.detail_tracks = std::iter::once(seed).chain(mix).collect();
                                    }
                                    refresh_content_models(&s, &u);
                                }
                                continue;
                            }
                            if matches!(s.library_action, LibraryAction::Preview { .. }) {
                                let playlist_id = match s.library_request.as_ref() {
                                    Some(tide_provider::Request::Playlist { id, .. }) => Some(id.clone()),
                                    _ => None,
                                };
                                let page = match &s.library_request {
                                    Some(tide_provider::Request::Playlist { page, .. } | tide_provider::Request::Liked { page }) => Some(*page),
                                    _ => None,
                                };
                                if let Some(page) = page {
                                    // Pending means another write finished after this fetch began.
                                    if s.detail_playlist_refresh == PlaylistPageRefresh::RefreshRequested {
                                        set_playlist_page_refresh(&mut s, &u, PlaylistPageRefresh::Current);
                                    } else if !s.detail_partial {
                                        // The rest of a list joins the rows in place.
                                        u.set_detail_artwork_y(0.0);
                                    }
                                    u.set_previous_page(page > 0);
                                    u.set_next_page(truncated);
                                    s.detail_playlist_page = s.library_request.clone();
                                    if page > 0 || truncated {
                                        u.set_detail_note(page_note(page, total).into());
                                    } else {
                                        u.set_detail_note("".into());
                                    }
                                }
                                s.detail_tracks = tracks;
                                set_detail_partial(&mut s, &u, false);
                                music_feedback::set_playlist(&mut s, &u, playlist, playlist_id.as_deref());
                                u.set_detail_busy(false);
                                refresh_content_models(&s, &u);
                                u.set_account_status(
                                    if truncated {
                                        "More tracks are available on the next page"
                                    } else {
                                        "Playlist ready"
                                    }
                                    .into(),
                                );
                                if let Some(chosen) = chosen {
                                    play_chosen(&mut s, &u, chosen);
                                }
                                continue;
                            }
                            if tracks.is_empty() {
                                u.set_account_status(
                                    "No playable tracks were returned for this playlist".into(),
                                );
                            } else {
                                let previous = std::mem::replace(
                                    &mut s.settings.queue,
                                    Queue {
                                        tracks,
                                        current: Some(0),
                                    },
                                );
                                let shuffled = s.library_action.shuffle_intent().is_some();
                                if shuffled {
                                    let seed = std::time::SystemTime::now()
                                        .duration_since(std::time::UNIX_EPOCH)
                                        .unwrap_or_default()
                                        .as_nanos()
                                        as u64;
                                    s.settings.queue.shuffle_all(seed);
                                }
                                if play_at(&mut s, &u, 0.0) {
                                    if shuffled {
                                        let (id, title) = match &s.library_request {
                                            Some(tide_provider::Request::PlaylistShuffle { id: None }) => (Some("LM".into()), "Liked Songs".to_owned()),
                                            Some(tide_provider::Request::PlaylistShuffle { id: Some(id) }) => {
                                                let title = s.library_playlists.iter().find(|p| &p.id == id)
                                                    .map(|p| p.title.clone()).unwrap_or_else(|| "Playlist".into());
                                                (Some(id.clone()), title)
                                            }
                                            _ => (None, String::new()),
                                        };
                                        s.queue_context = id;
                                        u.set_queue_source(title.into());
                                    }
                                    u.set_account_status(
                                        if truncated && shuffled {
                                            "Playing a shuffle from across the playlist"
                                        } else if truncated {
                                            "Playing the first 2,000 playlist tracks"
                                        } else {
                                            "Playlist loaded into the player"
                                        }
                                        .into(),
                                    );
                                } else {
                                    s.settings.queue = previous;
                                    refresh(&u, &s);
                                    u.set_account_status(
                                        "Playlist loaded, but playback could not start".into(),
                                    );
                                }
                            }
                        }
                        Ok(tide_provider::Response::Error { code }) if code == "artist_unavailable" => {
                            if u.get_detail_is_artist() {
                                u.set_detail_busy(false);
                                u.set_detail_note("YouTube Music did not return this artist page. Try another artist.".into());
                            }
                        }
                        Ok(tide_provider::Response::Error { code }) if code == "supermix_unavailable" => {
                            library_failure(&mut s, &u, false);
                            u.set_error_message("YouTube Music did not return My Supermix. Try again later.".into());
                            u.set_account_status("My Supermix is unavailable right now. Your account is still connected.".into());
                        }
                        Ok(tide_provider::Response::Error { code }) => {
                            library_failure(&mut s, &u, code == "session" && !playback_session_updated);
                        }
                        Err(error) if matches!(s.library_action, LibraryAction::Connect) => {
                            if s.account_verified {
                                u.set_account_status(format!("Account connection failed: {error}. Your connected account is unchanged.").into());
                                continue;
                            }
                            s.account_error = true;
                            u.set_error_is_account(true);
                            u.set_error_message(
                                "Account connection failed. Open Account for details.".into(),
                            );
                            u.set_account_status(error.into());
                        }
                        Ok(tide_provider::Response::Session { .. } | tide_provider::Response::Playlists { .. } | tide_provider::Response::Partial { .. } | tide_provider::Response::Feedback { .. } | tide_provider::Response::Lyrics { .. } | tide_provider::Response::Search { .. } | tide_provider::Response::Suggestions { .. }) | Err(_) => {
                            library_failure(&mut s, &u, false);
                        }
                    }
                }
                if s.library_worker.is_none() && s.pending_saved_connection.is_some() {
                    adopt_saved_connection(&mut s, &u, &library_tx);
                }
                if s.library_worker.is_none() && s.pending_saved_connection.is_none() {
                    if let Some(next) = s.queued_library_request.take() {
                        request_library_view(&mut s, &u, &library_tx, next, None);
                    }
                }
                #[cfg(feature = "experimental-jams")]
                jam::tick(&mut s, &u, &library_tx);
                library_start::tick(&mut s, &u);
                music_feedback::tick(&mut s, &u);
                if s.detail_playlist_refresh == PlaylistPageRefresh::Pending
                    && s.library_worker.is_none()
                    && s.pending_saved_connection.is_none()
                    && u.get_detail_open()
                    && !u.get_detail_is_artist()
                {
                    if let Some(request) = s.detail_playlist_page.clone() {
                        request_library(&mut s, &u, &library_tx, request);
                    }
                }
                let window_shown = u.window().is_visible() && !u.window().is_minimized();
                s.artwork.borrow_mut().set_window_shown(window_shown);
                let artwork_changed = s.artwork.borrow_mut().poll();
                // Every view that draws full covers follows their size.
                let cover_size = (
                    u.global::<LayoutMetrics>().get_cover_side(),
                    u.window().scale_factor(),
                );
                s.artwork.borrow_mut().set_sizes(cover_size.0, cover_size.1);
                let queue_view = (
                    cover_size,
                    u.get_queue_open(),
                    u.get_jam_queue_visible(),
                    u.get_jam_open() || u.get_settings_open(),
                    u.get_now_playing_open(),
                    u.get_now_playing_art(),
                    u.get_queue_artwork_y(),
                    u.get_queue_artwork_height(),
                    u.get_jam_queue_y(),
                    u.get_jam_queue_height(),
                );
                let library_view = (
                    (
                        (cover_size, u.get_library_columns()),
                        u.get_sidebar_artwork_visible(),
                        u.get_sidebar_artwork_y(),
                        u.get_sidebar_artwork_height(),
                    ),
                    u.get_home_columns(),
                    u.get_library_grid(),
                    u.get_library_open(),
                    u.get_library_section(),
                    u.get_detail_open(),
                    u.get_search_open(),
                    u.get_home_artwork_visible(),
                    u.get_library_artwork_y(),
                    u.get_library_artwork_height(),
                    u.get_home_artwork_y(),
                    u.get_home_artwork_height(),
                );
                let detail_view = (
                    cover_size,
                    u.get_detail_open(),
                    u.get_detail_is_artist(),
                    u.get_detail_artwork_y(),
                    u.get_detail_artwork_height(),
                );
                let search_view = (
                    u.get_search_open(),
                    u.get_detail_open(),
                    u.get_search_kind(),
                    u.get_search_artwork_y(),
                    u.get_search_artwork_height(),
                );
                let picker_view = (
                    u.get_playlist_picker_open(),
                    u.get_playlist_picker_artwork_y(),
                    u.get_playlist_picker_artwork_height(),
                );
                let queue_changed = last_queue_view != Some(queue_view);
                let library_changed = last_library_view != Some(library_view);
                let detail_changed = last_detail_view != Some(detail_view);
                let search_changed = last_search_view != Some(search_view);
                let picker_changed = last_picker_view != Some(picker_view);
                if queue_changed {
                    last_queue_view = Some(queue_view);
                }
                if library_changed {
                    last_library_view = Some(library_view);
                }
                if detail_changed {
                    last_detail_view = Some(detail_view);
                }
                if search_changed {
                    last_search_view = Some(search_view);
                }
                if picker_changed {
                    last_picker_view = Some(picker_view);
                }
                if queue_changed || (artwork_changed && !s.settings.queue.tracks.is_empty()) {
                    patch_queue_artwork(&u, &s);
                }
                if detail_changed || (artwork_changed && u.get_detail_open()) {
                    patch_detail_artwork(&s, &u);
                }
                if search_changed || (artwork_changed && u.get_search_open() && !u.get_detail_open()) {
                    refresh_search_models(&s, &u);
                }
                let library_needs_artwork = artwork_changed
                    && ((!s.recommendations.is_empty() && u.get_home_artwork_visible())
                        || (!s.library_playlists.is_empty()
                            && (u.get_sidebar_artwork_visible()
                                || u.get_home_artwork_visible()
                                || (u.get_library_open()
                                    && !u.get_detail_open()
                                    && !u.get_search_open())))
                        || (!s.library_browse.cards.is_empty()
                            && u.get_library_open()
                            && !u.get_detail_open()
                            && !u.get_search_open()));
                if library_changed || library_needs_artwork {
                    refresh_library_models(&s, &u);
                }
                if (picker_changed || artwork_changed) && u.get_playlist_picker_open() {
                    music_feedback::update_choices(&s, &u);
                }
                if s.active_playback || s.radio_resume_when_ready {
                    request_radio(&mut s, &u, &library_tx, false);
                }
                while let Ok((g, result)) = rx.try_recv() {
                    // A cancelled search's late reply must not wait here for the
                    // newer search, whose worker is the one now stored.
                    if g != s.search_generation {
                        continue;
                    }
                    if let Some(worker) = s.search_worker.take() {
                        let _ = worker.join();
                    }
                    match result {
                        Ok(page) => search_results::finish(&mut s, &u, page),
                        Err(search_results::Failure::Session) => {
                            u.set_search_busy(false);
                            if u.get_search_more() == search_results::more::LOADING {
                                u.set_search_more(search_results::more::FAILED);
                            }
                            let same_connection = s.pending_saved_connection.is_none()
                                && s.saved_connection.is_some()
                                && s.provider.as_ref().and_then(|p| p.saved_connection().ok()).flatten()
                                    == s.saved_connection;
                            if same_connection {
                                require_reconnect(&mut s, &u);
                                u.set_search_note("Reconnect in Account to continue searching YouTube Music.".into());
                            }
                        }
                        // The results on screen stay; their last row offers a retry.
                        Err(search_results::Failure::Message(_))
                            if u.get_search_more() == search_results::more::LOADING =>
                        {
                            u.set_search_more(search_results::more::FAILED);
                        }
                        Err(search_results::Failure::Message(message)) => {
                            u.set_search_busy(false);
                            u.set_search_note(message.into());
                            u.set_search_retryable(true);
                        }
                    }
                }
                let active = s.active_playback;
                if expire_idle_sleep_timer(&mut s.sleep_timer, active, Instant::now()) {
                    u.set_sleep_label("".into());
                }
                if let Some(engine) = &s.engine {
                    let p = engine.snapshot();
                    audio_settings::refresh(&s, &u, &p);
                    if !s.active_playback {
                        crossfade::Crossfade::cancel(&mut s);
                    }
                    if p.generation != s.generation || !s.active_playback {
                        return;
                    }
                    let generation = s.generation;
                    let active = s.active_playback;
                    let duration_changed = metadata::remember_duration(&mut s.settings.queue, generation, active, &p);
                    let checkpoint_due = p.ended || last_bookmark_check.elapsed() >= Duration::from_secs(30);
                    let bookmark_changed = if checkpoint_due {
                        last_bookmark_check = Instant::now();
                        bookmark_playback(&mut s, &p)
                    } else {
                        false
                    };
                    if duration_changed || bookmark_changed {
                        save(&s.settings);
                    }
                    if duration_changed {
                        refresh(&u, &s);
                    }
                    // Each change repaints the player bar. Nobody sees it while
                    // Tide is minimized or in the tray; the next tick after the
                    // window returns brings it up to date.
                    // While another app has focus, move the timeline once a second
                    // (when its label changes) instead of four times.
                    let window = u.window();
                    if window.is_visible() && !window.is_minimized() {
                        u.set_audio_quality(playback_feedback::quality(&p).into());
                        u.set_playback_hint(playback_feedback::hint(&p).into());
                        let position = p.position as f32;
                        if !u.global::<ControlMotion>().get_backgrounded()
                            || position.floor() != u.get_position().floor()
                        {
                            u.set_position(position);
                        }
                        u.set_duration(p.duration as f32);
                    }
                    u.set_paused(p.paused);
                    let failed = p.error.is_some();
                    if !failed && !p.loading && p.position > 0.0 {
                        s.unavailable_skipped = 0;
                    }
                    let status: &str = if let Some(e) = &p.error {
                        e.as_str()
                    } else if let Some(error) = &s.command_error {
                        error.as_str()
                    } else if p.loading {
                        "Loading…"
                    } else if s.active_playback {
                        if p.paused { "Paused" } else { "Playing" }
                    } else {
                        ""
                    };
                    if !status.is_empty() && u.get_status_text().as_str() != status {
                        u.set_status_text(status.into());
                    }
                    if let Some(title) = p.title.as_ref().filter(|t| !t.is_empty()) {
                        if let Some(i) = s.settings.queue.current {
                            if s.settings.queue.tracks[i].title == "Linked track" {
                                s.settings.queue.tracks[i].title = title.clone();
                                refresh(&u, &s);
                            }
                        }
                    }
                    if crossfade::tick(&mut s, &u, &p) {
                        // The standby engine took over; `p` is the old one's.
                        return;
                    }
                    if !local_controls_allowed(&s) { return; }
                    if let Some(SleepTimer::At(deadline)) = s.sleep_timer {
                        if Instant::now() >= deadline {
                            s.sleep_timer = None;
                            if s.active_playback && !p.paused {
                                send(&mut s, &u, PlaybackCommand::SetPaused(true));
                            }
                            u.set_status_text("Sleep timer paused playback".into());
                        }
                    }
                    let label = sleep_label(s.sleep_timer, Instant::now());
                    if u.get_sleep_label().as_str() != label {
                        u.set_sleep_label(label.into());
                    }
                    if p.ended && !failed && s.sleep_timer == Some(SleepTimer::EndOfSong) {
                        // Stop after this song; Play resumes with the next one.
                        s.sleep_timer = None;
                        s.active_playback = false;
                        if let Some(index) = next_queue_index(&s) {
                            s.settings.queue.select(index);
                        }
                        u.set_paused(true);
                        u.set_position(0.0);
                        u.set_duration(0.0);
                        u.set_sleep_label("".into());
                        refresh(&u, &s);
                        save(&s.settings);
                        u.set_status_text("Sleep timer stopped after the song".into());
                    } else if p.ended && !failed {
                        let previous = s.settings.queue.current;
                        if let Some(index) = next_queue_index(&s) {
                            s.settings.queue.select(index);
                            if !play_at(&mut s, &u, 0.0) {
                                s.settings.queue.current = previous;
                                s.active_playback = false;
                                refresh(&u, &s);
                            }
                        } else {
                            s.active_playback = false;
                            u.set_paused(true);
                            s.radio_resume_when_ready = s.settings.autoplay
                                && s.account_verified
                                && current_video_id(&s).is_some();
                            request_radio(&mut s, &u, &library_tx, false);
                            if !failed {
                                u.set_status_text(
                                    if s.radio_resume_when_ready && s.account_verified {
                                        "Finding the next recommended song…"
                                    } else {
                                        "Queue finished"
                                    }
                                    .into(),
                                );
                            }
                        }
                    } else if failed && !skip_unavailable(&mut s, &u, &p) {
                        s.active_playback = false;
                        u.set_paused(true);
                        if !s.account_error {
                            let (message, action) = playback_feedback::failure(&p);
                            u.set_error_is_account(false);
                            u.set_error_retryable(true);
                            u.set_playback_error_action(action.into());
                            u.set_error_message(message.into());
                        }
                    }
                }
            },
        );
    }
    if state.borrow().settings.compact_mode {
        ui.window().set_size(slint::LogicalSize::new(780.0, 720.0));
    }
    let smoke_timer = slint::Timer::default();
    if let Some(mode) = std::env::args()
        .skip_while(|a| a != "--benchmark-mode")
        .nth(1)
    {
        ui.set_light_mode(mode != "full");
        ui.set_compact_mode(mode != "full" && mode != "collapsed");
        ui.set_collapsed(mode == "collapsed");
        let (width, height) = match mode.as_str() {
            "full" => (1200.0, 800.0),
            "collapsed" => (700.0, 132.0),
            _ => (780.0, 720.0),
        };
        ui.window().set_size(slint::LogicalSize::new(width, height));
        if let Some(count) = std::env::args()
            .skip_while(|a| a != "--benchmark-queue-count")
            .nth(1)
            .and_then(|count| count.parse::<usize>().ok())
        {
            let mut s = state.borrow_mut();
            s.settings.queue = Queue {
                tracks: (0..count.min(tide_core::MAX_QUEUE_TRACKS))
                    .map(|index| Track {
                        artists: Vec::new(),
                        title: format!("Fixture song {}", index + 1),
                        artist: "Fixture artist".into(),
                        album: "Fixture album".into(),
                        source: String::new(),
                        duration_seconds: None,
                        artwork_url: None,
                        recommended: false,
                    })
                    .collect(),
                current: (count > 0).then_some(0),
            };
            refresh(&ui, &s);
            ui.set_queue_open(true);
        }
        if let Some(source) = std::env::args()
            .skip_while(|a| a != "--benchmark-source")
            .nth(1)
        {
            let mut s = state.borrow_mut();
            s.settings.volume = Some(0.0);
            ui.set_volume(0.0);
            if send(&mut s, &ui, PlaybackCommand::SetVolume(0.0)) {
                add(&mut s, &ui, source);
            }
        }
    }
    let _connection_smoke_timer = connection_smoke.map(|directory| {
        let timer = slint::Timer::default();
        let state = state.clone();
        let tx = library_tx.clone();
        let weak = ui.as_weak();
        let began = Instant::now();
        let mut phase = 0;
        let mut original_generation = 0;
        let mut original_position = 0.0;
        let mut original_connection = None;
        timer.start(slint::TimerMode::Repeated, Duration::from_millis(100), move || {
            if began.elapsed() > Duration::from_secs(45) {
                let s = state.borrow();
                eprintln!("FAIL connection adoption phase {phase}; verified={}, active={}, status={}", s.account_verified, s.active_playback, weak.upgrade().map(|u| u.get_account_status()).unwrap_or_default());
                std::process::exit(1);
            }
            let Some(u) = weak.upgrade() else { return; };
            let mut s = state.borrow_mut();
            let snapshot = s.engine.as_ref().map(|engine| engine.snapshot()).unwrap();
            match phase {
                0 if s.account_verified && snapshot.position > 0.5 => {
                    original_generation = s.generation;
                    original_position = snapshot.position;
                    original_connection = s.saved_connection.clone();
                    s.provider.as_ref().unwrap().import_session(&Path::new(&directory).join("reconnect.json")).unwrap();
                    phase = 1;
                }
                0 if !s.active_playback => {
                    send(&mut s, &u, PlaybackCommand::SetVolume(0.0));
                    add(&mut s, &u, Path::new(&directory).join("silence.wav").to_string_lossy().into_owned());
                }
                1 if s.saved_connection != original_connection && s.pending_saved_connection.is_none()
                    && s.library_worker.is_none() && s.account_verified => {
                    assert_eq!(s.generation, original_generation, "same-account reconnect restarted playback");
                    assert!(snapshot.position > original_position, "audio did not advance during reconnect");
                    original_connection = s.saved_connection.clone();
                    original_position = snapshot.position;
                    request_library(&mut s, &u, &tx, tide_provider::Request::SwitchAccount { index: 1 });
                    phase = 2;
                }
                2 if s.saved_connection != original_connection && s.pending_saved_connection.is_none()
                    && s.library_worker.is_none() && s.account_verified => {
                    assert_eq!(s.generation, original_generation, "in-app reconnect restarted playback");
                    assert!(snapshot.position > original_position, "audio did not advance during in-app reconnect");
                    s.provider.as_ref().unwrap().import_session(&Path::new(&directory).join("switch.json")).unwrap();
                    phase = 3;
                }
                3 if s.saved_connection.as_ref().is_some_and(|c| c.account_index == 2)
                    && s.connection_resume.is_some() => {
                    // Supersede verification while preserving the user's latest
                    // pause and seek choices across another account change.
                    send(&mut s, &u, PlaybackCommand::Seek(2.0));
                    send(&mut s, &u, PlaybackCommand::SetPaused(true));
                    s.provider.as_ref().unwrap().import_session(&Path::new(&directory).join("switch-again.json")).unwrap();
                    phase = 4;
                }
                4 if s.saved_connection.as_ref().is_some_and(|c| c.account_index == 3)
                    && s.account_verified && s.connection_resume.is_none()
                    && snapshot.position >= 1.9 && snapshot.paused => {
                    assert!(s.generation > original_generation, "account switch did not resume playback");
                    send(&mut s, &u, PlaybackCommand::SetPaused(false));
                    phase = 5;
                }
                5 if snapshot.position > 2.3 && !snapshot.paused => {
                    s.provider.as_ref().unwrap().disconnect().unwrap();
                    phase = 6;
                }
                6 if s.saved_connection.is_none() && s.pending_saved_connection.is_none()
                    && !s.active_playback && !s.account_verified => {
                    println!("PASS connection adoption: browser/in-app continuity, superseded switch, pause/seek intent, disconnect");
                    slint::quit_event_loop().unwrap();
                    phase = 7;
                }
                _ => {}
            }
        });
        timer
    });
    if let Some(dir) = std::env::args().skip_while(|a| a != "--smoke-ui").nth(1) {
        if std::env::args().any(|a| a == "--smoke-library") {
            let mut s = state.borrow_mut();
            s.library_playlists = vec![
                tide_provider::Playlist {
                    owned: true,
                    artwork_url: None,
                    id: "PLfixture".into(),
                    title: "Late night focus".into(),
                    subtitle: "5 tracks".into(),
                },
                tide_provider::Playlist {
                    owned: true,
                    artwork_url: None,
                    id: "PLfixture2".into(),
                    title: "Weekend favourites".into(),
                    subtitle: "56 tracks".into(),
                },
            ];
            // Synthetic Home in the shape YouTube Music returns: several
            // full shelves, so screenshots reflect real use rather than
            // one card per shelf.
            let card = |id: &str, title: &str, subtitle: &str, kind: &str, shelf: &str| {
                tide_provider::Card {
                    artists: Vec::new(),
                    duration_seconds: None,
                    featured_artwork_url: None,
                    artwork_url: None,
                    id: id.into(),
                    title: title.into(),
                    subtitle: subtitle.into(),
                    kind: kind.into(),
                    shelf: shelf.into(),
                }
            };
            let mut cards = Vec::new();
            for (i, (title, artist)) in [
                ("A Quiet Sun", "True North"),
                ("Hollow Coast", "Echo Frame"),
                ("Tide Lines", "Nova Wells"),
                ("Paper Lanterns", "Maris"),
                ("Northbound", "Glass Harbour"),
                ("Slow Static", "Echo Frame"),
                ("Low Orbit", "Kites at Dusk"),
                ("Drift", "Nova Wells"),
                ("Still Here", "Maris"),
            ]
            .into_iter()
            .enumerate()
            {
                cards.push(card(
                    &format!("fixqp{i:06}"),
                    title,
                    artist,
                    "song",
                    "Quick picks",
                ));
            }
            for (i, (title, subtitle, kind)) in [
                ("Late night focus", "5 songs", "playlist"),
                ("Red Terrain", "Nova Wells", "album"),
                ("Your evening mix", "Made for you", "playlist"),
                ("Midnight Geometry", "Echo Frame", "album"),
                ("Weekend favourites", "56 songs", "playlist"),
                ("Lower Light", "True North", "album"),
                ("Coastline radio", "From Hollow Coast", "playlist"),
                ("Morning run", "32 songs", "playlist"),
            ]
            .into_iter()
            .enumerate()
            {
                cards.push(card(
                    &format!("PLfixla{i}"),
                    title,
                    subtitle,
                    kind,
                    "Listen again",
                ));
            }
            for (i, title) in [
                "Discover mix",
                "Chill mix",
                "Focus mix",
                "Energy mix",
                "Throwback mix",
                "Indie mix",
                "Late night mix",
                "Replay mix",
            ]
            .into_iter()
            .enumerate()
            {
                cards.push(card(
                    &format!("PLfixmx{i}"),
                    title,
                    "Made for you",
                    "playlist",
                    "Mixed for you",
                ));
            }
            for (i, (title, artist)) in [
                ("Glass Harbour", "Glass Harbour"),
                ("Kites at Dusk", "Kites at Dusk"),
                ("Salt & Signal", "Maris"),
                ("Afterglow Tapes", "Echo Frame"),
                ("Field Notes", "True North"),
                ("Neon Tidal", "Nova Wells"),
                ("Quiet Machines", "Low Orbit"),
                ("Harbour Lights", "Glass Harbour"),
            ]
            .into_iter()
            .enumerate()
            {
                cards.push(card(
                    &format!("MPREfix{i}"),
                    title,
                    artist,
                    "album",
                    "Recommended albums",
                ));
            }
            s.recommendations = cards;
            refresh_library_models(&s, &ui);
            ui.set_library_open(true);
            ui.set_account_connected(true);
            ui.set_account_name("Sample listener".into());
            ui.set_account_status("Visual test data · no account connected".into());
        }
        if std::env::args().any(|a| a == "--smoke-populated") {
            let mut s = state.borrow_mut();
            s.settings.queue = Queue {
                tracks: vec![
                    Track {
                        artists: Vec::new(),
                        duration_seconds: Some(214),
                        artwork_url: None,
                        recommended: false,
                        title: "Tide Lines".into(),
                        artist: "Nova Wells".into(),
                        album: "Red Terrain".into(),
                        source: String::new(),
                    },
                    Track {
                        artists: Vec::new(),
                        duration_seconds: Some(187),
                        artwork_url: None,
                        recommended: false,
                        title: "Hollow Coast".into(),
                        artist: "Echo Frame".into(),
                        album: "Midnight Geometry".into(),
                        source: String::new(),
                    },
                    Track {
                        artists: Vec::new(),
                        duration_seconds: Some(251),
                        artwork_url: None,
                        recommended: false,
                        title: "A Quiet Sun / An intentionally long title for layout verification"
                            .into(),
                        artist: "True North".into(),
                        album: "Lower Light".into(),
                        source: String::new(),
                    },
                    Track {
                        artists: Vec::new(),
                        duration_seconds: Some(199),
                        artwork_url: None,
                        recommended: false,
                        title: "Still Here".into(),
                        artist: "Maris".into(),
                        album: "Still Here".into(),
                        source: String::new(),
                    },
                    Track {
                        artists: Vec::new(),
                        duration_seconds: Some(242),
                        artwork_url: None,
                        recommended: false,
                        title: "Drift".into(),
                        artist: "Nova Wells".into(),
                        album: "Red Terrain".into(),
                        source: String::new(),
                    },
                ],
                current: Some(0),
            };
            refresh(&ui, &s);
            ui.set_status_text("Visual test data · playback inactive".into());
            // The playing list and a few past searches, as in real use.
            ui.set_queue_source("Late night focus".into());
            s.settings.recent_searches = vec![
                "night drive".into(),
                "Nova Wells".into(),
                "lofi beats".into(),
            ];
            ui.set_recent_searches(recent_model(&s.settings));
        }
        {
            let mut s = state.borrow_mut();
            s.detail_tracks = s.settings.queue.tracks.clone();
            s.search_tracks = s.settings.queue.tracks.iter().take(3).cloned().collect();
            for t in s.settings.queue.tracks.iter_mut().skip(3) {
                t.recommended = true;
            }
            ui.set_detail_title("Late night focus".into());
            ui.set_detail_has_cover(true);
            refresh(&ui, &s);
            refresh_content_models(&s, &ui);
        }
        if let Some(audio) = std::env::args()
            .skip_while(|a| a != "--fixture-audio")
            .nth(1)
        {
            {
                let mut s = state.borrow_mut();
                for t in s.settings.queue.tracks.iter_mut() {
                    t.source = audio.clone();
                }
                s.detail_tracks = s.settings.queue.tracks.clone();
                s.search_tracks = s.detail_tracks.iter().take(3).cloned().collect();
            }
            {
                let mut s = state.borrow_mut();
                let engine = s.engine.take();
                let original_tracks = s.settings.queue.tracks.as_ptr();
                let original_current = s.settings.queue.current;
                let original_len = s.settings.queue.tracks.len();
                let candidate = vec![s.search_tracks[0].clone()];
                assert!(!start_tracks(&mut s, &ui, candidate, 0, false));
                assert_eq!(s.settings.queue.current, original_current);
                assert_eq!(s.settings.queue.tracks.len(), original_len);
                assert_eq!(
                    s.settings.queue.tracks.as_ptr(),
                    original_tracks,
                    "Failed playlist playback must restore the original queue allocation"
                );
                s.engine = engine;
                s.command_error = None;
                ui.set_error_message("".into());
            }
            library_start::smoke(&state, &ui);
            ui.set_search_open(true);
            ui.set_library_open(false);
            ui.invoke_select_search_track(1);
            assert!(
                ui.get_search_open() && !ui.get_queue_open(),
                "Song play must preserve search"
            );
            assert_eq!(
                state.borrow().settings.queue.tracks.len(),
                1,
                "Playing a search song starts a fresh seed"
            );
            ui.invoke_queue_search_track(2, false);
            {
                let mut s = state.borrow_mut();
                let mut automatic = s.search_tracks[0].clone();
                automatic.recommended = true;
                s.settings.queue.tracks.push(automatic);
            }
            ui.invoke_queue_search_track(0, true);
            assert_eq!(state.borrow().settings.queue.tracks[1].title, "Tide Lines");
            assert!(
                state
                    .borrow()
                    .settings
                    .queue
                    .tracks
                    .last()
                    .unwrap()
                    .recommended
            );
            ui.invoke_toggle_autoplay();
            assert!(
                !state
                    .borrow()
                    .settings
                    .queue
                    .tracks
                    .iter()
                    .any(|t| t.recommended),
                "Autoplay off removes upcoming suggestions"
            );
            ui.invoke_toggle_autoplay();
            ui.set_search_open(false);
            ui.set_detail_open(true);
            ui.invoke_select_detail_track(2);
            assert!(
                ui.get_detail_open() && !ui.get_queue_open(),
                "Playlist play must preserve detail view"
            );
            assert_eq!(state.borrow().settings.queue.current, Some(2));
            ui.invoke_shuffle_detail();
            assert_eq!(state.borrow().settings.queue.current, Some(0));
            ui.invoke_media_command(3, 0.0);
            assert_eq!(
                state.borrow().settings.queue.current,
                Some(1),
                "Media Next advances once"
            );
            assert!(ui.get_detail_open(), "Media Next preserves browsing");
            ui.invoke_media_command(4, 0.0);
            assert_eq!(
                state.borrow().settings.queue.current,
                Some(0),
                "Media Previous moves back once"
            );
            {
                let mut s = state.borrow_mut();
                let previous_tracks = s.detail_tracks.clone();
                let previous_queue = s.settings.queue.tracks.clone();
                let previous_generation = s.generation;
                let connected = ui.get_account_connected();
                ui.set_account_connected(true);
                ui.set_detail_title("Back navigation fixture".into());
                ui.set_queue_open(true);
                let mut song = previous_tracks[0].clone();
                song.artists = vec![
                    tide_core::Artist {
                        id: "UC1234567890123456789012".into(),
                        name: "Band".into(),
                    },
                    tide_core::Artist {
                        id: "UCabcdefghijklmnopqrstuv".into(),
                        name: "Guest".into(),
                    },
                ];
                artists::open(&mut s, &ui, &library_tx, song);
                assert!(ui.get_artist_picker_open());
                assert!(
                    s.detail_tracks.is_empty(),
                    "previous detail tracks must move into bounded history"
                );
                artists::back(&mut s, &ui);
                assert_eq!(s.detail_tracks, previous_tracks);
                assert_eq!(s.settings.queue.tracks, previous_queue);
                assert_eq!(s.generation, previous_generation);
                assert!(s.active_playback && ui.get_detail_open() && !ui.get_detail_is_artist());
                assert_eq!(ui.get_detail_title(), "Back navigation fixture");
                assert!(
                    ui.get_queue_open(),
                    "Back must restore the queue drawer too"
                );
                ui.set_queue_open(false);
                assert!(s.artist_origin.is_none() && !ui.get_artist_picker_open());
                ui.set_account_connected(connected);
                println!(
                    "PASS: artist Back restores playlist without changing queue or active playback"
                );
            }
            let title = state.borrow().settings.queue.tracks[2].title.clone();
            ui.invoke_reorder_queue_track(2, 1);
            assert_eq!(state.borrow().settings.queue.tracks[1].title, title);
            ui.invoke_remove_queue_track(1);
            assert_eq!(state.borrow().settings.queue.tracks.len(), 4);
            playlist_loading::verify(&mut state.borrow_mut(), &ui);
            {
                let mut s = state.borrow_mut();
                send(&mut s, &ui, PlaybackCommand::Stop);
                s.active_playback = false;
                s.settings.queue = Queue {
                    tracks: s.detail_tracks.clone(),
                    current: Some(0),
                };
                for t in s.settings.queue.tracks.iter_mut().skip(3) {
                    t.recommended = true;
                }
                refresh(&ui, &s);
            }
            ui.set_detail_open(false);
            ui.set_paused(true);
            {
                let mut s = state.borrow_mut();
                s.settings.queue.tracks[0].duration_seconds = Some(60);
                s.settings.playback_bookmark = Some(PlaybackBookmark {
                    source: audio,
                    seconds: 20.0,
                });
                ui.set_duration(60.0);
                ui.set_position(20.0);
            }
            ui.invoke_change_volume(0.0);
            ui.invoke_seek(30.0);
            assert_eq!(ui.get_position(), 30.0);
            ui.invoke_toggle_pause();
            {
                let mut s = state.borrow_mut();
                let engine = s.engine.as_ref().expect("Local playback runtime");
                let deadline = Instant::now() + Duration::from_secs(10);
                loop {
                    let p = engine.snapshot();
                    assert!(p.error.is_none(), "Restored playback failed");
                    if p.generation == s.generation && !p.loading && p.position > 30.05 {
                        break;
                    }
                    assert!(Instant::now() < deadline, "Edited position did not resume");
                    std::thread::sleep(Duration::from_millis(25));
                }
                send(&mut s, &ui, PlaybackCommand::Stop);
                s.active_playback = false;
                s.settings.queue.tracks[0].duration_seconds = None;
                ui.set_position(0.0);
                ui.set_duration(0.0);
                ui.set_paused(true);
            }
            println!("PASS: edited saved playhead resumed decoded local audio");
            {
                // Removing the playing song when its successor is a local file
                // that has since gone missing must stop the removed song.
                let mut s = state.borrow_mut();
                let saved_queue = s.settings.queue.clone();
                let missing = std::env::temp_dir().join(format!(
                    "tide-missing-successor-{}.flac",
                    std::process::id()
                ));
                let _ = std::fs::remove_file(&missing);
                let mut successor = saved_queue.tracks[0].clone();
                successor.title = "Missing successor".into();
                successor.source = missing.to_string_lossy().into_owned();
                s.settings.queue = Queue {
                    tracks: vec![saved_queue.tracks[0].clone(), successor.clone()],
                    current: Some(0),
                };
                assert!(play(&mut s, &ui), "Fixture audio did not start");
                let engine = s.engine.as_ref().expect("Local playback runtime");
                let deadline = Instant::now() + Duration::from_secs(10);
                loop {
                    let p = engine.snapshot();
                    assert!(p.error.is_none(), "Fixture playback failed");
                    if p.generation == s.generation && !p.loading && p.position > 0.0 {
                        break;
                    }
                    assert!(Instant::now() < deadline, "Fixture audio did not play");
                    std::thread::sleep(Duration::from_millis(25));
                }
                let generation = s.generation;
                drop(s);
                ui.invoke_remove_queue_track(0);
                let mut s = state.borrow_mut();
                assert!(
                    !s.active_playback,
                    "Removed song kept playing after a rejected successor"
                );
                assert_eq!(
                    s.generation, generation,
                    "A rejected successor must not commit a generation"
                );
                assert_eq!(s.settings.queue.tracks.len(), 1);
                assert_eq!(s.settings.queue.tracks[0].source, successor.source);
                assert!(
                    s.settings.playback_bookmark.is_none(),
                    "Removed song's position was bookmarked"
                );
                let p = s
                    .engine
                    .as_ref()
                    .expect("Local playback runtime")
                    .snapshot();
                assert!(
                    p.paused && p.position == 0.0,
                    "Removed song's audio was not stopped"
                );
                assert!(ui.get_paused());
                s.settings.queue = saved_queue;
                s.command_error = None;
                ui.set_error_message("".into());
                refresh(&ui, &s);
            }
            println!("PASS: removing the playing song stops it when the successor file is missing");
            ui.set_status_text("Visual test data · playback inactive".into());
            println!("PASS: native song/playlist play preserves browsing; search seed, queue priority, autoplay off, shuffle, reorder and removal");
            println!("PASS: media Next/Previous share player actions and preserve browsing");
        }
        let output = PathBuf::from(dir);
        std::fs::create_dir_all(&output)?;
        let step = Rc::new(RefCell::new(0));
        let smoke_state = state.clone();
        let weak = ui.as_weak();
        ui.set_light_mode(false);
        ui.set_home_open(true);
        ui.set_library_open(false);
        ui.set_queue_open(false);
        ui.invoke_change_volume(33.0);
        assert_eq!(
            ui.get_volume(),
            33.0,
            "Volume display must follow the slider"
        );
        // `--smoke-size 1920x1040` captures the full-screen layout.
        let (smoke_width, smoke_height) = std::env::args()
            .skip_while(|a| a != "--smoke-size")
            .nth(1)
            .and_then(|size| {
                let (w, h) = size.split_once('x')?;
                Some((w.parse::<f32>().ok()?, h.parse::<f32>().ok()?))
            })
            .unwrap_or((1200.0, 800.0));
        // `--smoke-size max` starts maximized like a normal launch, exercising
        // the native maximize, compact and mini-player restore paths.
        let smoke_maximized = std::env::args()
            .skip_while(|a| a != "--smoke-size")
            .nth(1)
            .is_some_and(|size| size == "max");
        if smoke_maximized {
            maximize_when_ready(&ui);
        } else {
            ui.window()
                .set_size(slint::LogicalSize::new(smoke_width, smoke_height));
        }
        smoke_timer.start(
            slint::TimerMode::Repeated,
            // Room for the queue drag checks to finish before the next capture,
            // even at full-screen sizes on the software renderer.
            Duration::from_secs(5),
            move || {
                let Some(u) = weak.upgrade() else {
                    return;
                };
                let mut i = step.borrow_mut();
                let name = match *i {
                    0 => "full.png",
                    1 => "light.png",
                    2 => "compact-queue.png",
                    3 => "compact-library.png",
                    4 => "playlist-detail.png",
                    5 => "search.png",
                    6 => "queue.png",
                    7 => "settings.png",
                    8 => "library.png",
                    9 => "collapsed.png",
                    10 => "restored.png",
                    _ => "now-playing.png",
                };
                if let Ok(pixels) = u.window().take_snapshot() {
                    if let Some(image) = image::RgbaImage::from_raw(
                        pixels.width(),
                        pixels.height(),
                        pixels.as_bytes().to_vec(),
                    ) {
                        if let Err(e) = image.save(output.join(name)) {
                            eprintln!("Snapshot failed: {e}");
                        }
                    }
                }
                match *i {
                    0 => {
                        if smoke_maximized {
                            assert!(u.window().is_maximized(), "Tide must open maximized");
                            println!("PASS: Tide opens maximized");
                        }
                        let size = u.window().size();
                        u.invoke_switch_mode();
                        assert_eq!(size, u.window().size(), "Theme must preserve window size");
                    }
                    1 => {
                        u.invoke_toggle_compact();
                        u.set_queue_open(true);
                    }
                    2 => {
                        u.set_queue_open(false);
                        u.set_library_open(true);
                    }
                    3 => {
                        // Leaving compact returns to the window state from before it.
                        u.invoke_toggle_compact();
                        u.invoke_switch_mode();
                        u.set_detail_open(true);
                    }
                    4 => {
                        if smoke_maximized {
                            assert!(u.window().is_maximized(), "Leaving compact must return to full screen");
                            println!("PASS: leaving compact mode returns to the maximized window");
                        } else {
                            let size = u.window().size().to_logical(u.window().scale_factor());
                            // Windows may clip the height to the work area above the taskbar.
                            assert!(
                                size.width == smoke_width && size.height > 720.0 && size.height <= smoke_height,
                                "Leaving compact must restore the previous size, got {size:?}"
                            );
                        }
                        u.set_detail_open(false);
                        u.set_search_open(true);
                    }
                    5 => {
                        u.set_search_open(false);
                        u.set_library_open(false);
                        u.set_queue_open(true);
                    }
                    6 => {
                        if smoke_state.borrow().settings.queue.tracks.len() < 3 {
                            u.set_queue_open(false);
                            u.set_settings_open(true);
                            *i += 1;
                            return;
                        }
                        use slint::platform::{PointerEventButton, WindowEvent};
                        let (title, generation) = {
                            let s = smoke_state.borrow();
                            (s.settings.queue.tracks[1].title.clone(), s.generation)
                        };
                        let window_width = u.window().size().width as f32 / u.window().scale_factor();
                        let start = slint::LogicalPosition::new(window_width - 306.0, 277.0);
                        let target = slint::LogicalPosition::new(window_width - 300.0, 363.0);
                        u.window().dispatch_event(WindowEvent::PointerMoved { position: start });
                        u.window().dispatch_event(WindowEvent::PointerPressed {
                            position: start, button: PointerEventButton::Left,
                        });
                        let drag_output = output.clone();
                        let weak = u.as_weak();
                        let drag_state = smoke_state.clone();
                        slint::Timer::single_shot(Duration::from_millis(30), move || {
                        let Some(u) = weak.upgrade() else { return; };
                        u.window().dispatch_event(WindowEvent::PointerMoved { position: target });
                        let weak = u.as_weak();
                        slint::Timer::single_shot(Duration::from_millis(30), move || {
                        let Some(u) = weak.upgrade() else { return; };
                        if let Ok(pixels) = u.window().take_snapshot() {
                            if let Some(image) = image::RgbaImage::from_raw(pixels.width(), pixels.height(), pixels.as_bytes().to_vec()) {
                                image.save(drag_output.join("queue-drag.png")).expect("Save drag marker snapshot");
                            }
                        }
                        u.window().dispatch_event(WindowEvent::PointerReleased {
                            position: target, button: PointerEventButton::Left,
                        });
                        let weak = u.as_weak();
                        slint::Timer::single_shot(Duration::from_millis(50), move || {
                            let s = drag_state.borrow();
                            assert_eq!(s.settings.queue.tracks[2].title, title, "Dragging must move the selected song to the drop position");
                            assert_eq!(s.settings.queue.current, Some(0), "Dragging must keep the playing song fixed");
                            assert_eq!(s.generation, generation, "Dragging must not start playback");
                            println!("PASS: native pointer drag reorders upcoming songs without starting playback");
                            drop(s);
                            if let Some(u) = weak.upgrade() {
                                let saved_queue = drag_state.borrow().settings.queue.clone();
                                {
                                    let mut s = drag_state.borrow_mut();
                                    s.settings.queue = Queue {
                                        tracks: (0..100).map(|index| Track {
                                            artists: Vec::new(),
                                            title: format!("Drag fixture {index}"),
                                            artist: "Fixture artist".into(), album: String::new(),
                                            source: String::new(), duration_seconds: None, artwork_url: None, recommended: false,
                                        }).collect(),
                                        current: Some(0),
                                    };
                                    refresh(&u, &s);
                                }
                                let _ = u.window().take_snapshot();
                                u.window().dispatch_event(WindowEvent::PointerMoved { position: start });
                                u.window().dispatch_event(WindowEvent::PointerPressed { position: start, button: PointerEventButton::Left });
                                let _ = u.window().take_snapshot();
                                // Keep the gesture near the queue bottom after removing the
                                // old status strip, including different client heights/DPI.
                                let client_height = u.window().size().height as f32 / u.window().scale_factor();
                                let edge = slint::LogicalPosition::new(start.x, client_height - 182.0);
                                u.window().dispatch_event(WindowEvent::PointerMoved { position: edge });
                                let weak = u.as_weak();
                                slint::Timer::single_shot(Duration::from_millis(1000), move || {
                                    if let Some(u) = weak.upgrade() {
                                        u.window().dispatch_event(WindowEvent::PointerReleased { position: edge, button: PointerEventButton::Left });
                                        let weak = u.as_weak();
                                        slint::Timer::single_shot(Duration::from_millis(50), move || {
                                            let mut s = drag_state.borrow_mut();
                                            let target = s.settings.queue.tracks.iter().position(|track| track.title == "Drag fixture 1").unwrap();
                                            assert!(target > 5, "Edge drag must continue after its source scrolls out of view: {target}");
                                            assert_eq!(s.settings.queue.current, Some(0));
                                            assert_eq!(s.generation, generation);
                                            assert_eq!(s.settings.queue.tracks.len(), 100);
                                            println!("PASS: native long drag survives row recycling and edge autoscroll");
                                            s.settings.queue = saved_queue;
                                            if let Some(u) = weak.upgrade() {
                                                refresh(&u, &s);
                                                u.set_queue_open(false);
                                                u.set_settings_open(true);
                                            }
                                        });
                                    }
                                });
                            }
                        });
                        });
                        });
                    }
                    7 => {
                        u.set_settings_open(false);
                        u.set_library_open(true);
                    }
                    8 => {
                        u.invoke_collapse_player();
                    }
                    9 => {
                        u.invoke_collapse_player();
                        u.set_library_open(false);
                        u.set_home_open(true);
                    }
                    10 => {
                        if smoke_maximized {
                            assert!(u.window().is_maximized(), "Mini player Restore must return to full screen");
                            println!("PASS: maximized -> mini player -> Restore returns to the maximized window");
                        }
                        u.set_settings_open(false);
                        u.set_queue_open(false);
                        // Synthetic lyrics show Now Playing's live preview.
                        u.set_lyrics_lines(ModelRc::new(VecModel::from(
                            [
                                "Salt on the window",
                                "Lines in the sand",
                                "We follow the tide out",
                                "As far as we can",
                                "And back to the harbour",
                                "Before the light ends",
                            ]
                            .map(|text| LyricRow {
                                text: text.into(),
                                word_timed: false,
                            })
                            .to_vec(),
                        )));
                        u.set_lyrics_active(2);
                        u.set_sleep_label("25 min".into());
                        u.set_now_playing_open(true);
                    }
                    _ => {
                        let _ = u.hide();
                        let _ = slint::quit_event_loop();
                    }
                }
                *i += 1;
            },
        );
    }
    let early_skip_passed = Rc::new(RefCell::new(!smoke_early_skip));
    if smoke_early_skip {
        let sources: Vec<_> = std::env::args()
            .skip_while(|a| a != "--smoke-early-skip" && a != "--smoke-early-skip-session")
            .skip(1)
            .take(2)
            .collect();
        if sources.len() != 2 || sources.iter().any(|source| !is_youtube_source(source)) {
            return Err("Early-skip smoke requires two public YouTube URLs".into());
        }
        ui.invoke_change_volume(0.0);
        {
            let mut s = state.borrow_mut();
            s.settings.autoplay = false;
            s.settings.queue = Queue {
                tracks: sources
                    .iter()
                    .enumerate()
                    .map(|(index, source)| Track {
                        artists: Vec::new(),
                        title: format!("Early skip probe {}", index + 1),
                        artist: String::new(),
                        album: String::new(),
                        source: source.clone(),
                        duration_seconds: None,
                        artwork_url: None,
                        recommended: false,
                    })
                    .collect(),
                current: Some(0),
            };
        }
        let state = state.clone();
        let weak = ui.as_weak();
        let passed = early_skip_passed.clone();
        let started = std::time::Instant::now();
        let mut skip_started: Option<std::time::Instant> = None;
        let mut playback_started = false;
        smoke_timer.start(slint::TimerMode::Repeated, Duration::from_millis(25), move || {
            let Some(u) = weak.upgrade() else { return; };
            if !playback_started {
                let mut s = state.borrow_mut();
                if !smoke_skip_session || s.account_verified {
                    if !play(&mut s, &u) {
                        eprintln!("Could not start early-skip probe");
                        let _ = slint::quit_event_loop();
                        return;
                    }
                    playback_started = true;
                } else if started.elapsed() > Duration::from_secs(90) {
                    eprintln!("Early-skip session verification timed out");
                    let _ = slint::quit_event_loop();
                }
                return;
            }
            // Drop the state borrow before invoking the same Next callback that
            // the player button and Windows media key use.
            let ready = {
                let s = state.borrow();
                let engine = s.engine.as_ref().unwrap();
                let p = engine.snapshot();
                assert_eq!(p.volume, 0.0, "Early-skip probe must stay muted");
                if p.error.is_some() {
                    eprintln!("Early-skip playback failed");
                    let _ = slint::quit_event_loop();
                    return;
                }
                if let Some(skipped_at) = skip_started.filter(|_| p.generation == 2 && !p.loading && p.position > 0.05) {
                    *passed.borrow_mut() = true;
                    println!("PASS early skip: {:.3}s from Next to decoded audio; prepared without seeking near EOF", skipped_at.elapsed().as_secs_f64());
                    let _ = u.hide(); let _ = slint::quit_event_loop(); return;
                }
                skip_started.is_none() && p.generation == 1 && !p.loading && p.duration > 120.0
                    && p.duration - p.position > 60.0 && engine.next_is_prepared(&sources[1])
            };
            if ready {
                println!("Next stream ready after {:.3}s from initial Load", started.elapsed().as_secs_f64());
                skip_started = Some(std::time::Instant::now());
                u.invoke_media_command(3, 0.0);
            }
            if started.elapsed() > Duration::from_secs(90) {
                eprintln!("Early-skip smoke timed out"); let _ = u.hide(); let _ = slint::quit_event_loop();
            }
        });
    }
    let autoplay_passed = Rc::new(RefCell::new(!smoke_autoplay));
    if smoke_autoplay {
        let state = state.clone();
        let weak = ui.as_weak();
        let passed = autoplay_passed.clone();
        let started = std::time::Instant::now();
        let mut stage = 0;
        smoke_timer.start(slint::TimerMode::Repeated, Duration::from_secs(1), move || {
            let Some(u) = weak.upgrade() else { return; };
            let mut s = state.borrow_mut();
            if stage == 0 && s.account_verified && s.library_worker.is_none() {
                if add(&mut s, &u, "https://www.youtube.com/watch?v=K4DyBUG242c".into()) {
                    stage = 1;
                }
            } else if stage == 1 && s.settings.queue.tracks.len() > 1 && u.get_duration() > 2.0
                && s.library_worker.is_none() {
                if smoke_autoplay_depletion {
                    let current = s.settings.queue.current.unwrap();
                    let upcoming = s.settings.queue.tracks.len() - current - 1;
                    let generation = s.generation;
                    drop(s);
                    for _ in 0..upcoming {
                        u.invoke_remove_queue_track((current + 1) as i32);
                    }
                    s = state.borrow_mut();
                    if s.settings.queue.tracks.len() != current + 1 || s.generation != generation {
                        eprintln!("Autoplay depletion probe could not remove upcoming tracks safely");
                        let _ = slint::quit_event_loop();
                        return;
                    }
                    println!("Autoplay depletion check: upcoming rows removed without restarting current playback");
                }
                let near_end = f64::from(u.get_duration()) - 0.2;
                send(&mut s, &u, PlaybackCommand::Seek(near_end));
                stage = 2;
            } else if stage == 2 && s.generation >= 2 && u.get_position() > 0.0 {
                *passed.borrow_mut() = true;
                if smoke_autoplay_depletion {
                    println!("PASS: depleted queue refilled and native EOF continued decoded playback; muted playback");
                } else {
                    println!("PASS: recommendations appended and native EOF advanced to the next song; muted playback");
                }
                let _ = u.hide();
                let _ = slint::quit_event_loop();
            }
            if started.elapsed() > Duration::from_secs(120) {
                eprintln!("Autoplay smoke timed out at stage {stage}");
                let _ = u.hide();
                let _ = slint::quit_event_loop();
            }
        });
    }
    let _scroll_stress = scroll_stress
        .zip(stress_feed)
        .map(|(count, feed)| scroll_stress::start(&state, &ui, count, feed));
    let _drive_generated = drive_generated.then(|| generated_drive::start(&state, &ui));
    let _drive_playback = drive_playback.then(|| generated_drive::start_playback(&state, &ui));
    let listening = listening_seconds
        .map(|seconds| listening::start(state.clone(), &ui, seconds, local_listening_source));
    // Sustained probes must not expose a second interactive player or compete
    // with the user's window. Keep timers running without a visible window.
    let performance = performance_args
        .map(|(output, source)| performance::start(state.clone(), &ui, output, source));
    let _updater = updater::wire(&ui, !state.borrow().settings.transient);
    // Open full screen (maximized), like other desktop players. Compact mode
    // keeps its small window, and tests keep their fixed sizes. The request
    // waits for the event loop so the native window exists.
    if !test_mode && !state.borrow().settings.compact_mode {
        maximize_when_ready(&ui);
    }
    // Linux: the close button hides Tide to the tray when "Keep playing when
    // I close Tide" is on, matching the Windows notification-area behaviour.
    #[cfg(target_os = "linux")]
    if !test_mode && listening_seconds.is_none() && !state.borrow().settings.transient {
        let _ = platform::integrate_desktop_entry();
    }
    #[cfg(target_os = "linux")]
    {
        let media = media.clone();
        ui.window().on_close_requested(move || {
            if media
                .borrow()
                .as_ref()
                .is_some_and(|session| session.hide_to_tray())
            {
                slint::CloseRequestResponse::KeepWindowShown
            } else {
                slint::CloseRequestResponse::HideWindow
            }
        });
    }
    #[cfg(target_os = "macos")]
    let _mac_shell = (!test_mode && listening_seconds.is_none() && !smoke_autoplay_depletion)
        .then(|| mac_shell::install(&ui, state.clone()));
    let result = if listening_seconds.is_some() || smoke_autoplay_depletion {
        ui.hide()?;
        slint::run_event_loop_until_quit()
    } else {
        ui.run()
    };
    timer.stop();
    if let Some((timer, _)) = &performance {
        timer.stop();
    }
    preparation_timer.stop();
    media_timer.stop();
    output_timer.stop();
    #[cfg(native_shell)]
    shortcuts.borrow_mut().take();
    media.borrow_mut().take();
    window_fit_timer.stop();
    smoke_timer.stop();
    if let Some((timer, _)) = &listening {
        timer.stop();
    }
    let mut s = state.borrow_mut();
    let snapshot = s.engine.as_ref().map(|engine| engine.snapshot());
    let bookmarked = snapshot
        .as_ref()
        .is_some_and(|snapshot| bookmark_playback(&mut s, snapshot));
    #[cfg(feature = "experimental-jams")]
    jam::leave(&mut s, &ui, "Jam closed");
    if bookmarked || s.volume_save_pending {
        save(&s.settings);
    }
    settings_store::flush();
    s.search_cancel.store(true, Ordering::Release);
    s.library_cancel.store(true, Ordering::Release);
    if let Some(worker) = s.library_worker.take() {
        let _ = worker.join();
    }
    if let Some(worker) = s.library_rest.stop() {
        let _ = worker.join();
    }
    if let Some(worker) = s.search_worker.take() {
        let _ = worker.join();
    }
    // UI callbacks and async pickers can retain State after the event loop ends.
    // Join the playback worker now, rather than waiting for the last State owner
    // to disappear, so native helpers finish before the application returns.
    s.music_feedback.shutdown();
    let mut updates = std::mem::take(&mut s.pending_cookie_updates);
    updates.extend(std::mem::take(&mut s.crossfade).finish());
    if let Some(engine) = s.engine.take() {
        updates.extend(engine.take_cookie_updates());
        updates.extend(engine.finish());
    }
    save_final_cookies(&s, updates);
    result?;
    if performance
        .as_ref()
        .is_some_and(|(_, passed)| !passed.get())
    {
        return Err("Local performance verification did not complete".into());
    }
    if listening
        .as_ref()
        .is_some_and(|(_, passed)| !*passed.borrow())
    {
        return Err("Sustained listening verification did not complete".into());
    }
    if !*early_skip_passed.borrow() {
        return Err("Early-skip verification did not complete".into());
    }
    if !*autoplay_passed.borrow() {
        return Err("Live autoplay verification did not complete".into());
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn a_repeated_press_on_the_loading_page_is_recognised() {
        use tide_provider::Request::{Album, Liked, Playlist, Supermix};
        let page = |id: &str, page| Playlist {
            id: id.into(),
            page,
        };
        assert!(same_page(&page("PLa", 0), &page("PLa", 0)));
        assert!(!same_page(&page("PLa", 0), &page("PLa", 1)));
        assert!(!same_page(&page("PLa", 0), &page("PLb", 0)));
        assert!(same_page(&Liked { page: 0 }, &Liked { page: 0 }));
        assert!(same_page(&Supermix, &Supermix));
        assert!(!same_page(
            &Album { id: "a".into() },
            &Album { id: "b".into() }
        ));
        assert!(!same_page(&Supermix, &Liked { page: 0 }));
    }

    #[test]
    fn songs_played_from_search_are_remembered_newest_first_and_matched() {
        let song = |title: &str, artist: &str, id: &str| Track {
            title: title.into(),
            artist: artist.into(),
            artists: Vec::new(),
            album: String::new(),
            source: format!("https://music.youtube.com/watch?v={id}"),
            duration_seconds: None,
            artwork_url: None,
            recommended: false,
        };
        let mut settings = Settings::default();
        for index in 0..7 {
            remember_pick(
                &mut settings,
                &song(&format!("Song {index}"), "Band", &index.to_string()),
            );
        }
        remember_pick(&mut settings, &song("Blinding Lights", "The Weeknd", "bl"));
        remember_pick(&mut settings, &song("Song 6", "Band", "6"));
        assert_eq!(settings.recent_picks.len(), MAX_RECENT_PICKS);
        assert_eq!(settings.recent_picks[0].title, "Song 6");
        assert_eq!(settings.recent_picks[1].title, "Blinding Lights");
        assert_eq!(
            pick_caption(&settings.recent_picks[1]),
            "Blinding Lights · The Weeknd"
        );
        assert_eq!(matching_picks(&settings, "weeknd BLIND"), [1]);
        assert!(matching_picks(&settings, "   ").is_empty());
        assert!(matching_picks(&settings, "nothing here").is_empty());
        let mut private = Settings {
            transient: true,
            ..Default::default()
        };
        remember_pick(&mut private, &song("Hidden", "", "h"));
        assert!(private.recent_picks.is_empty());
    }

    #[test]
    fn paging_keeps_rows_only_for_the_same_collection() {
        use tide_provider::Request::{Album, Liked, Playlist};
        let page = |id: &str, page| Playlist {
            id: id.into(),
            page,
        };
        let current = page("PLfirst", 0);
        assert!(same_playlist(&current, &page("PLfirst", 1)));
        assert!(same_playlist(&Liked { page: 1 }, &Liked { page: 0 }));
        assert!(!same_playlist(&current, &page("PLsecond", 1)));
        assert!(!same_playlist(&current, &Liked { page: 1 }));
        assert!(!same_playlist(
            &current,
            &Album {
                id: "PLfirst".into()
            }
        ));
    }
    #[test]
    fn only_page_views_are_queued_behind_a_loading_page() {
        use tide_provider::Request;
        // Opening pages is latest-wins; playback and account work never is.
        assert!(super::is_navigation(&Request::Home));
        assert!(super::is_navigation(&Request::Playlist {
            page: 0,
            id: "PLx".into()
        }));
        assert!(super::is_navigation(&Request::Liked { page: 0 }));
        assert!(!super::is_navigation(&Request::Radio {
            video_id: "x".into()
        }));
        assert!(!super::is_navigation(&Request::Search {
            query: "x".into(),
            kind: tide_provider::SearchKind::All,
            continuation: None,
        }));
    }

    #[test]
    fn large_covers_stay_within_the_cache_so_cards_never_swap_renditions() {
        // Eight visible playlist cards used to request eight large covers for a
        // four-entry cache, evicting each other on every refresh.
        let visible: Vec<usize> = (0..12).rev().collect();
        let slots = super::feature_slots(&visible, |i| i % 3 != 0, true);
        assert_eq!(slots, vec![1, 2, 4, 5]);
        assert!(slots.len() <= crate::artwork::FEATURE_CAPACITY);
        assert_eq!(super::feature_slots(&visible, |i| i % 3 != 0, true), slots);
        assert!(super::feature_slots(&visible, |_| true, false).is_empty());
    }

    #[test]
    fn upgrade_restores_preferences_even_if_queue_or_other_fields_are_incompatible() {
        let settings = restore_settings(serde_json::json!({
            "history_feedback": true,
            "discord_presence": true,
            "light_mode": true,
            "volume": 37.0,
            "shortcuts": ["Ctrl+Alt+P", "Ctrl+Alt+Left", "Ctrl+Alt+Right"],
            "queue": {"tracks": "damaged old queue"},
            "mini_opacity": "invalid type",
            "future_version_field": true
        }));
        assert!(settings.history_feedback);
        assert!(settings.discord_presence);
        assert!(settings.light_mode);
        assert_eq!(settings.volume, Some(37.0));
        assert_eq!(settings.shortcuts[0], "Ctrl+Alt+P");
        assert!(settings.queue.tracks.is_empty());
        assert_eq!(settings.mini_opacity, 100);
        assert!(settings.autoplay);
    }

    #[test]
    fn preferences_survive_save_restart_and_upgrade_with_both_opt_in_states() {
        let directory = tempfile::tempdir().unwrap();
        let path = directory.path().join("TideMusic/settings.json");
        for enabled in [true, false] {
            let settings = Settings {
                history_feedback: enabled,
                discord_presence: enabled,
                normalize_volume: enabled,
                close_to_tray: enabled,
                follow_windows_theme: enabled,
                library_grid: enabled,
                trackpad_swipe: enabled,
                swipe_reversed: enabled,
                audio_device: "wasapi/fixture".into(),
                light_mode: true,
                ..Settings::default()
            };
            settings_store::save(&path, &serde_json::to_vec(&settings).unwrap()).unwrap();
            let restored = restore_settings(settings_store::load(&path).unwrap());
            assert_eq!(restored.history_feedback, enabled);
            assert_eq!(restored.discord_presence, enabled);
            assert_eq!(restored.normalize_volume, enabled);
            assert_eq!(restored.close_to_tray, enabled);
            assert_eq!(restored.follow_windows_theme, enabled);
            assert_eq!(restored.library_grid, enabled);
            assert_eq!(restored.trackpad_swipe, enabled);
            assert_eq!(restored.swipe_reversed, enabled);
            assert_eq!(restored.audio_device, "wasapi/fixture");
            assert!(restored.light_mode);
        }
        let old = restore_settings(serde_json::json!({"light_mode": true}));
        assert!(!old.history_feedback);
        assert!(!old.discord_presence);
        assert!(!old.close_to_tray);
        assert!(old.light_mode);
        assert!(old.library_grid);
        // Upgrades get player swipes on, in the natural direction.
        assert!(old.trackpad_swipe);
        assert!(!old.swipe_reversed);
    }

    #[test]
    fn sleep_timer_cycles_through_presets_and_labels_remaining_time() {
        let now = Instant::now();
        let mut timer = None;
        let mut labels = Vec::new();
        for _ in 0..6 {
            timer = next_sleep_timer(timer, now);
            labels.push(sleep_label(timer, now));
        }
        assert_eq!(
            labels,
            ["15 min", "30 min", "45 min", "60 min", "End of song", ""]
        );
        let almost = Some(SleepTimer::At(now + Duration::from_secs(20)));
        assert_eq!(sleep_label(almost, now), "1 min");
        assert_eq!(
            sleep_label(Some(SleepTimer::At(now)), now + Duration::from_secs(5)),
            "1 min"
        );
    }

    #[test]
    fn sleep_timer_that_elapses_while_idle_is_cleared_before_the_next_session() {
        let start = Instant::now();
        let deadline = start + Duration::from_secs(15 * 60);
        let mut timer = Some(SleepTimer::At(deadline));
        // Playback stops before the deadline; nothing happens until it passes.
        assert!(!expire_idle_sleep_timer(
            &mut timer,
            false,
            start + Duration::from_secs(60)
        ));
        assert_eq!(timer, Some(SleepTimer::At(deadline)));
        // Still idle after the deadline: the timer is dropped, not kept for later.
        assert!(expire_idle_sleep_timer(
            &mut timer,
            false,
            deadline + Duration::from_secs(1)
        ));
        assert_eq!(timer, None);
        // Pressing Play afterwards finds no timer to pause the new song.
        assert!(!expire_idle_sleep_timer(
            &mut timer,
            true,
            deadline + Duration::from_secs(2)
        ));
        assert_eq!(timer, None);
        // An active session still owns its deadline and the end-of-song timer is untouched.
        let mut active = Some(SleepTimer::At(deadline));
        assert!(!expire_idle_sleep_timer(
            &mut active,
            true,
            deadline + Duration::from_secs(1)
        ));
        assert_eq!(active, Some(SleepTimer::At(deadline)));
        let mut end_of_song = Some(SleepTimer::EndOfSong);
        assert!(!expire_idle_sleep_timer(&mut end_of_song, false, deadline));
        assert_eq!(end_of_song, Some(SleepTimer::EndOfSong));
    }
    #[test]
    fn every_saved_setting_is_restored_on_load() {
        // A field missing from restore_settings is saved but silently dropped
        // on the next start (0.4.18 shipped this for recent searches).
        let saved = Settings {
            recent_searches: vec!["night drive".into(), "lofi".into()],
            animations: false,
            ..Settings::default()
        };
        let restored = restore_settings(serde_json::to_value(&saved).unwrap());
        assert_eq!(restored.recent_searches, ["night drive", "lofi"]);
        assert!(!restored.animations);
        assert!(restore_settings(serde_json::json!({})).animations);
    }

    #[test]
    fn retired_compact_preset_does_not_hide_navigation_after_upgrade() {
        let restored = restore_settings(
            serde_json::json!({"compact_mode":true,"light_mode":true,"volume":53.0}),
        );
        assert!(!restored.compact_mode);
        assert!(restored.light_mode);
        assert_eq!(restored.volume, Some(53.0));
    }

    #[test]
    fn old_settings_keep_media_keys_and_do_not_register_global_shortcuts() {
        let mut value = serde_json::to_value(Settings::default()).unwrap();
        value.as_object_mut().unwrap().remove("media_controls");
        value.as_object_mut().unwrap().remove("shortcuts");
        let restored: Settings = serde_json::from_value(value).unwrap();
        assert!(restored.media_controls);
        assert_eq!(
            restored.shortcuts,
            [String::new(), String::new(), String::new()]
        );
    }

    #[test]
    fn older_settings_leave_sharing_and_pinning_off() {
        let mut value = serde_json::to_value(Settings::default()).unwrap();
        for key in [
            "discord_presence",
            "discord_application_id",
            "mini_pinned",
            "mini_opacity",
        ] {
            value.as_object_mut().unwrap().remove(key);
        }
        let restored: Settings = serde_json::from_value(value).unwrap();
        assert!(!restored.discord_presence);
        assert_eq!(restored.discord_application_id, discord::APPLICATION_ID);
        assert!(!restored.mini_pinned);
        assert_eq!(restored.mini_opacity, 100);
    }

    #[test]
    fn artwork_row_updates_preserve_model_identity_for_dragging() {
        let rows = Rc::new(VecModel::from(vec![1, 2, 3]));
        let model = ModelRc::from(rows.clone());
        let updated = update_model(model, vec![1, 7, 3]);
        assert!(std::ptr::eq(updated.as_any(), rows.as_any()));
        assert_eq!(rows.row_data(1), Some(7));
        let unchanged = update_model(updated, vec![1, 7, 3]);
        assert!(std::ptr::eq(unchanged.as_any(), rows.as_any()));
        let shorter = update_model(unchanged, vec![9]);
        assert_eq!(shorter.row_count(), 1);
        assert_eq!(shorter.row_data(0), Some(9));
    }

    #[test]
    fn shuffle_completion_and_retry_belong_to_the_requesting_intent() {
        let action = LibraryAction::Shuffle { intent: 4 };
        let retry_intent = action.shuffle_intent();
        assert!(action.shuffle_is_current(4));
        assert_eq!(retry_intent, Some(4));

        // A queue edit can change the intent while leaving the engine generation untouched.
        assert!(!action.shuffle_is_current(5));
        assert_ne!(retry_intent, Some(5));
        assert!(LibraryAction::Replace.shuffle_is_current(5));
    }

    #[test]
    fn obsolete_radio_responses_cannot_change_current_account_state() {
        let action = LibraryAction::Radio {
            seed: "fixture0001".into(),
            generation: 3,
            replace_upcoming: false,
        };
        assert!(action.accepts_response(3, Some("fixture0001"), true));
        assert!(!action.accepts_response(4, Some("fixture0001"), true));
        assert!(!action.accepts_response(3, Some("fixture0002"), true));
        assert!(!action.accepts_response(3, Some("fixture0001"), false));
    }

    #[test]
    fn older_saved_tracks_default_to_manual() {
        let t: Track =
            serde_json::from_str(r#"{"title":"old","artist":"","album":"","source":"local.wav"}"#)
                .unwrap();
        assert!(!t.recommended);
    }

    #[test]
    fn account_gate_is_only_for_youtube_hosts() {
        for source in [
            "https://www.youtube.com/watch?v=fixture0001",
            "https://music.youtube.com/watch?v=fixture0001",
            "https://youtu.be/fixture0001",
        ] {
            assert!(is_youtube_source(source));
        }
        for source in [
            "local.wav",
            "https://youtube.com.example/song",
            "https://example.com/youtube.com",
        ] {
            assert!(!is_youtube_source(source));
        }
    }

    fn track(source: &str) -> Track {
        Track {
            artists: Vec::new(),
            duration_seconds: None,
            artwork_url: None,
            recommended: false,
            title: source.into(),
            artist: String::new(),
            album: String::new(),
            source: source.into(),
        }
    }

    #[test]
    fn a_restored_song_is_prepared_once_after_startup_settles() {
        let start = Instant::now();
        let at = |ms| start + Duration::from_millis(ms);
        let good = || true;
        let settled = || {
            let mut restored = RestoredPreparation::Waiting(None);
            for (ms, wanted) in [(0, None), (999, None), (1000, Some("song"))] {
                let asked = restored.poll(Some("song"), None, true, good, |_| false, at(ms));
                assert_eq!(asked.as_deref(), wanted);
            }
            restored
        };
        // A slow extraction keeps its request, so pressing Play can join it.
        // Once it ends, in a stream or a failure, nothing asks again.
        let mut restored = settled();
        for (still, wanted) in [(true, Some("song")), (false, None), (true, None)] {
            let asked = restored.poll(Some("song"), None, true, good, |_| still, at(90_000));
            assert_eq!(asked.as_deref(), wanted);
        }
        // An account request or minimizing later does not cancel it.
        assert!(settled()
            .poll(Some("song"), None, false, good, |_| true, at(1250))
            .is_some());
        // Playing, clearing or replacing the song, or a likely click, ends it
        // for this launch.
        for (song, guess) in [
            (None, None),
            (Some("other"), None),
            (Some("song"), Some("click")),
        ] {
            let mut restored = settled();
            assert_eq!(
                restored.poll(song, guess, true, good, |_| true, at(1250)),
                None
            );
            assert_eq!(restored, RestoredPreparation::Done);
        }
    }

    #[test]
    fn a_bad_moment_skips_the_restored_song_for_this_launch() {
        let start = Instant::now();
        let mut restored = RestoredPreparation::Waiting(None);
        for (ms, good) in [(0, true), (1000, false), (9000, true)] {
            let now = start + Duration::from_millis(ms);
            let asked = restored.poll(Some("song"), None, true, || good, |_| true, now);
            assert_eq!(asked, None);
            assert_eq!(restored == RestoredPreparation::Done, ms >= 1000);
        }
    }

    #[test]
    fn only_a_youtube_song_and_a_verified_account_are_prepared_at_launch() {
        let (signed_in, verified) = (true, true);
        assert!(restored_account_ready(false, false, false, false));
        assert!(restored_account_ready(signed_in, verified, false, false));
        assert!(!restored_account_ready(signed_in, false, false, false));
        assert!(!restored_account_ready(signed_in, verified, true, false));
        assert!(!restored_account_ready(signed_in, verified, false, true));
        assert!(!restored_account_ready(false, false, false, true));

        let youtube = "https://www.youtube.com/watch?v=aqz-KE-bpKQ";
        let mut queue = Queue {
            tracks: vec![track("C:/Music/local.flac"), track(youtube)],
            current: Some(1),
        };
        assert_eq!(restored_source(&queue), Some(youtube));
        for current in [Some(0), Some(2), None] {
            queue.current = current;
            assert_eq!(restored_source(&queue), None);
        }
    }

    #[test]
    fn a_restored_song_waits_for_a_stable_choice_and_a_quiet_moment() {
        let start = Instant::now();
        let at = |ms| start + Duration::from_millis(ms);
        let mut restored = RestoredPreparation::Waiting(None);
        let mut poll =
            |song, guess, quiet, ms| restored.poll(song, guess, quiet, || true, |_| true, at(ms));
        assert_eq!(poll(Some("first"), None, true, 0), None);
        // Each interruption starts the wait again.
        assert_eq!(poll(Some("second"), None, true, 900), None);
        assert_eq!(poll(Some("second"), Some("click"), true, 1900), None);
        assert_eq!(poll(Some("second"), None, false, 2900), None);
        assert_eq!(poll(None, None, true, 3900), None);
        assert_eq!(poll(Some("second"), None, true, 4900), None);
        assert_eq!(
            poll(Some("second"), None, true, 5900).as_deref(),
            Some("second")
        );
    }

    #[test]
    fn only_an_unavailable_song_is_passed_over_and_only_a_few_in_a_row() {
        use tide_core::SourceFailure::*;
        let failed = |failure| tide_core::PlaybackSnapshot {
            error: Some("failed".into()),
            source_failure: failure,
            paused: false,
            ..Default::default()
        };
        let gone = failed(Some(Unavailable));
        assert_eq!(after_unavailable(&gone, 0, Some(1), Some(2)), Some(2));
        assert_eq!(after_unavailable(&gone, 2, Some(1), Some(2)), Some(2));
        assert_eq!(
            after_unavailable(&gone, MAX_UNAVAILABLE_SKIPS, Some(1), Some(2)),
            None
        );
        // The end of the queue, and a lone song on repeat.
        assert_eq!(after_unavailable(&gone, 0, Some(1), None), None);
        assert_eq!(after_unavailable(&gone, 0, Some(1), Some(1)), None);
        // Signing in, updating or waiting may fix these.
        for failure in [None, Some(SignInRequired), Some(NoStream), Some(Other)] {
            assert_eq!(
                after_unavailable(&failed(failure), 0, Some(1), Some(2)),
                None
            );
        }
        let paused = tide_core::PlaybackSnapshot {
            paused: true,
            ..failed(Some(Unavailable))
        };
        assert_eq!(after_unavailable(&paused, 0, Some(1), Some(2)), None);
        let output = tide_core::PlaybackSnapshot {
            output_unavailable: true,
            ..failed(Some(Unavailable))
        };
        assert_eq!(after_unavailable(&output, 0, Some(1), Some(2)), None);
    }
    #[test]
    fn preparation_survives_eof_until_queue_handoff_but_not_stop_or_failure() {
        let mut p = tide_core::PlaybackSnapshot {
            generation: 7,
            ended: true,
            ..Default::default()
        };
        assert!(preparation_eligible(true, 7, &p));
        assert!(!preparation_eligible(false, 7, &p));
        assert!(!preparation_eligible(true, 8, &p));
        p.error = Some("failure".into());
        assert!(!preparation_eligible(true, 7, &p));
        p.error = None;
        p.loading = true;
        assert!(!preparation_eligible(true, 7, &p));
    }

    #[test]
    fn playback_bookmark_restores_only_for_the_selected_source() {
        let queue = Queue {
            tracks: vec![track("first"), track("second")],
            current: Some(1),
        };
        let settings = restore_settings(serde_json::json!({
            "queue": queue, "playback_bookmark": {"source": "second", "seconds": 42.5}
        }));
        assert_eq!(saved_position(&settings), Some(42.5));
        for bookmark in [
            serde_json::json!({"source": "first", "seconds": 42.5}),
            serde_json::json!({"source": "second", "seconds": -1}),
            serde_json::json!({"source": "second", "seconds": 1e100}),
        ] {
            let settings = restore_settings(serde_json::json!({
                "queue": queue, "playback_bookmark": bookmark
            }));
            assert!(settings.playback_bookmark.is_none());
        }
    }

    #[test]
    fn playback_checkpoint_ignores_loading_and_unchanged_positions_and_clears_on_end() {
        let mut settings = Settings::default();
        settings.queue.tracks.push(track("first"));
        settings.queue.current = Some(0);
        let mut snapshot = tide_core::PlaybackSnapshot {
            position: 42.5,
            duration: 180.0,
            loading: true,
            ..Default::default()
        };
        assert!(!update_bookmark(&mut settings, &snapshot));
        snapshot.loading = false;
        assert!(update_bookmark(&mut settings, &snapshot));
        assert_eq!(saved_position(&settings), Some(42.5));
        assert!(!update_bookmark(&mut settings, &snapshot));
        snapshot.ended = true;
        assert!(update_bookmark(&mut settings, &snapshot));
        assert_eq!(saved_position(&settings), None);
    }

    #[test]
    fn playback_bookmark_can_be_edited_before_starting() {
        let mut settings = Settings::default();
        let mut selected = track("first");
        selected.duration_seconds = Some(180);
        settings.queue.tracks.push(selected);
        settings.queue.current = Some(0);
        assert_eq!(seek_before_playback(&mut settings, 42.0), Some(42.0));
        assert_eq!(saved_position(&settings), Some(42.0));
        assert_eq!(seek_before_playback(&mut settings, f64::NAN), None);
        assert_eq!(saved_position(&settings), Some(42.0));
        assert_eq!(seek_before_playback(&mut settings, 250.0), Some(179.0));
        assert_eq!(saved_position(&settings), Some(179.0));
        assert_eq!(seek_before_playback(&mut settings, 0.0), Some(0.0));
        assert_eq!(saved_position(&settings), None);
    }

    #[test]
    fn content_retries_preserve_playlist_identity_without_repeating_account_actions() {
        use tide_provider::Request;
        for request in [
            Request::Library,
            Request::LibraryStart,
            Request::Home,
            Request::Liked { page: 0 },
            Request::Supermix,
            Request::Playlist {
                page: 0,
                id: "fixture-playlist".into(),
            },
        ] {
            assert_eq!(
                serde_json::to_value(content_retry_request(&request).unwrap()).unwrap(),
                serde_json::to_value(request).unwrap()
            );
        }
        for request in [
            Request::Connect {
                database: Some("fixture.sqlite".into()),
                index: 1,
            },
            Request::SwitchAccount { index: 1 },
            Request::Radio {
                video_id: "fixture0001".into(),
            },
        ] {
            assert!(content_retry_request(&request).is_none());
        }
    }

    #[test]
    fn prepare_follows_queue_order_and_wraps_only_with_repeat() {
        let mut queue = Queue {
            tracks: vec![track("current"), track("next"), track("last")],
            current: Some(0),
        };
        assert_eq!(next_playable(&queue, false, |_| false), Some(1));
        assert_eq!(
            next_playable(&queue, false, |t| t.source == "next"),
            Some(2)
        );
        queue.current = Some(2);
        assert_eq!(next_playable(&queue, false, |_| false), None);
        assert_eq!(next_playable(&queue, true, |_| false), Some(0));
        assert_eq!(next_playable(&queue, true, |_| true), None);
        queue.current = None;
        assert_eq!(next_playable(&queue, false, |_| false), Some(0));
    }

    #[test]
    fn deleting_upcoming_tracks_reopens_successful_radio_without_unbounding_failures() {
        let mut queue = Queue {
            tracks: vec![track("current"), track("next")],
            current: Some(0),
        };
        let mut requests = radio::RadioRequests::default();
        let now = Instant::now();
        requests.started(7);
        requests.succeeded();
        assert!(!requests.ready(7, now));
        queue.remove(1).unwrap();
        assert_eq!(next_playable(&queue, false, |_| false), None);
        requests.queue_depleted(7);
        assert!(requests.ready(7, now));
        requests.started(7);
        assert!(!requests.ready(7, now));
        for attempt in 1..=3 {
            if attempt > 1 {
                requests.started(7);
            }
            requests.failed(now);
        }
        requests.queue_depleted(7);
        assert!(!requests.ready(7, now + Duration::from_secs(3600)));
    }

    #[test]
    fn failed_load_preserves_generation_and_active_playback() {
        let mut generation = 7;
        let mut active = true;
        let result = submit_load(&mut generation, &mut active, |next| {
            assert_eq!(next, 8);
            Err("rejected".into())
        });
        assert_eq!(result.unwrap_err(), "rejected");
        assert_eq!(generation, 7);
        assert!(active);
    }

    #[test]
    fn restarting_stopped_or_ended_playback_increases_generation() {
        let mut generation = 4;
        let mut active = false;
        submit_load(&mut generation, &mut active, |next| {
            assert_eq!(next, 5);
            Ok(())
        })
        .unwrap();
        assert!(active);
        active = false;
        submit_load(&mut generation, &mut active, |next| {
            assert_eq!(next, 6);
            Ok(())
        })
        .unwrap();
        assert_eq!(generation, 6);
        assert!(active);
    }

    #[test]
    fn generation_overflow_does_not_submit_a_load() {
        let mut generation = u64::MAX;
        let mut active = false;
        assert!(submit_load(&mut generation, &mut active, |_| panic!("must not submit")).is_err());
        assert_eq!(generation, u64::MAX);
        assert!(!active);
    }

    #[test]
    fn sanitized_queue_uses_successor_then_predecessor_without_accepting_unsafe_sources() {
        for (sources, current, expected) in [
            (
                vec![
                    "https://example.com/a",
                    "ftp://example.com/b",
                    "https://example.com/c",
                ],
                Some(1),
                Some(1),
            ),
            (
                vec!["https://example.com/a", "ftp://example.com/b"],
                Some(1),
                Some(0),
            ),
            (vec!["https://example.com/a"], Some(usize::MAX), Some(0)),
            (
                vec![
                    "",
                    "ftp://example.com/b",
                    "https://user:secret@example.com/c",
                ],
                Some(1),
                None,
            ),
            (vec!["https://example.com/a"], None, None),
        ] {
            let mut queue = Queue {
                tracks: sources.into_iter().map(track).collect(),
                current,
            };
            sanitize_queue(&mut queue);
            assert_eq!(queue.current, expected);
            assert!(queue
                .tracks
                .iter()
                .all(|track| tide_playback::validate_playback_source(&track.source).is_ok()));
        }
    }
    #[test]
    fn saved_urls_are_sanitized_and_selection_is_remapped() {
        let mut queue = Queue {
            tracks: vec![
                track("https://user:secret@example.com/song"),
                track("C:\\unavailable\\track.wav"),
                track("https://example.com/song"),
                track("ftp://example.com/song"),
            ],
            current: Some(2),
        };
        assert!(sanitize_queue(&mut queue));
        assert_eq!(queue.tracks.len(), 2);
        assert_eq!(queue.current, Some(1));
        assert_eq!(queue.tracks[0].source, "C:\\unavailable\\track.wav");
        assert!(!sanitize_queue(&mut queue));
        queue.tracks[1].source = "https://user:secret@example.com/song".into();
        assert!(sanitize_queue(&mut queue));
        assert_eq!(queue.current, Some(0));
    }
}
