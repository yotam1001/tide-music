//! Exercise filtered actions and artwork using the real native UI bindings.
use slint::platform::{
    software_renderer::{MinimalSoftwareWindow, RepaintBufferType},
    PointerEventButton, WindowEvent,
};
use slint::{ComponentHandle, LogicalPosition, ModelRc, PhysicalSize, Rgb8Pixel, VecModel};
use std::{cell::Cell, rc::Rc};
use tide_music::*;
struct Platform(Rc<MinimalSoftwareWindow>);
impl slint::platform::Platform for Platform {
    fn create_window_adapter(
        &self,
    ) -> Result<Rc<dyn slint::platform::WindowAdapter>, slint::PlatformError> {
        Ok(self.0.clone())
    }
}
fn draw(window: &MinimalSoftwareWindow, width: u32, name: &str) {
    window.set_size(PhysicalSize::new(width, 800));
    let mut pixels = vec![Rgb8Pixel::default(); width as usize * 800];
    for _ in 0..3 {
        slint::platform::update_timers_and_animations();
        window.request_redraw();
        window.draw_if_needed(|r| {
            r.render(&mut pixels, width as usize);
        });
    }
    if let Some(dir) = std::env::var_os("TIDE_UI_REVIEW_DIR") {
        let dir = std::path::PathBuf::from(dir);
        std::fs::create_dir_all(&dir).unwrap();
        let bytes = pixels.into_iter().flat_map(|p| [p.r, p.g, p.b]).collect();
        image::RgbImage::from_raw(width, 800, bytes)
            .unwrap()
            .save(dir.join(format!("{name}-{width}.png")))
            .unwrap();
    }
}
fn click(ui: &AppWindow, x: f32, y: f32) {
    let position = LogicalPosition::new(x, y);
    for event in [
        WindowEvent::PointerMoved { position },
        WindowEvent::PointerPressed {
            position,
            button: PointerEventButton::Left,
        },
        WindowEvent::PointerReleased {
            position,
            button: PointerEventButton::Left,
        },
    ] {
        ui.window().dispatch_event(event);
    }
}
#[test]
fn filtered_playlist_and_queue_keep_absolute_indices_and_audio_has_its_own_page() {
    let window = MinimalSoftwareWindow::new(RepaintBufferType::NewBuffer);
    slint::platform::set_platform(Box::new(Platform(window.clone()))).unwrap();
    let ui = AppWindow::new().unwrap();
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
            ui.set_settings_open(true);
            ui.set_settings_page(SettingsPage::Audio);
            ui.set_audio_device_names(ModelRc::new(VecModel::from(vec![
                "System default".into(),
                "Headphones".into(),
            ])));
            ui.set_audio_status("Applies only to Tide".into());
            draw(&window, width, "audio-settings");
            ui.set_settings_open(false);
            draw(&window, width, "audio-settings-closed");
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
