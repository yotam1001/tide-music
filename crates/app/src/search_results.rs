//! Typed, bounded search; results never replace the queue until explicitly selected.
use super::*;
use std::collections::VecDeque;
use tide_provider::{Card, Request, Response, SearchKind};

const SEARCH_CACHE_CAPACITY: usize = 16;
const SEARCH_CACHE_TTL: Duration = Duration::from_secs(180);
const SUGGESTION_CACHE_CAPACITY: usize = 32;
const SUGGESTION_CACHE_TTL: Duration = Duration::from_secs(180);

#[derive(Clone)]
pub(super) enum Results {
    Songs(Vec<Track>),
    Collections(Vec<Card>),
}

/// Results with the token that fetches the page after them.
#[derive(Clone)]
pub(super) struct Page {
    pub(super) results: Results,
    pub(super) next: Option<String>,
}

/// "Show more" keeps a list bounded, however far YouTube Music could go on.
const MAX_RESULTS: usize = 200;

/// What the row under the results offers (`search-more` in `main.slint`).
pub(super) mod more {
    pub(crate) const NONE: i32 = 0;
    pub(crate) const READY: i32 = 1;
    pub(crate) const LOADING: i32 = 2;
    pub(crate) const FAILED: i32 = 3;
}

/// Adds the results of a later page that are not listed yet.
fn append<T>(shown: &mut Vec<T>, page: Vec<T>, id: impl Fn(&T) -> &str) {
    for item in page {
        if shown.len() >= MAX_RESULTS {
            break;
        }
        if !shown.iter().any(|known| id(known) == id(&item)) {
            shown.push(item);
        }
    }
}

type SearchCacheKey = (Option<tide_provider::SavedConnection>, String, SearchKind);
type SearchCacheEntry = (SearchCacheKey, Page, Instant);

type SuggestionCacheEntry = (
    tide_provider::SavedConnection,
    String,
    Vec<slint::SharedString>,
    Instant,
);

thread_local! {
    static SEARCH_CACHE: RefCell<VecDeque<SearchCacheEntry>> = const { RefCell::new(VecDeque::new()) };
    static SUGGESTION_CACHE: RefCell<VecDeque<SuggestionCacheEntry>> = const { RefCell::new(VecDeque::new()) };
    /// What the text suggestions on screen were fetched for.
    static SUGGESTIONS_FOR: RefCell<String> = const { RefCell::new(String::new()) };
}

fn cache_store(
    connection: Option<tide_provider::SavedConnection>,
    query: &str,
    index: i32,
    page: Page,
) {
    let Some(kind) = kind(index) else {
        return;
    };
    let key = (connection, query.to_owned(), kind);
    SEARCH_CACHE.with(|cache| {
        let mut cache = cache.borrow_mut();
        cache.retain(|(k, _, _)| k != &key);
        if cache.len() >= SEARCH_CACHE_CAPACITY {
            cache.pop_front();
        }
        cache.push_back((key, page, Instant::now()));
    });
}

fn cache_lookup(
    connection: &Option<tide_provider::SavedConnection>,
    query: &str,
    kind: SearchKind,
) -> Option<Page> {
    SEARCH_CACHE.with(|cache| {
        let mut cache = cache.borrow_mut();
        let pos = cache
            .iter()
            .position(|((c, q, k), _, _)| c == connection && q == query && *k == kind)?;
        let entry = cache.remove(pos)?;
        if entry.2.elapsed() < SEARCH_CACHE_TTL {
            let result = entry.1.clone();
            cache.push_back(entry);
            Some(result)
        } else {
            None
        }
    })
}
pub(super) enum Failure {
    Session,
    Message(String),
}
pub(super) type Sender = mpsc::SyncSender<(u64, Result<Page, Failure>)>;

/// Search opens on All, like other players; the chip index of YouTube
/// Music's unfiltered mix.
pub(super) const ALL: i32 = 4;
fn kind(index: i32) -> Option<SearchKind> {
    match index {
        0 => Some(SearchKind::Songs),
        1 => Some(SearchKind::Albums),
        2 => Some(SearchKind::Artists),
        3 => Some(SearchKind::Playlists),
        ALL => Some(SearchKind::All),
        5 => Some(SearchKind::Videos),
        _ => None,
    }
}
fn accepts(kind: SearchKind, card: &Card) -> bool {
    matches!(
        (kind, card_navigation::action(card)),
        (
            SearchKind::Songs | SearchKind::Videos,
            Some(card_navigation::Action::Song)
        ) | (SearchKind::Albums, Some(card_navigation::Action::Album))
            | (SearchKind::Artists, Some(card_navigation::Action::Artist))
            | (
                SearchKind::Playlists,
                Some(card_navigation::Action::Playlist)
            )
            | (
                SearchKind::All,
                Some(
                    card_navigation::Action::Song
                        | card_navigation::Action::Album
                        | card_navigation::Action::Artist
                        | card_navigation::Action::Playlist
                )
            )
    )
}
fn fetch(
    query: String,
    kind: SearchKind,
    continuation: Option<String>,
    provider: Option<tide_provider::Provider>,
    cancel: Arc<AtomicBool>,
) -> Result<Page, Failure> {
    let Some(provider) = provider else {
        return if kind == SearchKind::Songs {
            search(query, cancel)
                .map(|tracks| Page {
                    results: Results::Songs(tracks),
                    next: None,
                })
                .map_err(Failure::Message)
        } else {
            Err(Failure::Message(
                "Connect your YouTube Music account to search albums, artists, playlists and videos."
                    .into(),
            ))
        };
    };
    let request = Request::Search {
        query,
        kind,
        continuation,
    };
    match provider.execute(request, cancel) {
        Ok(Response::Search {
            kind: returned,
            cards,
            continuation: next,
        }) if returned == kind => {
            let cards: Vec<_> = cards
                .into_iter()
                .take(40)
                .filter(|card| accepts(kind, card))
                .collect();
            let results = if kind == SearchKind::Songs {
                Results::Songs(cards.iter().map(recommendation_track).collect())
            } else {
                Results::Collections(cards)
            };
            Ok(Page { results, next })
        }
        Ok(Response::Error { code }) if code == "session" => Err(Failure::Session),
        _ => Err(Failure::Message(
            "YouTube Music search could not finish. Retry in a moment.".into(),
        )),
    }
}
pub(super) fn start(s: &mut State, ui: &AppWindow, tx: &Sender, query: String, index: i32) {
    // All needs the account's search; without it, fall back to songs.
    let index = if index == ALL
        && !(s.provider.is_some() && s.account_verified && s.pending_saved_connection.is_none())
    {
        0
    } else {
        index
    };
    let Some(kind) = kind(index) else {
        return;
    };
    if !ui.get_account_connected() {
        return;
    }
    ui.set_forward_collection(false);
    ui.set_search_retryable(false);
    if query.trim().is_empty() || query.len() > 512 || query.chars().any(char::is_control) {
        ui.set_search_open(true);
        ui.set_detail_open(false);
        ui.set_search_note("Enter a shorter song, album, artist or playlist name.".into());
        return;
    }
    // Cancel any in-flight search so switching filter chips or refining a query
    // responds immediately instead of dropping the user's click.
    s.search_cancel.store(true, Ordering::Release);
    s.search_worker = None;
    s.search_generation += 1;
    let generation = s.search_generation;
    let same_search = s.search_query == query && ui.get_search_kind() == index;
    s.search_query = query.clone();
    s.search_next = None;
    ui.set_search_more(more::NONE);
    if let Some(cached) = cache_lookup(&s.saved_connection, &query, kind) {
        s.search_tracks.clear();
        s.search_cards.clear();
        ui.set_search_artwork_y(0.0);
        ui.set_search_kind(index);
        ui.set_search_open(true);
        ui.set_detail_open(false);
        ui.set_search_busy(false);
        offer_more(s, ui, cached.next);
        match cached.results {
            Results::Songs(tracks) => {
                ui.set_search_note(
                    if tracks.is_empty() {
                        "No songs found."
                    } else {
                        ""
                    }
                    .into(),
                );
                s.search_tracks = tracks;
            }
            Results::Collections(cards) => {
                ui.set_search_note(
                    if cards.is_empty() {
                        "No matches found."
                    } else {
                        ""
                    }
                    .into(),
                );
                s.search_cards = cards;
            }
        }
        refresh_content_models(s, ui);
        return;
    }
    if !same_search {
        s.search_tracks.clear();
        s.search_cards.clear();
        ui.set_search_artwork_y(0.0);
    }
    let cancel = Arc::new(AtomicBool::new(false));
    s.search_cancel = cancel.clone();
    let provider = s
        .provider
        .clone()
        .filter(|_| s.account_verified && s.pending_saved_connection.is_none());
    ui.set_search_kind(index);
    ui.set_search_open(true);
    ui.set_detail_open(false);
    ui.set_search_busy(true);
    ui.set_search_note("".into());
    refresh_content_models(s, ui);
    let tx = tx.clone();
    s.search_worker = Some(std::thread::spawn(move || {
        let _ = tx.try_send((generation, fetch(query, kind, None, provider, cancel)));
    }));
}
fn offer_more(s: &mut State, ui: &AppWindow, next: Option<String>) {
    ui.set_search_more(if next.is_some() {
        more::READY
    } else {
        more::NONE
    });
    s.search_next = next;
}
/// Fetches the page after the results on screen; they stay as they are.
fn show_more(s: &mut State, ui: &AppWindow, tx: &Sender) {
    let (Some(kind), Some(next)) = (kind(ui.get_search_kind()), s.search_next.clone()) else {
        return;
    };
    if ui.get_search_busy() || ui.get_search_more() == more::LOADING {
        return;
    }
    let Some(provider) = s
        .provider
        .clone()
        .filter(|_| s.account_verified && s.pending_saved_connection.is_none())
    else {
        ui.set_search_more(more::FAILED);
        return;
    };
    s.search_generation += 1;
    let generation = s.search_generation;
    let cancel = Arc::new(AtomicBool::new(false));
    s.search_cancel = cancel.clone();
    ui.set_search_more(more::LOADING);
    let query = s.search_query.clone();
    let tx = tx.clone();
    s.search_worker = Some(std::thread::spawn(move || {
        let result = fetch(query, kind, Some(next), Some(provider), cancel);
        let _ = tx.try_send((generation, result));
    }));
}
/// Shows a finished page: a new search replaces the results, and a page asked
/// for with "Show more" goes under them without moving them.
pub(super) fn finish(s: &mut State, ui: &AppWindow, page: Page) {
    let adding = ui.get_search_more() == more::LOADING;
    let Page { results, next } = page;
    let (results, count) = match results {
        Results::Songs(tracks) => {
            if adding {
                append(&mut s.search_tracks, tracks, |track| &track.source);
            } else {
                s.search_tracks = tracks;
            }
            let count = s.search_tracks.len();
            ui.set_status_text(format!("{count} results").into());
            (Results::Songs(s.search_tracks.clone()), count)
        }
        Results::Collections(cards) => {
            if adding {
                append(&mut s.search_cards, cards, |card| &card.id);
            } else {
                s.search_cards = cards;
            }
            let count = s.search_cards.len();
            (Results::Collections(s.search_cards.clone()), count)
        }
    };
    let next = next.filter(|_| count > 0 && count < MAX_RESULTS);
    offer_more(s, ui, next.clone());
    cache_store(
        s.saved_connection.clone(),
        &s.search_query,
        ui.get_search_kind(),
        Page { results, next },
    );
    ui.set_search_busy(false);
    refresh_content_models(s, ui);
}
/// The song on card `index` of the All view, for its menu and artist link.
pub(super) fn song(s: &State, index: usize) -> Option<Track> {
    s.search_cards
        .get(index)
        .filter(|card| card.kind == "song")
        .map(recommendation_track)
}
pub(super) fn invalidate(s: &mut State, ui: &AppWindow) {
    SEARCH_CACHE.with(|c| c.borrow_mut().clear());
    SUGGESTION_CACHE.with(|c| c.borrow_mut().clear());
    s.search_cancel.store(true, Ordering::Release);
    s.search_generation += 1;
    s.search_worker = None;
    s.search_tracks.clear();
    s.search_cards.clear();
    s.search_query.clear();
    s.search_next = None;
    ui.set_search_more(more::NONE);
    ui.set_search_retryable(false);
    ui.set_search_busy(false);
    ui.set_search_note("".into());
    ui.set_search_rows(ModelRc::new(VecModel::default()));
    ui.set_search_cards(ModelRc::new(VecModel::default()));
}
pub(super) fn refresh(s: &State, ui: &AppWindow) {
    if !ui.get_search_open() || ui.get_detail_open() {
        return;
    }
    let mut cache = s.artwork.borrow_mut();
    // The All view starts each section with a header; other kinds have none.
    let sectioned = ui.get_search_kind() == ALL;
    let hero_offset = usize::from(ui.get_search_all_hero_visible());
    let headers: Vec<bool> = s
        .search_cards
        .iter()
        .enumerate()
        .map(|(index, card)| {
            sectioned
                && !card.shelf.is_empty()
                && (index == 0
                    || index == hero_offset
                    || s.search_cards[index - 1].shelf != card.shelf)
        })
        .collect();
    let row_height = ui.global::<LayoutMetrics>().get_browse_row_height();
    let header_height = ui.global::<LayoutMetrics>().get_search_section_height();
    let visible = artwork_view::visible_range(
        ui.get_search_artwork_y() + ui.get_search_artwork_lead(),
        ui.get_search_artwork_height(),
        headers
            .iter()
            .skip(hero_offset)
            .map(|&header| row_height + if header { header_height } else { 0.0 }),
    );
    let rows = s
        .search_cards
        .iter()
        .enumerate()
        .map(|(index, card)| RecommendationRow {
            id: card.id.clone().into(),
            title: card.title.clone().into(),
            subtitle: card.subtitle.clone().into(),
            kind: card.kind.clone().into(),
            shelf: if headers[index] {
                card.shelf.clone().into()
            } else {
                "".into()
            },
            cover_variant: artwork::fallback_variant(&card.id),
            artwork: card
                .artwork_url
                .as_deref()
                .filter(|_| {
                    ui.get_search_open()
                        && !ui.get_detail_open()
                        && (index < hero_offset
                            || index
                                .checked_sub(hero_offset)
                                .is_some_and(|row| visible.contains(&row)))
                })
                .map(|url| {
                    if index < hero_offset {
                        cache.get_or_request_hero(url)
                    } else {
                        cache.get_or_request_row(url)
                    }
                })
                .unwrap_or_default(),
        })
        .collect();
    ui.set_search_cards(update_model(ui.get_search_cards(), rows));
}
struct SuggestionState {
    generation: u64,
    cancel: Arc<AtomicBool>,
}

impl Default for SuggestionState {
    fn default() -> Self {
        Self {
            generation: 0,
            cancel: Arc::new(AtomicBool::new(false)),
        }
    }
}

/// Shows text suggestions fetched for `query`; an empty list hides them.
fn show_suggestions(ui: &AppWindow, query: &str, items: Vec<slint::SharedString>) {
    SUGGESTIONS_FOR.with(|shown| *shown.borrow_mut() = query.to_owned());
    ui.set_search_suggestions(ModelRc::new(VecModel::from(items)));
}

/// Suggestions stay up while the next ones load, as long as the text only grew
/// or shrank. Emptying the list on every letter made it collapse and reopen.
fn still_related(shown_for: &str, query: &str) -> bool {
    let (shown_for, query) = (shown_for.to_lowercase(), query.to_lowercase());
    !shown_for.is_empty() && (query.starts_with(&shown_for) || shown_for.starts_with(&query))
}

fn wire_suggestions(ui: &AppWindow, state: Rc<RefCell<State>>) {
    let timer = Rc::new(slint::Timer::default());
    let suggest_state = Rc::new(RefCell::new(SuggestionState::default()));
    let weak = ui.as_weak();
    ui.on_suggest_search(move |input| {
        let Some(ui) = weak.upgrade() else {
            return;
        };
        // Cancel any stale in-flight suggestion request immediately.
        {
            let mut st = suggest_state.borrow_mut();
            st.cancel.store(true, Ordering::Release);
            st.generation = st.generation.wrapping_add(1);
        }
        timer.stop();
        if !input.trim().is_empty() && state.borrow().account_verified {
            tide_provider::prewarm();
        }
        // Songs already played from search show at once, without a network round trip.
        ui.set_suggested_picks(ModelRc::new(VecModel::from(
            super::matching_picks(&state.borrow().settings, &input)
                .into_iter()
                .map(|index| index as i32)
                .collect::<Vec<_>>(),
        )));
        let query = input.trim().to_owned();
        let eligible = (2..=120).contains(&query.chars().count())
            && !query.contains(['/', '\\', ':'])
            && !query.chars().any(char::is_control)
            && !Path::new(&query).is_file();
        if !eligible {
            show_suggestions(&ui, "", Vec::new());
            return;
        }
        // Serve cached suggestions instantaneously on backspace/retype.
        {
            let s = state.borrow();
            if s.account_verified {
                if let Some(conn) = s.saved_connection.as_ref() {
                    let cached = SUGGESTION_CACHE.with(|cache| {
                        let mut cache = cache.borrow_mut();
                        let pos = cache
                            .iter()
                            .position(|(c, q, _, _)| c == conn && q == &query)?;
                        let entry = cache.remove(pos)?;
                        if entry.3.elapsed() < SUGGESTION_CACHE_TTL {
                            let items = entry.2.clone();
                            cache.push_back(entry);
                            Some(items)
                        } else {
                            None
                        }
                    });
                    if let Some(items) = cached {
                        show_suggestions(&ui, &query, items);
                        return;
                    }
                }
            }
        }
        let related = SUGGESTIONS_FOR.with(|shown| still_related(&shown.borrow(), &query));
        if !related || !state.borrow().account_verified {
            show_suggestions(&ui, "", Vec::new());
        }
        let generation = suggest_state.borrow().generation;
        let weak = weak.clone();
        let state = state.clone();
        let suggest_state = suggest_state.clone();
        timer.start(
            slint::TimerMode::SingleShot,
            Duration::from_millis(220),
            move || {
                let Some(ui) = weak.upgrade() else {
                    return;
                };
                let (provider, connection) = {
                    let state = state.borrow();
                    let show = ui.get_suggestions_open()
                        && state.account_verified
                        && ui.get_source_input().trim() == query
                        && !ui.get_account_open()
                        && !ui.get_settings_open()
                        && !ui.get_collapsed()
                        && !ui.get_lyrics_open()
                        && !ui.get_jam_open();
                    if !show {
                        show_suggestions(&ui, "", Vec::new());
                        return;
                    }
                    let (Some(provider), Some(connection)) =
                        (state.provider.clone(), state.saved_connection.clone())
                    else {
                        show_suggestions(&ui, "", Vec::new());
                        return;
                    };
                    (provider, connection)
                };
                let cancel = Arc::new(AtomicBool::new(false));
                {
                    let mut st = suggest_state.borrow_mut();
                    if st.generation != generation {
                        return;
                    }
                    st.cancel = cancel.clone();
                }
                let request = Request::Suggestions {
                    query: query.clone(),
                };
                let ui_weak = weak.clone();
                let query_for_ui = query.clone();
                let conn_for_ui = connection.clone();
                let cancel_for_ui = cancel.clone();
                let _ = std::thread::Builder::new()
                    .name("tide-suggestions".into())
                    .spawn(move || {
                        let result = provider.execute(request, cancel).ok();
                        if cancel_for_ui.load(Ordering::Acquire) {
                            return;
                        }
                        // A failed lookup ends the wait too: the list must not
                        // keep suggestions for an earlier text.
                        let (items, failed) = match result {
                            Some(Response::Suggestions { items }) => (items, false),
                            _ => (Vec::new(), true),
                        };
                        let filtered: Vec<String> = items
                            .into_iter()
                            .take(5)
                            .filter(|value| {
                                !value.is_empty()
                                    && value.len() <= 480
                                    && !value.contains(['/', '\\', ':'])
                                    && !value.chars().any(char::is_control)
                            })
                            .collect();
                        let _ = slint::invoke_from_event_loop(move || {
                            let shared: Vec<slint::SharedString> = filtered
                                .into_iter()
                                .map(slint::SharedString::from)
                                .collect();
                            if !failed {
                                SUGGESTION_CACHE.with(|cache| {
                                    let mut cache = cache.borrow_mut();
                                    cache.retain(|(c, q, _, _)| {
                                        !(c == &conn_for_ui && q == &query_for_ui)
                                    });
                                    if cache.len() >= SUGGESTION_CACHE_CAPACITY {
                                        cache.pop_front();
                                    }
                                    cache.push_back((
                                        conn_for_ui,
                                        query_for_ui.clone(),
                                        shared.clone(),
                                        Instant::now(),
                                    ));
                                });
                            }
                            let Some(ui) = ui_weak.upgrade() else {
                                return;
                            };
                            if cancel_for_ui.load(Ordering::Acquire) {
                                return;
                            }
                            let show = ui.get_suggestions_open()
                                && ui.get_source_input().trim() == query_for_ui
                                && !ui.get_account_open()
                                && !ui.get_settings_open()
                                && !ui.get_collapsed()
                                && !ui.get_lyrics_open()
                                && !ui.get_jam_open();
                            if show {
                                show_suggestions(&ui, &query_for_ui, shared);
                            }
                        });
                    });
            },
        );
    });
}

pub(super) fn wire(
    ui: &AppWindow,
    state: Rc<RefCell<State>>,
    tx: Sender,
    library_tx: mpsc::SyncSender<LibraryResult>,
) {
    wire_suggestions(ui, state.clone());
    let weak = ui.as_weak();
    let search_state = state.clone();
    let search_tx = tx.clone();
    ui.on_choose_suggestion(move |suggestion| {
        if let Some(ui) = weak.upgrade() {
            start(
                &mut search_state.borrow_mut(),
                &ui,
                &search_tx,
                suggestion.to_string(),
                ui.get_search_kind(),
            );
        }
    });
    let weak = ui.as_weak();
    let more_state = state.clone();
    let more_tx = tx.clone();
    ui.on_show_more_results(move || {
        if let Some(ui) = weak.upgrade() {
            show_more(&mut more_state.borrow_mut(), &ui, &more_tx);
        }
    });
    let weak = ui.as_weak();
    let s = state.clone();
    ui.on_select_search_kind(move |index| {
        if let Some(ui) = weak.upgrade() {
            let mut s = s.borrow_mut();
            let query = s.search_query.clone();
            start(&mut s, &ui, &tx, query, index);
        }
    });
    let weak = ui.as_weak();
    ui.on_select_search_card(move |index| {
        if let Some(ui) = weak.upgrade() {
            let mut s = state.borrow_mut();
            if let Some(card) = usize::try_from(index)
                .ok()
                .and_then(|index| s.search_cards.get(index))
                .cloned()
            {
                open_provider_card(&mut s, &ui, &library_tx, card);
            }
        }
    });
}
#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn suggestions_stay_while_the_same_text_grows_or_shrinks() {
        assert!(still_related("night", "night d"));
        assert!(still_related("Night d", "nigh"));
        assert!(!still_related("night", "day"));
        assert!(!still_related("", "night"));
    }
    #[test]
    fn a_later_page_keeps_shown_results_in_place_and_skips_repeats() {
        let mut shown = vec!["a".to_string(), "b".into()];
        append(&mut shown, vec!["b".into(), "c".into(), "c".into()], |id| {
            id
        });
        assert_eq!(shown, ["a", "b", "c"]);
        let page = (0..MAX_RESULTS).map(|id| id.to_string()).collect();
        append(&mut shown, page, |id| id);
        assert_eq!(shown.len(), MAX_RESULTS);
        assert_eq!(shown[..3], ["a", "b", "c"]);
    }
    #[test]
    fn search_filters_do_not_accept_wrong_or_unplayable_identities() {
        let mut card = Card {
            id: "UC1234567890123456789012".into(),
            title: "Band".into(),
            kind: "artist".into(),
            subtitle: String::new(),
            shelf: String::new(),
            artists: Vec::new(),
            featured_artwork_url: None,
            artwork_url: None,
            duration_seconds: None,
        };
        assert!(accepts(SearchKind::Artists, &card));
        assert!(!accepts(SearchKind::Songs, &card));
        card.id = "https://example.test".into();
        assert!(!accepts(SearchKind::Artists, &card));
        assert!(kind(-1).is_none());
        assert!(kind(6).is_none());
        assert!(accepts(
            SearchKind::All,
            &Card {
                id: "UC1234567890123456789012".into(),
                ..card.clone()
            }
        ));
    }
}
