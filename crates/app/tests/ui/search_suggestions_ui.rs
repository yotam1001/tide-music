//! The list under the search field: recent searches while it is empty, then
//! songs played from search before and text suggestions. One list for the keys.
use crate::harness::{app, click, draw, key, snapshot};
use slint::platform::{software_renderer::MinimalSoftwareWindow, Key, WindowEvent};
use slint::{
    ComponentHandle, Image, LogicalPosition, ModelRc, Rgb8Pixel, SharedPixelBuffer, SharedString,
    VecModel,
};
use std::{cell::RefCell, rc::Rc};
use tide_music::*;

const FIELD_Y: f32 = 32.0;

fn model<T: Clone + 'static>(rows: Vec<T>) -> ModelRc<T> {
    ModelRc::new(VecModel::from(rows))
}
fn texts(rows: &[&str]) -> ModelRc<SharedString> {
    model(rows.iter().map(|text| SharedString::from(*text)).collect())
}
fn song(title: &str, artist: &str, cover: Option<[u8; 3]>) -> TrackRow {
    TrackRow {
        title: title.into(),
        artist: artist.into(),
        artwork: cover.map_or_else(Image::default, |[r, g, b]| {
            let mut pixels = SharedPixelBuffer::<Rgb8Pixel>::new(48, 48);
            for (index, pixel) in pixels.make_mut_slice().iter_mut().enumerate() {
                let fade = (index / 48) as u8 * 2;
                *pixel = Rgb8Pixel::new(
                    r.saturating_sub(fade),
                    g.saturating_sub(fade),
                    b.saturating_add(fade),
                );
            }
            Image::from_rgb8(pixels)
        }),
        ..Default::default()
    }
}
fn hover(ui: &AppWindow, x: f32, y: f32) {
    let position = LogicalPosition::new(x, y);
    ui.window()
        .dispatch_event(WindowEvent::PointerMoved { position });
}

/// A connected app with the search field focused, and a log of what was chosen.
fn searching(width: u32, height: u32) -> (Rc<MinimalSoftwareWindow>, AppWindow, Log) {
    let (window, ui) = app();
    ui.set_account_connected(true);
    ui.set_account_verified(true);
    ui.show().unwrap();
    let log = Log::default();
    let chosen = log.clone();
    ui.on_play_recent_pick(move |index| chosen.0.borrow_mut().push(format!("play {index}")));
    let chosen = log.clone();
    ui.on_choose_suggestion(move |text| chosen.0.borrow_mut().push(format!("search {text}")));
    let chosen = log.clone();
    ui.on_add_source(move |text| chosen.0.borrow_mut().push(format!("typed {text}")));
    draw(&window, width, height);
    click(&ui, 300.0, FIELD_Y);
    draw(&window, width, height);
    (window, ui, log)
}
#[derive(Clone, Default)]
struct Log(Rc<RefCell<Vec<String>>>);
impl Log {
    fn take(&self) -> Vec<String> {
        self.0.take()
    }
}

#[test]
fn arrow_keys_reach_played_songs_before_text_suggestions() {
    let (window, ui, log) = searching(1140, 800);
    // The second remembered song is the one that matches the typed text.
    ui.set_recent_picks(model(vec![
        song("Other", "Artist", None),
        song("Song", "Artist", None),
    ]));
    for (downs, expected) in [(1, "play 1"), (2, "search song title"), (3, "play 1")] {
        ui.set_source_input("".into());
        draw(&window, 1140, 800);
        click(&ui, 300.0, FIELD_Y);
        key(&ui, "s");
        ui.set_suggested_picks(model(vec![1]));
        ui.set_search_suggestions(texts(&["song title"]));
        draw(&window, 1140, 800);
        assert!(ui.get_search_panel_visible(), "typing opens the list");
        for _ in 0..downs {
            key(&ui, Key::DownArrow);
        }
        key(&ui, Key::Return);
        assert_eq!(log.take(), [expected]);
    }
}

#[test]
fn a_highlighted_song_survives_late_suggestions_and_a_resting_mouse_picks_nothing() {
    let (window, ui, log) = searching(1140, 800);
    ui.set_recent_picks(model(vec![song("Song", "Artist", None)]));
    key(&ui, "s");
    ui.set_suggested_picks(model(vec![0]));
    draw(&window, 1140, 800);
    key(&ui, Key::DownArrow);
    // Text suggestions arrive below the song, which did not move.
    ui.set_search_suggestions(texts(&["song title"]));
    draw(&window, 1140, 800);
    key(&ui, Key::Return);
    assert_eq!(log.take(), ["play 0"]);

    ui.set_source_input("".into());
    draw(&window, 1140, 800);
    click(&ui, 300.0, FIELD_Y);
    key(&ui, "s");
    ui.set_suggested_picks(model(vec![0]));
    draw(&window, 1140, 800);
    hover(&ui, 300.0, 90.0);
    draw(&window, 1140, 800);
    key(&ui, Key::Return);
    assert_eq!(
        log.take(),
        ["typed s"],
        "Return searches for the typed text"
    );
}

#[test]
fn the_list_is_as_wide_as_the_search_field() {
    let (window, ui, _) = searching(1140, 800);
    key(&ui, "s");
    ui.set_search_suggestions(texts(&["song title"]));
    for (width, update) in [(1600, false), (1140, false), (1140, true), (700, true)] {
        ui.set_update_available(update);
        draw(&window, width, 640);
        let pixels = draw(&window, width, 640);
        // A line through the middle of the field and one through the list.
        let edges = |y: u32| {
            let row = &pixels[(y * width) as usize..][..width as usize];
            let inside = row[200];
            let (left, right) = (
                row[..200].iter().rposition(|pixel| *pixel != inside),
                row[200..].iter().position(|pixel| *pixel != inside),
            );
            (left.unwrap(), right.unwrap() + 200)
        };
        // Above the text of each: the flat fill up to the border. The field's
        // ends are round there, so they curve a few pixels inward.
        let (field, list) = (edges(18), edges(61));
        assert!(
            field.0.abs_diff(list.0) <= 12 && field.1.abs_diff(list.1) <= 12,
            "{width}: field {field:?}, list {list:?}"
        );
    }
}

#[test]
fn recent_searches_follow_the_keys_and_close_like_suggestions() {
    let (window, ui, log) = searching(1140, 420);
    let cleared = Rc::new(RefCell::new(0));
    let count = cleared.clone();
    ui.on_clear_recent_searches(move || *count.borrow_mut() += 1);
    ui.set_recent_picks(model(
        (0..5)
            .map(|n| song(&format!("Song {n}"), "Band", None))
            .collect(),
    ));
    ui.set_recent_searches(texts(&["one", "two", "three", "four", "five"]));
    draw(&window, 1140, 420);
    assert!(ui.get_search_panel_visible());
    click(&ui, 995.0, 79.0);
    assert_eq!(*cleared.borrow(), 1);
    assert!(
        ui.get_search_panel_visible(),
        "Clear keeps the field focused"
    );

    // The list is cut above the player bar and follows the keys to its end.
    key(&ui, Key::UpArrow);
    draw(&window, 1140, 420);
    click(&ui, 300.0, 290.0);
    assert_eq!(log.take(), ["typed five"]);

    ui.set_source_input("".into());
    draw(&window, 1140, 420);
    key(&ui, Key::DownArrow);
    key(&ui, Key::Return);
    assert_eq!(log.take(), ["play 0"]);

    for close in [true, false] {
        draw(&window, 1140, 420);
        click(&ui, 300.0, FIELD_Y);
        draw(&window, 1140, 420);
        assert!(ui.get_search_panel_visible());
        if close {
            key(&ui, Key::Escape);
        } else {
            click(&ui, 40.0, 300.0);
        }
        draw(&window, 1140, 420);
        assert!(!ui.get_search_panel_visible());
    }
}

/// Review pictures; they check nothing, so they only run when asked for.
#[test]
fn suggestion_pictures() {
    if std::env::var_os("TIDE_UI_REVIEW_DIR").is_none() {
        return;
    }
    let (window, ui, _) = searching(1140, 800);
    for (width, height) in [(1140, 800), (1600, 900), (700, 640)] {
        ui.set_home_open(true);
        ui.set_recent_picks(model(vec![
            song("Night Drive", "Paper Lanterns", Some([200, 90, 60])),
            song(
                "Night Swim (Live at the Old Harbour, Anniversary Edition, 2024 Remaster)",
                "The Very Long Named Orchestra of Somewhere",
                Some([40, 110, 120]),
            ),
            song("לילה על החוף", "נועה ים", None),
        ]));
        ui.set_recent_searches(texts(&["night drive", "paper lanterns live"]));
        for light in [false, true] {
            ui.set_light_mode(light);
            let theme = if light { "light" } else { "dark" };
            let shot = |name: &str| {
                snapshot(&window, width, height, &format!("{name}-{width}-{theme}"));
            };
            ui.set_source_input("".into());
            shot("empty-field");
            ui.set_source_input("night".into());
            ui.set_suggestions_open(true);
            ui.set_suggested_picks(model(vec![0, 1]));
            ui.set_search_suggestions(texts(&[]));
            shot("waiting-with-picks");
            ui.set_search_suggestions(texts(&[
                "night drive",
                "night swim live",
                "nightcore",
                "night changes",
                "nights in white satin",
            ]));
            shot("mixed");
            key(&ui, Key::DownArrow);
            shot("keyboard");
            hover(&ui, 300.0, 194.0);
            shot("keyboard-and-hover");
            hover(&ui, 300.0, FIELD_Y);
            ui.set_suggested_picks(model(vec![]));
            ui.set_search_suggestions(texts(&["night drive"]));
            shot("short");
            ui.set_search_suggestions(texts(&[]));
            shot("waiting-nothing");
            ui.set_source_input("לילה".into());
            ui.set_suggested_picks(model(vec![2]));
            ui.set_search_suggestions(texts(&[
                "לילה טוב",
                "לילה על החוף נועה ים",
                "an unusually long suggestion that keeps going well past the width anybody would type into a search field in practice",
            ]));
            shot("rtl");
        }
    }
}
