//! One bounded read-only Library section, separate from personalized Home.
use super::*;
use std::collections::{HashMap, VecDeque};
use tide_provider::{BrowseSection, Card, Request};

const CACHE_TTL: Duration = Duration::from_secs(180);
const MAX_MOOD_CACHE: usize = 8;

#[derive(Default)]
pub(super) struct Browse {
    pub section: Option<BrowseSection>,
    pub cards: Vec<Card>,
    categories: Vec<tide_provider::ExploreCategory>,
    category: Option<usize>,
    /// A mood or genre chosen from Home or Search, opened once Explore's
    /// categories arrive.
    pending_mood: Option<String>,
    /// Bounded session-only caches cleared on disconnect/account change so
    /// switching between Library tabs & Explore categories is instant.
    section_cache: HashMap<BrowseSection, (Vec<Card>, bool, Instant)>,
    mood_cache: VecDeque<(String, Vec<Card>, bool, Instant)>,
}
pub(super) fn reset(s: &mut State, u: &AppWindow) {
    s.library_browse = Browse::default();
    u.set_library_section(0);
    u.set_library_note("".into());
    u.set_library_cards(ModelRc::new(VecModel::default()));
    u.set_explore_categories(ModelRc::new(VecModel::default()));
    u.set_explore_category(0);
}
fn request(section: BrowseSection) -> Request {
    match section {
        BrowseSection::Albums => Request::LibraryAlbums,
        BrowseSection::Artists => Request::LibraryArtists,
        BrowseSection::History => Request::History,
        BrowseSection::Explore => Request::Explore,
    }
}
pub(super) fn refresh(s: &mut State, u: &AppWindow, tx: &mpsc::SyncSender<LibraryResult>) {
    let request = s
        .library_browse
        .section
        .map(request)
        .unwrap_or_else(|| library_start::request(s));
    let request = if s.library_browse.section == Some(BrowseSection::Explore) {
        s.library_browse
            .category
            .and_then(|index| s.library_browse.categories.get(index))
            .map(|category| Request::Mood {
                params: category.params.clone(),
            })
            .unwrap_or(request)
    } else {
        request
    };
    request_library(s, u, tx, request);
}
pub(super) fn choose(
    s: &mut State,
    u: &AppWindow,
    tx: &mpsc::SyncSender<LibraryResult>,
    index: i32,
) -> bool {
    if s.pending_saved_connection.is_some() {
        return false;
    }
    let section = match index {
        0 => None,
        1 => Some(BrowseSection::Albums),
        2 => Some(BrowseSection::Artists),
        3 => Some(BrowseSection::History),
        4 => Some(BrowseSection::Explore),
        _ => return false,
    };
    s.library_browse.pending_mood = None;
    s.library_browse.section = section;
    s.library_browse.cards.clear();
    s.library_browse.category = None;
    u.set_explore_category(0);
    u.set_library_section(index);
    library_start::show_note(s, u);
    u.set_library_artwork_y(0.0);
    if let Some(sec) = section {
        if let Some((cards, truncated, cached_at)) = s.library_browse.section_cache.get(&sec) {
            if cached_at.elapsed() < CACHE_TTL {
                let cards = cards.clone();
                let truncated = *truncated;
                apply_cards(s, u, sec, cards, truncated);
                return false;
            }
        }
    }
    u.set_library_loaded(false);
    refresh_library_models(s, u);
    if section.is_some() || s.library_playlists.is_empty() {
        refresh(s, u, tx);
        return true;
    }
    false
}
/// Whether the open Explore category is the one with these request parameters.
pub(super) fn shows_category(s: &State, params: &str) -> bool {
    s.library_browse
        .category
        .and_then(|index| s.library_browse.categories.get(index))
        .is_some_and(|category| category.params == params)
}
/// Saving, removing or rating something changes what these pages should show.
pub(super) fn forget_cached(s: &mut State) {
    s.library_browse.section_cache.clear();
}
fn apply_cards(
    s: &mut State,
    u: &AppWindow,
    section: BrowseSection,
    cards: Vec<Card>,
    truncated: bool,
) {
    s.library_browse.cards = cards;
    u.set_library_loaded(true);
    u.set_library_note(
        if truncated && section == BrowseSection::Explore {
            "Showing a limited selection from YouTube Music"
        } else if truncated {
            "Showing the first 1,000 items from YouTube Music"
        } else {
            ""
        }
        .into(),
    );
    u.set_library_artwork_y(0.0);
    refresh_library_models(s, u);
}
pub(super) fn receive(
    s: &mut State,
    u: &AppWindow,
    section: BrowseSection,
    cards: Vec<Card>,
    truncated: bool,
) {
    if s.library_browse.section != Some(section) {
        return;
    }
    let filtered: Vec<Card> = cards
        .into_iter()
        .take(tide_core::MAX_LIBRARY_ITEMS)
        .filter(|card| accepts(section, card))
        .collect();
    if section == BrowseSection::Explore {
        if let Some(params) = s
            .library_browse
            .category
            .and_then(|i| s.library_browse.categories.get(i))
            .map(|c| c.params.clone())
        {
            s.library_browse
                .mood_cache
                .retain(|(p, _, _, _)| p != &params);
            if s.library_browse.mood_cache.len() >= MAX_MOOD_CACHE {
                s.library_browse.mood_cache.pop_front();
            }
            s.library_browse.mood_cache.push_back((
                params,
                filtered.clone(),
                truncated,
                Instant::now(),
            ));
        } else {
            s.library_browse
                .section_cache
                .insert(section, (filtered.clone(), truncated, Instant::now()));
        }
    } else if section != BrowseSection::History {
        // History changes with every song played, so it is always read again.
        s.library_browse
            .section_cache
            .insert(section, (filtered.clone(), truncated, Instant::now()));
    }
    apply_cards(s, u, section, filtered, truncated);
}
fn accepts(section: BrowseSection, card: &Card) -> bool {
    matches!(
        (section, card_navigation::action(card)),
        (BrowseSection::Albums, Some(card_navigation::Action::Album))
            | (
                BrowseSection::Artists,
                Some(card_navigation::Action::Artist)
            )
            | (BrowseSection::History, Some(card_navigation::Action::Song))
            | (
                BrowseSection::Explore,
                Some(
                    card_navigation::Action::Song
                        | card_navigation::Action::Album
                        | card_navigation::Action::Playlist
                )
            )
    )
}
pub(super) fn song(s: &State, index: usize) -> Option<Track> {
    s.library_browse
        .cards
        .get(index)
        .filter(|card| card_navigation::action(card) == Some(card_navigation::Action::Song))
        .map(recommendation_track)
}
pub(super) fn wire(ui: &AppWindow, state: Rc<RefCell<State>>, tx: mpsc::SyncSender<LibraryResult>) {
    let category_state = state.clone();
    let weak = ui.as_weak();
    let category_tx = tx.clone();
    ui.on_select_explore_category(move |index| {
        if let Some(u) = weak.upgrade() {
            let mut s = category_state.borrow_mut();
            if s.pending_saved_connection.is_some()
                || s.library_browse.section != Some(BrowseSection::Explore)
            {
                return;
            }
            let Ok(index) = usize::try_from(index) else {
                return;
            };
            if index > s.library_browse.categories.len() {
                return;
            }
            u.set_forward_collection(false);
            s.library_browse.pending_mood = None;
            s.library_browse.category = index.checked_sub(1);
            u.set_explore_category(index as i32);
            if let Some(cat_idx) = s.library_browse.category {
                let params = &s.library_browse.categories[cat_idx].params;
                if let Some((_, cards, truncated, cached_at)) = s
                    .library_browse
                    .mood_cache
                    .iter()
                    .find(|(p, _, _, _)| p == params)
                {
                    if cached_at.elapsed() < CACHE_TTL {
                        let cards = cards.clone();
                        let truncated = *truncated;
                        apply_cards(&mut s, &u, BrowseSection::Explore, cards, truncated);
                        return;
                    }
                }
            } else if let Some((cards, truncated, cached_at)) =
                s.library_browse.section_cache.get(&BrowseSection::Explore)
            {
                if cached_at.elapsed() < CACHE_TTL {
                    let cards = cards.clone();
                    let truncated = *truncated;
                    apply_cards(&mut s, &u, BrowseSection::Explore, cards, truncated);
                    return;
                }
            }
            s.library_browse.cards.clear();
            u.set_library_loaded(false);
            u.set_library_note("".into());
            u.set_library_artwork_y(0.0);
            refresh_library_models(&s, &u);
            refresh(&mut s, &u, &category_tx);
        }
    });
    let mood_state = state.clone();
    let weak = ui.as_weak();
    let mood_tx = tx.clone();
    ui.on_open_mood(move |name| {
        if let Some(u) = weak.upgrade() {
            open_mood(&mut mood_state.borrow_mut(), &u, &mood_tx, name.to_string());
        }
    });
    let section_state = state.clone();
    let weak = ui.as_weak();
    let section_tx = tx.clone();
    ui.on_select_library_section(move |index| {
        if let Some(u) = weak.upgrade() {
            choose(&mut section_state.borrow_mut(), &u, &section_tx, index);
        }
    });
    let open_state = state.clone();
    let weak = ui.as_weak();
    ui.on_select_library_card(move |index| {
        if let Some(u) = weak.upgrade() {
            let mut s = open_state.borrow_mut();
            let card = usize::try_from(index)
                .ok()
                .and_then(|index| s.library_browse.cards.get(index))
                .cloned();
            if let Some(card) = card {
                open_provider_card(&mut s, &u, &tx, card);
            }
        }
    });
    let weak = ui.as_weak();
    ui.on_queue_library_card(move |index, next| {
        if let Some(u) = weak.upgrade() {
            let mut s = state.borrow_mut();
            if let Some(track) = usize::try_from(index)
                .ok()
                .and_then(|index| song(&s, index))
            {
                queue_choice(&mut s, &u, track, next);
            }
        }
    });
}
/// Index of the Explore category for a mood/genre name such as "Focus" or
/// "R&B": exact title first, then a title that starts with it, then contains it.
pub(super) fn category_for(
    categories: &[tide_provider::ExploreCategory],
    name: &str,
) -> Option<usize> {
    fn key(text: &str) -> String {
        text.chars()
            .filter(|c| c.is_alphanumeric())
            .flat_map(char::to_lowercase)
            .collect()
    }
    let wanted = key(name);
    if wanted.is_empty() {
        return None;
    }
    let mut prefix_match = None;
    let mut contains_match = None;
    for (i, category) in categories.iter().enumerate() {
        let title = key(&category.title);
        if title == wanted {
            return Some(i);
        }
        if prefix_match.is_none() && title.starts_with(&wanted) {
            prefix_match = Some(i);
        } else if contains_match.is_none() && title.contains(&wanted) {
            contains_match = Some(i);
        }
    }
    prefix_match.or(contains_match)
}

/// Open YouTube Music's own page for a mood or genre (Explore → category).
pub(super) fn open_mood(
    s: &mut State,
    u: &AppWindow,
    tx: &mpsc::SyncSender<LibraryResult>,
    name: String,
) {
    if s.pending_saved_connection.is_some() {
        return;
    }
    if !s.library_browse.categories.is_empty() {
        if let Some(cat_idx) = category_for(&s.library_browse.categories, &name) {
            s.library_browse.pending_mood = None;
            s.library_browse.section = Some(BrowseSection::Explore);
            s.library_browse.category = Some(cat_idx);
            u.set_library_section(4);
            u.set_explore_category(cat_idx as i32 + 1);
            let params = s.library_browse.categories[cat_idx].params.clone();
            if let Some((_, cards, truncated, cached_at)) = s
                .library_browse
                .mood_cache
                .iter()
                .find(|(p, _, _, _)| p == &params)
            {
                if cached_at.elapsed() < CACHE_TTL {
                    let cards = cards.clone();
                    let truncated = *truncated;
                    apply_cards(s, u, BrowseSection::Explore, cards, truncated);
                    return;
                }
            }
            s.library_browse.cards.clear();
            u.set_library_loaded(false);
            u.set_library_note("".into());
            u.set_library_artwork_y(0.0);
            refresh_library_models(s, u);
            refresh(s, u, tx);
            return;
        }
    }
    if choose(s, u, tx, 4) {
        s.library_browse.pending_mood = Some(name);
    } else {
        // Explore came from the cache, so no reply will bring its categories.
        note_missing_mood(u, &name);
    }
}

fn note_missing_mood(u: &AppWindow, name: &str) {
    u.set_library_note(
        format!("YouTube Music has no “{name}” page right now — showing charts and new releases.")
            .into(),
    );
}

pub(super) fn receive_explore(
    s: &mut State,
    u: &AppWindow,
    tx: &mpsc::SyncSender<LibraryResult>,
    cards: Vec<Card>,
    categories: Vec<tide_provider::ExploreCategory>,
    available: bool,
    truncated: bool,
) {
    if s.library_browse.section != Some(BrowseSection::Explore)
        || s.library_browse.category.is_some()
    {
        return;
    }
    s.library_browse.categories = categories.into_iter().take(128).collect();
    let labels: Vec<slint::SharedString> = std::iter::once("Charts & new releases".into())
        .chain(
            s.library_browse
                .categories
                .iter()
                .map(|category| format!("{} · {}", category.group, category.title).into()),
        )
        .collect();
    u.set_explore_categories(ModelRc::new(VecModel::from(labels)));
    receive(s, u, BrowseSection::Explore, cards, truncated);
    if !available {
        u.set_library_note(
            "Moods and genres are temporarily unavailable. Charts and releases are still shown."
                .into(),
        );
    }
    if let Some(name) = s.library_browse.pending_mood.take() {
        match category_for(&s.library_browse.categories, &name) {
            Some(index) => {
                s.library_browse.category = Some(index);
                u.set_explore_category(index as i32 + 1);
                s.library_browse.cards.clear();
                u.set_library_loaded(false);
                u.set_library_artwork_y(0.0);
                refresh_library_models(s, u);
                refresh(s, u, tx);
            }
            None => note_missing_mood(u, &name),
        }
    }
}
#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn moods_and_genres_find_their_explore_pages() {
        let categories: Vec<_> = [
            "Chill",
            "Focus",
            "Hip-hop",
            "R&B & soul",
            "Dance & electronic",
            "K-pop",
            "Chilled R&B",
        ]
        .into_iter()
        .map(|title| tide_provider::ExploreCategory {
            title: title.into(),
            group: "Moods & genres".into(),
            params: String::new(),
        })
        .collect();
        assert_eq!(category_for(&categories, "Focus"), Some(1));
        assert_eq!(
            category_for(&categories, "Chill"),
            Some(0),
            "exact title beats a prefix match"
        );
        assert_eq!(category_for(&categories, "Hip-hop"), Some(2));
        assert_eq!(
            category_for(&categories, "R&B"),
            Some(3),
            "prefix beats a later contains match"
        );
        assert_eq!(category_for(&categories, "Electronic"), Some(4));
        assert_eq!(category_for(&categories, "K-Pop"), Some(5));
        assert_eq!(category_for(&categories, "Throwback"), None);
        assert_eq!(category_for(&categories, "  "), None);
    }
    #[test]
    fn sections_reject_mismatched_or_invalid_identities() {
        let mut card = Card {
            id: "K4DyBUG242c".into(),
            title: "A song".into(),
            kind: "song".into(),
            subtitle: String::new(),
            shelf: String::new(),
            artists: Vec::new(),
            featured_artwork_url: None,
            artwork_url: None,
            duration_seconds: None,
        };
        assert!(accepts(BrowseSection::History, &card));
        assert!(!accepts(BrowseSection::Albums, &card));
        card.kind = "artist".into();
        assert!(!accepts(BrowseSection::Artists, &card));
        card.id = "UC1234567890123456789012".into();
        assert!(accepts(BrowseSection::Artists, &card));
        assert!(!accepts(BrowseSection::History, &card));
    }
}
