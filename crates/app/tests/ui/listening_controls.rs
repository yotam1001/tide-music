//! Exercise filtered actions and artwork using the real native UI bindings.
use crate::harness::{app, click, snapshot};
use slint::platform::{software_renderer::MinimalSoftwareWindow, WindowEvent};
use slint::{ComponentHandle, ModelRc, VecModel};
use std::{cell::Cell, rc::Rc};
use tide_music::*;

fn draw(window: &MinimalSoftwareWindow, width: u32, name: &str) {
    snapshot(window, width, 800, &format!("{name}-{width}"));
}
#[test]
fn filtered_playlist_and_queue_keep_absolute_indices() {
    let (window, ui) = app();
    // Search editing belongs to the connected-player fixture.
    ui.set_account_connected(true);
    let rows = ModelRc::new(VecModel::from(
        (0..4)
            .map(|i| TrackRow {
                title: format!("Song {i}").into(),
                artist: "Fixture band".into(),
                ..Default::default()
            })
            .collect::<Vec<_>>(),
    ));
    ui.set_detail_rows(rows.clone());
    ui.set_rows(rows);
    let selected = Rc::new(Cell::new(-1));
    let d = selected.clone();
    ui.on_select_detail_track(move |i| d.set(i));
    let q = selected.clone();
    ui.on_select_track(move |i| q.set(i));
    ui.show().unwrap();
    let toggles = Rc::new(Cell::new(0));
    let seen = toggles.clone();
    ui.on_toggle_pause(move || seen.set(seen.get() + 1));
    ui.set_current_index(-1);
    draw(&window, 1140, "keyboard-transport");
    let press = |key: &str| {
        for event in [
            WindowEvent::KeyPressed { text: key.into() },
            WindowEvent::KeyPressRepeated { text: key.into() },
            WindowEvent::KeyReleased { text: key.into() },
        ] {
            ui.window().dispatch_event(event);
        }
    };
    press(" ");
    assert_eq!(toggles.get(), 0);
    ui.set_current_index(0);
    press(" ");
    assert_eq!(toggles.get(), 1);
    let seeks = Rc::new(Cell::new(None));
    let captured = seeks.clone();
    ui.on_seek(move |position| captured.set(Some(position)));
    ui.set_duration(60.0);
    ui.set_position(4.0);
    press("j");
    assert_eq!(seeks.take(), Some(0.0));
    ui.set_position(55.0);
    press("l");
    assert_eq!(seeks.take(), Some(60.0));
    ui.set_settings_open(true);
    draw(&window, 1140, "settings-keyboard-focus");
    press(" ");
    assert_eq!(toggles.get(), 1);
    ui.set_settings_open(false);
    draw(&window, 1140, "search-keyboard-focus");
    click(&ui, 340.0, 32.0);
    press(" ");
    press("j");
    assert_eq!(toggles.get(), 1);
    assert!(ui.get_source_input().contains(' '));
    assert!(ui.get_source_input().contains('j'));
    assert_eq!(seeks.get(), None);
    ui.set_current_index(3);
    ui.set_autoplay_enabled(true);
    ui.set_account_verified(true);
    assert!(
        !ui.get_can_skip(),
        "Autoplay cannot extend a local-file queue"
    );
    ui.set_has_radio_seed(true);
    assert!(ui.get_can_skip(), "YouTube Music can extend its queue");
    ui.set_has_radio_seed(false);
    ui.set_account_verified(false);
    for width in [650, 1140] {
        for &light in crate::support::themes() {
            ui.set_light_mode(light);
            ui.set_detail_open(true);
            ui.set_queue_open(false);
            ui.set_settings_open(false);
            ui.set_detail_title("Test playlist".into());
            draw(&window, width, "playlist-before-filter");
            ui.set_detail_filter("Song 2".into());
            ui.set_detail_matches(ModelRc::new(VecModel::from(vec![2])));
            draw(&window, width, "playlist-filter");
            selected.set(-1);
            for y in (210..450).step_by(5) {
                click(&ui, 300.0, y as f32);
                if selected.get() >= 0 {
                    break;
                }
            }
            assert_eq!(
                selected.get(),
                2,
                "Filtered playlist selected the wrong source row"
            );
            ui.set_detail_open(false);
            ui.set_queue_open(true);
            ui.set_current_index(0);
            ui.set_queue_filter("Song 2".into());
            ui.set_queue_matches(ModelRc::new(VecModel::from(vec![2])));
            draw(&window, width, "queue-filter");
            selected.set(-1);
            for y in (160..470).step_by(5) {
                click(&ui, width as f32 - 170.0, y as f32);
                if selected.get() >= 0 {
                    break;
                }
            }
            assert_eq!(
                selected.get(),
                2,
                "Filtered queue selected the wrong source row"
            );
            ui.set_queue_filter("".into());
            ui.set_queue_open(false);
            // A failed song keeps its title in the player, as in the app.
            ui.set_source_input("".into());
            ui.set_track_title("Synthetic failed song".into());
            ui.set_track_artist("Fixture artist".into());
            ui.set_paused(true);
            ui.set_position(0.0);
            // The app's message when no specific cause is known.
            ui.set_error_message(
                "Couldn't play this song. Retry it, or skip to the next song.".into(),
            );
            ui.set_error_retryable(true);
            ui.set_playback_error_action("Retry song".into());
            let skipped = Rc::new(Cell::new(false));
            let capture = skipped.clone();
            ui.on_skip_error(move || capture.set(true));
            draw(&window, width, "recovery-actions");
            for y in (85..185).step_by(5) {
                for x in ((width as usize - 190)..(width as usize - 30)).step_by(10) {
                    click(&ui, x as f32, y as f32);
                    if skipped.get() {
                        break;
                    }
                }
                if skipped.get() {
                    break;
                }
            }
            assert!(skipped.get(), "Skip recovery action was not reachable");
            ui.set_error_message("".into());
            ui.set_playback_error_action("".into());
        }
    }
}

#[test]
fn wheel_over_the_volume_slider_changes_the_volume() {
    let (window, ui) = app();
    ui.set_volume(50.0);
    ui.set_volume_step_index(2);
    let weak = ui.as_weak();
    ui.on_change_volume(move |value| weak.unwrap().set_volume(value));
    ui.show().unwrap();
    let scroll = |x: f32, y: f32, delta_y: f32| {
        ui.window().dispatch_event(WindowEvent::PointerScrolled {
            position: slint::LogicalPosition::new(x, y),
            delta_x: 0.0,
            delta_y,
        });
    };
    for (mini, width, height, x) in [(false, 1140, 800, 1085.0), (true, 700, 166, 615.0)] {
        ui.set_collapsed(mini);
        ui.set_volume(50.0);
        ui.set_bit_perfect(false);
        snapshot(&window, width, height, &format!("volume-wheel-{width}"));
        // The slider is the only control in its column that takes the wheel.
        let y = (height - 120..height)
            .step_by(4)
            .map(|y| y as f32)
            .find(|&y| {
                scroll(x, y, 60.0);
                ui.get_volume() != 50.0
            })
            .unwrap_or_else(|| panic!("{width}: no wheel over the volume slider"));
        ui.set_volume(50.0);
        scroll(x, y, 60.0);
        assert_eq!(ui.get_volume(), 55.0, "{width}: up");
        scroll(x, y, -60.0);
        scroll(x, y, -60.0);
        assert_eq!(ui.get_volume(), 45.0, "{width}: down");
        ui.set_volume(98.0);
        scroll(x, y, 60.0);
        assert_eq!(ui.get_volume(), 100.0, "{width}: the top is 100%");
        // Bit-perfect output leaves the volume to the device.
        ui.set_bit_perfect(true);
        scroll(x, y, -60.0);
        assert_eq!(ui.get_volume(), 100.0, "{width}: locked");
    }
}

#[test]
fn a_playlist_page_copies_its_link_only_when_it_has_one() {
    let (window, ui) = app();
    ui.set_detail_open(true);
    ui.set_detail_title("Late night focus".into());
    ui.set_detail_has_cover(true);
    ui.set_detail_rows(ModelRc::new(VecModel::from(vec![TrackRow {
        title: "Song".into(),
        ..Default::default()
    }])));
    let pressed = Rc::new(Cell::new(""));
    let seen = pressed.clone();
    ui.on_play_detail(move || seen.set("play"));
    let seen = pressed.clone();
    ui.on_shuffle_detail(move || seen.set("shuffle"));
    let seen = pressed.clone();
    ui.on_copy_detail_link(move || seen.set("copy"));
    ui.show().unwrap();
    // Every action in the header's button row, from left to right.
    let actions = |name: &str| {
        draw(&window, 1140, name);
        let mut found = Vec::new();
        for y in (180..380).step_by(12) {
            for x in (420..900).step_by(12) {
                pressed.set("");
                click(&ui, x as f32, y as f32);
                if !pressed.get().is_empty() && !found.contains(&pressed.get()) {
                    found.push(pressed.get());
                }
            }
            if !found.is_empty() {
                break;
            }
        }
        found
    };
    assert_eq!(actions("playlist-without-link"), ["play", "shuffle"]);
    ui.set_detail_linkable(true);
    assert_eq!(actions("playlist-with-link"), ["play", "shuffle", "copy"]);
}

#[test]
fn the_sidebar_reports_which_playlists_are_on_screen() {
    let (window, ui) = app();
    ui.set_account_connected(true);
    ui.set_library_playlists(ModelRc::new(VecModel::from(
        (0..100)
            .map(|i| PlaylistRow {
                title: format!("Playlist {i}").into(),
                ..Default::default()
            })
            .collect::<Vec<_>>(),
    )));
    ui.set_sidebar_playlist_count(100);
    ui.show().unwrap();
    draw(&window, 1140, "sidebar-top");
    assert!(ui.get_sidebar_artwork_visible());
    let height = ui.get_sidebar_artwork_height();
    assert!((100.0..800.0).contains(&height), "{height}");
    ui.window().dispatch_event(WindowEvent::PointerScrolled {
        position: slint::LogicalPosition::new(90.0, 600.0),
        delta_x: 0.0,
        delta_y: -520.0,
    });
    draw(&window, 1140, "sidebar-scrolled");
    assert_eq!(ui.get_sidebar_artwork_y(), -520.0);
    // Nothing to load while the list is not on screen.
    ui.set_compact_mode(true);
    assert!(!ui.get_sidebar_artwork_visible());
}
