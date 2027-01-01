//! Native layout and input checks without a desktop, account, or audio engine.
use crate::harness::{app, click, draw, key, snapshot};
use slint::platform::{Key, WindowEvent};
use slint::{ComponentHandle, LogicalPosition, ModelRc, VecModel};
use std::{cell::Cell, rc::Rc};
use tide_music::*;

#[test]
fn typed_search_tabs_and_collections_keep_actions_at_each_size() {
    let (window, ui) = app();
    ui.set_account_connected(true);
    ui.set_account_verified(true);
    ui.set_search_open(true);
    // Filter tabs appear once there is a query; an empty field shows Browse.
    ui.set_source_input("fixture".into());
    let selected = Rc::new(Cell::new(-1));
    let n = selected.clone();
    let weak = ui.as_weak();
    ui.on_select_search_kind(move |index| {
        n.set(index);
        let ui = weak.upgrade().unwrap();
        ui.set_search_kind(index);
        ui.set_search_cards(ModelRc::new(VecModel::from(vec![RecommendationRow {
            id: "fixture".into(),
            title: "A long collection name that stays inside the search result".into(),
            subtitle: "Fixture artist".into(),
            kind: match index {
                1 => "album",
                2 => "artist",
                _ => "playlist",
            }
            .into(),
            ..Default::default()
        }])));
    });
    let opened = Rc::new(Cell::new(-1));
    let n = opened.clone();
    ui.on_select_search_card(move |index| n.set(index));
    let queued = Rc::new(Cell::new(false));
    let n = queued.clone();
    ui.on_queue_search_track(move |_, _| n.set(true));
    ui.show().unwrap();
    for (width, height) in [(1140, 800), (650, 420)] {
        for &light in crate::support::themes() {
            ui.set_light_mode(light);
            draw(&window, width, height);
            let nav = if width < 900 {
                ui.global::<LayoutMetrics>().get_navigation_narrow()
            } else {
                ui.global::<LayoutMetrics>().get_navigation_wide()
            };
            let left = nav + if height >= 650 { 28.0 } else { 18.0 };
            let tabs_y = if height >= 650 { 216.0 } else { 206.0 };
            for (index, offset) in [(4, 28.0), (1, 186.0), (2, 270.0), (5, 450.0), (3, 364.0)] {
                click(&ui, left + offset, tabs_y);
                assert_eq!(
                    selected.get(),
                    index,
                    "Search tab clipped at {width}x{height}"
                );
                let name = format!("search-kind-{index}-{width}-{light}");
                snapshot(&window, width, height, &name);
                opened.set(-1);
                click(&ui, left + 30.0, if height >= 650 { 278.0 } else { 268.0 });
                assert_eq!(opened.get(), 0, "Wrong collection identity opened");
                assert!(
                    !queued.get(),
                    "Browsing collections must not enqueue a song"
                );
            }
            // A newer filter replaces the running search, and neither results
            // nor filters wait for an unrelated request such as autoplay's.
            ui.set_search_busy(true);
            ui.set_account_busy(true);
            draw(&window, width, height);
            click(&ui, left + 186.0, tabs_y);
            assert_eq!(ui.get_search_kind(), 1, "A filter click was lost");
            ui.set_search_busy(false);
            draw(&window, width, height);
            opened.set(-1);
            click(&ui, left + 30.0, if height >= 650 { 278.0 } else { 268.0 });
            assert_eq!(opened.get(), 0, "A result click was lost");
            ui.set_account_busy(false);
            click(&ui, left + 364.0, tabs_y);
        }
    }

    // Alt+Left must work even when the search input has focus. Closing a
    // collection first should reveal the same results and selected category.
    let weak = ui.as_weak();
    ui.on_close_detail(move || {
        let ui = weak.upgrade().unwrap();
        ui.set_forward_collection(true);
        ui.set_detail_open(false);
    });
    let weak = ui.as_weak();
    ui.on_close_search(move || weak.upgrade().unwrap().set_search_open(false));
    ui.set_detail_open(true);
    draw(&window, 1140, 800);
    click(&ui, 340.0, 32.0);
    let navigate = |direction: Key| {
        for text in [Key::Alt.into(), direction.into()] {
            ui.window().dispatch_event(WindowEvent::KeyPressed { text });
        }
        for text in [direction.into(), Key::Alt.into()] {
            ui.window()
                .dispatch_event(WindowEvent::KeyReleased { text });
        }
    };
    navigate(Key::LeftArrow);
    assert!(!ui.get_detail_open());
    assert!(ui.get_search_open());
    assert_eq!(ui.get_search_kind(), 3);
    navigate(Key::RightArrow);
    assert!(ui.get_detail_open());
    assert!(ui.get_search_open());
    navigate(Key::LeftArrow);
    navigate(Key::LeftArrow);
    assert!(!ui.get_search_open());
    navigate(Key::RightArrow);
    assert!(
        !ui.get_detail_open(),
        "Closing search must invalidate its forward collection"
    );
    assert!(
        ui.get_search_open(),
        "Forward should restore finished search"
    );
    assert_eq!(ui.get_search_kind(), 3);
    ui.set_settings_open(true);
    navigate(Key::LeftArrow);
    assert!(
        ui.get_search_open(),
        "Settings should block browse navigation"
    );
    ui.set_settings_open(false);
    ui.set_search_busy(true);
    navigate(Key::LeftArrow);
    assert!(!ui.get_search_open());
    ui.set_search_busy(false);
    navigate(Key::RightArrow);
    assert!(
        !ui.get_search_open(),
        "Forward must not reopen a canceled search"
    );

    let chosen = Rc::new(Cell::new(None));
    let captured = chosen.clone();
    ui.on_choose_suggestion(move |value| captured.set(Some(value)));
    ui.set_search_suggestions(ModelRc::new(VecModel::from(vec![
        slint::SharedString::from("First suggestion"),
        slint::SharedString::from("Second suggestion"),
    ])));
    ui.set_suggestions_open(true);
    draw(&window, 1140, 800);
    click(&ui, 340.0, 32.0);
    key(&ui, Key::DownArrow);
    key(&ui, Key::DownArrow);
    key(&ui, Key::Return);
    assert_eq!(chosen.take().as_deref(), Some("Second suggestion"));
    assert!(!ui.get_suggestions_open());

    // The list hangs directly under the search field. Without an explicit y
    // it was centred in the window and floated mid-screen.
    ui.set_suggestions_open(true);
    draw(&window, 1140, 800);
    click(&ui, 300.0, 86.0);
    assert_eq!(chosen.take().as_deref(), Some("First suggestion"));

    // Regression: in the "All" view with the Top result hero visible, sectioned
    // cards below must stack vertically rather than collapsing onto y = 0.
    ui.set_suggestions_open(false);
    ui.set_search_open(true);
    ui.set_detail_open(false);
    ui.set_search_kind(4);
    ui.set_search_cards(ModelRc::new(VecModel::from(vec![
        RecommendationRow {
            id: "UCtop".into(),
            title: "Top Artist".into(),
            subtitle: "Top Artist".into(),
            kind: "artist".into(),
            shelf: "Top result".into(),
            ..Default::default()
        },
        RecommendationRow {
            id: "song1".into(),
            title: "First Song".into(),
            subtitle: "Top Artist".into(),
            kind: "song".into(),
            shelf: "Songs".into(),
            ..Default::default()
        },
        RecommendationRow {
            id: "song2".into(),
            title: "Second Song".into(),
            subtitle: "Top Artist".into(),
            kind: "song".into(),
            shelf: "".into(),
            ..Default::default()
        },
        RecommendationRow {
            id: "PL1".into(),
            title: "Essentials".into(),
            subtitle: "YouTube Music".into(),
            kind: "playlist".into(),
            shelf: "Playlists".into(),
            ..Default::default()
        },
    ])));
    snapshot(&window, 1140, 800, "search-all-sections");
    let left = ui.global::<LayoutMetrics>().get_navigation_wide() + 28.0;
    // Hero card sits around y = 242..374; ListView starts below at ~394.
    // Row 1: 40px "Songs" header + 64px card (card center ~466).
    // Row 2: 64px card (card center ~530).
    // Row 3: 40px "Playlists" header + 64px card (card center ~634).
    for (expected, y) in [(0, 304.0), (1, 466.0), (2, 530.0), (3, 634.0)] {
        opened.set(-1);
        click(&ui, left + 30.0, y);
        assert_eq!(
            opened.get(),
            expected,
            "All-search card {expected} should be clickable at y={y} without overlapping"
        );
    }
}

#[test]
fn show_more_follows_the_results_and_adding_a_page_keeps_the_scroll_position() {
    let (window, ui) = app();
    ui.set_account_connected(true);
    ui.set_account_verified(true);
    ui.set_source_input("fixture".into());
    ui.set_search_open(true);
    let asked = Rc::new(Cell::new(0));
    let n = asked.clone();
    ui.on_show_more_results(move || n.set(n.get() + 1));
    let songs = |count: usize| {
        ModelRc::new(VecModel::from_iter((0..count).map(|n| TrackRow {
            key: format!("song{n}").into(),
            title: format!("Song {n}").into(),
            artist: "Artist".into(),
            ..Default::default()
        })))
    };
    let albums = |count: usize| {
        ModelRc::new(VecModel::from_iter((0..count).map(|n| RecommendationRow {
            id: format!("MPREb_{n}").into(),
            title: format!("Album {n}").into(),
            subtitle: "Artist".into(),
            kind: "album".into(),
            ..Default::default()
        })))
    };
    ui.show().unwrap();
    let left = ui.global::<LayoutMetrics>().get_navigation_wide() + 28.0;
    // Songs have a 132px Top result card above their rows; albums do not.
    for (kind, y) in [(0, 610.0), (1, 466.0)] {
        ui.set_search_kind(kind);
        ui.set_search_artwork_y(0.0);
        ui.set_search_rows(songs(3));
        ui.set_search_cards(albums(3));
        ui.set_search_more(1);
        snapshot(&window, 1140, 800, &format!("search-more-{kind}"));
        let x = (left + 1112.0) / 2.0;
        asked.set(0);
        click(&ui, x, y);
        assert_eq!(asked.get(), 1, "Show more must follow the results");
        ui.set_search_more(2);
        draw(&window, 1140, 800);
        click(&ui, x, y);
        assert_eq!(asked.get(), 1, "One page loads at a time");

        ui.set_search_rows(songs(40));
        ui.set_search_cards(albums(40));
        draw(&window, 1140, 800);
        // By wheel, as a listener would, to stop partway through a row.
        for _ in 0..15 {
            ui.window().dispatch_event(WindowEvent::PointerScrolled {
                position: LogicalPosition::new(x, 500.0),
                delta_x: 0.0,
                delta_y: -101.0,
            });
            draw(&window, 1140, 800);
        }
        let scrolled = ui.get_search_artwork_y();
        assert!(scrolled < -1000.0 && scrolled % 64.0 != 0.0, "{scrolled}");
        ui.set_search_rows(songs(80));
        ui.set_search_cards(albums(80));
        for more in [1, 2, 0] {
            ui.set_search_more(more);
            draw(&window, 1140, 800);
            assert_eq!(ui.get_search_artwork_y(), scrolled, "Kind {kind} jumped");
        }
    }
}
