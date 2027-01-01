//! Native layout and input checks without a desktop, account, or audio engine.
use crate::harness::{app, click, draw, key, snapshot};
use slint::platform::Key;
use slint::{ComponentHandle, ModelRc, VecModel};
use std::{cell::Cell, rc::Rc};
use tide_music::*;

#[test]
fn library_sections_keep_collection_and_history_actions_at_every_size() {
    use std::cell::RefCell;
    let (window, ui) = app();
    ui.set_account_connected(true);
    ui.set_account_verified(true);
    ui.set_library_open(true);
    ui.set_collection_enabled(true);
    let selected = Rc::new(Cell::new(-1));
    let n = selected.clone();
    let weak = ui.as_weak();
    ui.on_select_library_section(move |section| {
        n.set(section);
        let ui = weak.upgrade().unwrap();
        ui.set_library_section(section);
        let kind = if section == 1 {
            "album"
        } else if section == 2 {
            "artist"
        } else {
            "song"
        };
        ui.set_library_cards(ModelRc::new(VecModel::from(vec![RecommendationRow {
            id: "fixture".into(),
            title: "A long collection or song title that must stay within its row".into(),
            subtitle: "Fixture artist".into(),
            kind: kind.into(),
            ..Default::default()
        }])));
    });
    let opened = Rc::new(Cell::new(-1));
    let n = opened.clone();
    ui.on_select_library_card(move |index| n.set(index));
    let artist = Rc::new(RefCell::new(None));
    let n = artist.clone();
    ui.on_open_artist(move |source, index| *n.borrow_mut() = Some((source, index)));
    let radio = Rc::new(RefCell::new(None));
    let n = radio.clone();
    ui.on_start_track_radio(move |source, index| *n.borrow_mut() = Some((source, index)));
    ui.show().unwrap();
    for (width, height) in [(1440, 900), (1140, 800), (650, 420)] {
        for &light in crate::support::themes() {
            ui.set_light_mode(light);
            draw(&window, width, height);
            let padding = if height >= 650 { 28.0 } else { 18.0 };
            let nav = if width < 900 {
                ui.global::<LayoutMetrics>().get_navigation_narrow()
            } else {
                ui.global::<LayoutMetrics>().get_navigation_wide()
            };
            let left = nav + padding;
            let tabs_y = if height >= 650 { 158.0 } else { 150.0 };
            // Below 1144px the search field takes a row of its own.
            let list_y = tabs_y + 28.0 + if width < 1144 { 48.0 } else { 0.0 };
            for (section, offset) in [(1, 134.0), (2, 218.0), (3, 308.0)] {
                click(&ui, left + offset, tabs_y);
                assert_eq!(selected.get(), section, "Tab clipped at {width}x{height}");
                assert_eq!(ui.get_library_section(), section);
                let name = format!("library-section-{section}-{width}-{light}");
                snapshot(&window, width, height, &name);
                if section == 3 {
                    assert_eq!(
                        ui.get_library_browse_columns(),
                        1,
                        "History must retain vertical listening order"
                    );
                }
                opened.set(-1);
                click(&ui, left + 30.0, list_y + 32.0);
                assert_eq!(
                    opened.get(),
                    0,
                    "Collection/song action clipped at {width}x{height}"
                );
            }
            // Artist/radio use the history source, never the queue or Home's index zero.
            *artist.borrow_mut() = None;
            click(&ui, left + 80.0, list_y + 44.0);
            assert_eq!(
                *artist.borrow(),
                Some((5, 0)),
                "History artist identity was lost"
            );
            click(&ui, width as f32 - 33.0, list_y + 32.0);
            for _ in 0..3 {
                key(&ui, Key::DownArrow);
            }
            key(&ui, Key::Return);
            assert_eq!(
                *radio.borrow(),
                Some((5, 0)),
                "History radio must target its own song"
            );
            *radio.borrow_mut() = None;
            ui.set_account_busy(true);
            click(&ui, left + 134.0, tabs_y);
            assert_eq!(
                ui.get_library_section(),
                1,
                "A tab click was lost while another request ran"
            );
            draw(&window, width, height);
            opened.set(-1);
            click(&ui, left + 30.0, list_y + 32.0);
            assert_eq!(
                opened.get(),
                0,
                "An album click was lost while another request ran"
            );
            ui.set_account_busy(false);
        }
    }

    assert_eq!(ui.get_active_navigation(), "library");
    ui.set_detail_open(true);
    ui.set_detail_navigation("liked".into());
    assert_eq!(ui.get_active_navigation(), "liked");
    ui.set_detail_navigation("supermix".into());
    assert_eq!(ui.get_active_navigation(), "supermix");
    ui.set_detail_navigation("".into());
    assert_eq!(ui.get_active_navigation(), "");
    ui.set_detail_open(false);
    assert_eq!(ui.get_active_navigation(), "library");
}
