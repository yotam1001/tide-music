//! Native layout and input checks without a desktop, account, or audio engine.
use slint::platform::{
    software_renderer::{MinimalSoftwareWindow, RepaintBufferType},
    Key, PointerEventButton, WindowEvent,
};
use slint::{ComponentHandle, LogicalPosition, PhysicalSize, Rgb8Pixel};
use std::{cell::Cell, rc::Rc};
use tide_music::*;

struct TestPlatform(Rc<MinimalSoftwareWindow>);
impl slint::platform::Platform for TestPlatform {
    fn create_window_adapter(
        &self,
    ) -> Result<Rc<dyn slint::platform::WindowAdapter>, slint::PlatformError> {
        Ok(self.0.clone())
    }
}
fn draw(window: &MinimalSoftwareWindow, width: u32, height: u32) -> Vec<Rgb8Pixel> {
    window.set_size(PhysicalSize::new(width, height));
    let mut pixels = vec![Rgb8Pixel::default(); (width * height) as usize];
    for _ in 0..3 {
        slint::platform::update_timers_and_animations();
        window.request_redraw();
        window.draw_if_needed(|renderer| {
            renderer.render(&mut pixels, width as usize);
        });
    }
    pixels
}
fn export(name: &str, width: u32, height: u32, pixels: &[Rgb8Pixel]) {
    if let Some(folder) = std::env::var_os("TIDE_UI_REVIEW_DIR") {
        let folder = std::path::PathBuf::from(folder);
        std::fs::create_dir_all(&folder).unwrap();
        let bytes = pixels.iter().flat_map(|p| [p.r, p.g, p.b]).collect();
        image::RgbImage::from_raw(width, height, bytes)
            .unwrap()
            .save(folder.join(format!("{name}.png")))
            .unwrap();
    }
}
/// Left edge of page content: navigation width plus the page padding.
fn content_left(ui: &AppWindow, width: u32, height: u32) -> f32 {
    let nav = if width < 900 {
        ui.global::<LayoutMetrics>().get_navigation_narrow()
    } else {
        ui.global::<LayoutMetrics>().get_navigation_wide()
    };
    nav + if height >= 650 { 28.0 } else { 18.0 }
}

// Settings fills the page beside its category list, centred on wide windows.
// Returns where to click for the Appearance category and the Light card,
// with the Dark and Light cards splitting the theme row.
fn appearance_targets(ui: &AppWindow, width: u32) -> ((f32, f32), (f32, f32)) {
    let width = width as f32;
    let metrics = ui.global::<LayoutMetrics>();
    let rail = metrics.get_navigation_wide();
    let page = (width - rail).min(1040.0);
    let left = rail + (width - rail - page) / 2.0 + 40.0;
    let right = left + page - 80.0;
    // The group's title column folds away on narrow windows.
    let cards = left + if width >= 1040.0 { 248.0 } else { 32.0 };
    let folded = if width >= 1040.0 { 0.0 } else { 38.0 };
    let y = 64.0 + 52.0 + metrics.get_cover_side() + 48.0 + 16.0 + 80.0 + folded;
    ((100.0, 318.0), (cards + (right - 24.0 - cards) * 0.75, y))
}
fn click(ui: &AppWindow, x: f32, y: f32) {
    let position = LogicalPosition::new(x, y);
    ui.window()
        .dispatch_event(WindowEvent::PointerMoved { position });
    ui.window().dispatch_event(WindowEvent::PointerPressed {
        position,
        button: PointerEventButton::Left,
    });
    ui.window().dispatch_event(WindowEvent::PointerReleased {
        position,
        button: PointerEventButton::Left,
    });
}
fn key(ui: &AppWindow, value: Key) {
    let text: slint::SharedString = value.into();
    ui.window()
        .dispatch_event(WindowEvent::KeyPressed { text: text.clone() });
    ui.window()
        .dispatch_event(WindowEvent::KeyReleased { text });
}
fn tracks() -> slint::ModelRc<TrackRow> {
    Rc::new(slint::VecModel::from(vec![
        TrackRow {
            title: "A Quiet Sun".into(),
            artist: "True North".into(),
            artist_enabled: true,
            duration: "4:21".into(),
            ..Default::default()
        },
        TrackRow {
            title: "Hollow Coast".into(),
            artist: "Echo Frame".into(),
            duration: "3:36".into(),
            ..Default::default()
        },
        TrackRow {
            title: "Still Here".into(),
            artist: "Maris".into(),
            duration: "3:52".into(),
            recommended: true,
            ..Default::default()
        },
    ]))
    .into()
}

#[test]
fn settings_theme_account_and_song_menu_remain_independent() {
    let window = MinimalSoftwareWindow::new(RepaintBufferType::NewBuffer);
    slint::platform::set_platform(Box::new(TestPlatform(window.clone()))).unwrap();
    let ui = AppWindow::new().unwrap();
    ui.set_app_version(env!("CARGO_PKG_VERSION").into());
    // With nothing playing the window keeps Tide's own colours, tint or not.
    ui.set_tint_window(true);
    ui.set_current_index(-1);
    ui.set_track_title("Nothing playing".into());
    ui.show().unwrap();
    let idle = draw(&window, 1140, 800);
    ui.set_tint_window(false);
    assert_eq!(
        idle,
        draw(&window, 1140, 800),
        "an empty queue tinted the window"
    );
    // From here on, compare that palette rather than one tinted by a song.
    ui.set_rows(tracks());
    ui.set_current_index(0);
    ui.set_track_title("A Quiet Sun".into());
    ui.set_track_artist("True North".into());
    ui.set_paused(true);
    ui.set_autoplay_enabled(true);
    ui.set_duration(261.0);
    ui.set_position(78.0);
    ui.set_volume(36.0);
    ui.set_search_rows(tracks());
    ui.set_recommendations(
        Rc::new(slint::VecModel::from(
            [
                ("A Quiet Sun", "True North", "song"),
                ("Hollow Coast", "Echo Frame", "song"),
                ("Your evening mix", "A mix for you", "playlist"),
                ("Still Here", "Maris", "song"),
                ("Drift", "Nova Wells", "song"),
                ("Open Water", "True North", "song"),
                ("Midnight Geometry", "Echo Frame", "song"),
                ("Glass Horizon", "Maris", "song"),
            ]
            .into_iter()
            .enumerate()
            .map(|(index, (title, subtitle, kind))| RecommendationRow {
                id: format!("sample-{index}").into(),
                title: title.into(),
                subtitle: subtitle.into(),
                kind: kind.into(),
                ..Default::default()
            })
            .collect::<Vec<_>>(),
        ))
        .into(),
    );
    ui.set_account_connected(true);
    ui.set_home_browse_rows(
        Rc::new(slint::VecModel::from(vec![
            HomeBrowseRow {
                start: 0,
                count: 4,
                title: "Listen again".into(),
                layout: "tiles".into(),
            },
            HomeBrowseRow {
                start: 4,
                count: 4,
                title: "Songs for you".into(),
                layout: "compact".into(),
            },
        ]))
        .into(),
    );
    ui.set_account_verified(true);
    ui.set_account_name("Sample listener".into());
    let weak = ui.as_weak();
    ui.on_switch_mode(move || {
        let ui = weak.upgrade().unwrap();
        ui.set_light_mode(!ui.get_light_mode());
    });
    let weak = ui.as_weak();
    ui.on_toggle_compact(move || {
        let ui = weak.upgrade().unwrap();
        ui.set_compact_mode(!ui.get_compact_mode());
    });
    let queue_action = Rc::new(Cell::new(None));
    let capture = queue_action.clone();
    ui.on_queue_search_track(move |index, next| capture.set(Some((index, next))));
    let radio_action = Rc::new(Cell::new(None));
    let capture = radio_action.clone();
    ui.on_start_track_radio(move |source, index| capture.set(Some((source, index))));

    ui.show().unwrap();
    let without_status = draw(&window, 1140, 800);
    ui.set_status_text("Playing".into());
    assert!(
        draw(&window, 1140, 800) == without_status,
        "routine playback status must not add a strip or shift the layout"
    );

    ui.set_account_connected(false);
    ui.set_account_verified(false);
    let idle = draw(&window, 1140, 800);
    ui.window().dispatch_event(WindowEvent::PointerMoved {
        position: LogicalPosition::new(1058.0, 32.0),
    });
    assert_ne!(
        draw(&window, 1140, 800),
        idle,
        "settings control needs hover feedback"
    );
    assert!(!ui.get_settings_open(), "hover must not open Settings");
    click(&ui, 1058.0, 32.0);
    assert!(
        ui.get_settings_open(),
        "Settings must work without an account"
    );
    key(&ui, Key::Escape);
    click(&ui, 1104.0, 32.0);
    assert!(ui.get_account_open(), "Profile icon must open Account");
    assert!(!ui.get_settings_open(), "Account must not reopen Settings");
    key(&ui, Key::Escape);
    ui.set_account_connected(true);
    ui.set_account_verified(true);

    for (width, height) in [(1536, 1024), (1140, 800), (780, 720), (650, 420)] {
        ui.set_account_open(false);
        ui.set_settings_open(false);
        ui.set_search_open(false);
        ui.set_light_mode(false);
        export(
            &format!("home-{width}"),
            width,
            height,
            &draw(&window, width, height),
        );
        // The theme lives in Settings > Appearance: reachable without an
        // account or resizing, and it does not close the panel.
        if height >= 700 {
            click(&ui, width as f32 - 82.0, 32.0);
            assert!(
                ui.get_settings_open(),
                "Settings is inaccessible at {width}"
            );
            let (category, light_card) = appearance_targets(&ui, width);
            draw(&window, width, height);
            click(&ui, category.0, category.1);
            assert_eq!(ui.get_settings_page(), SettingsPage::Appearance);
            draw(&window, width, height);
            click(&ui, light_card.0, light_card.1);
            assert!(
                ui.get_light_mode(),
                "Settings theme control is inaccessible at {width}"
            );
            assert!(ui.get_settings_open() && !ui.get_account_open());
            key(&ui, Key::Escape);
        } else {
            ui.invoke_switch_mode();
        }
        assert!(ui.get_light_mode() && !ui.get_settings_open() && !ui.get_account_open());
        assert_eq!(window.size(), PhysicalSize::new(width, height));
        assert!(!ui.get_compact_mode());
        export(
            &format!("home-light-{width}"),
            width,
            height,
            &draw(&window, width, height),
        );

        click(&ui, width as f32 - 82.0, 32.0);
        assert!(
            ui.get_settings_open(),
            "Settings must be a top-level control"
        );
        export(
            &format!("settings-light-{width}"),
            width,
            height,
            &draw(&window, width, height),
        );
        key(&ui, Key::Escape);
        assert!(!ui.get_settings_open(), "Escape must close Settings");
        draw(&window, width, height);
        click(&ui, width as f32 - 36.0, 32.0);
        assert!(
            ui.get_account_open(),
            "header Account entry is inaccessible at {width}"
        );
        assert!(!ui.get_settings_open());
        export(
            &format!("account-{width}"),
            width,
            height,
            &draw(&window, width, height),
        );
        // Opening Settings must retire account UI, not stack two panels.
        ui.set_settings_open(true);
        draw(&window, width, height);
        assert!(!ui.get_account_open());
        ui.set_settings_open(false);
        draw(&window, width, height);
    }

    ui.set_account_connected(false);
    ui.set_account_verified(false);
    ui.set_account_name("".into());
    ui.set_account_open(true);
    export("account-disconnected", 1140, 800, &draw(&window, 1140, 800));
    ui.set_account_open(false);
    ui.set_account_connected(true);
    ui.set_account_verified(true);
    ui.set_account_name("Sample listener".into());

    ui.set_light_mode(false);
    ui.set_search_open(true);
    let before = draw(&window, 1140, 800);
    click(&ui, 1107.0, 414.0);
    let menu = draw(&window, 1140, 800);
    export("song-menu-dark", 1140, 800, &menu);
    assert_ne!(menu, before, "song action did not display a menu");
    assert_eq!(
        // Six items no longer fit below this row, so the menu opens upward.
        menu[300 * 1140 + 900],
        Rgb8Pixel {
            r: 29,
            g: 33,
            b: 40
        },
        "dark popup must use Tide's raised surface, not an OS menu theme"
    );
    ui.set_light_mode(true);
    let light_menu = draw(&window, 1140, 800);
    export("song-menu-light", 1140, 800, &light_menu);
    assert_eq!(
        light_menu[300 * 1140 + 900],
        Rgb8Pixel {
            r: 244,
            g: 237,
            b: 229
        },
        "open popup must follow Tide's light raised surface"
    );
    ui.set_light_mode(false);
    draw(&window, 1140, 800);

    // Opening actions must not move the next song or grow the original row.
    for y in 269..324 {
        let range = y * 1140 + 190..y * 1140 + 600;
        assert_eq!(
            &menu[range.clone()],
            &before[range],
            "song menu displaced the list"
        );
    }
    key(&ui, Key::Escape);
    draw(&window, 1140, 800);
    assert!(
        queue_action.get().is_none(),
        "dismissal must not queue a track"
    );
    click(&ui, 1107.0, 414.0);
    draw(&window, 1140, 800);
    click(&ui, 400.0, 420.0);
    let dismissed = draw(&window, 1140, 800);
    for y in 269..324 {
        let range = y * 1140 + 850..y * 1140 + 1020;
        assert_eq!(
            &dismissed[range.clone()],
            &before[range],
            "outside click did not dismiss the menu"
        );
    }
    assert!(queue_action.get().is_none());
    click(&ui, 1107.0, 414.0);
    draw(&window, 1140, 800);
    key(&ui, Key::DownArrow);
    key(&ui, Key::Return);
    draw(&window, 1140, 800);
    assert_eq!(
        queue_action.get(),
        Some((0, true)),
        "keyboard menu action must target the selected song"
    );
    for &light in crate::support::themes() {
        ui.set_light_mode(light);
        draw(&window, 1140, 800);
        click(&ui, 1107.0, 414.0);
        draw(&window, 1140, 800);
        key(&ui, Key::DownArrow);
        key(&ui, Key::DownArrow);
        key(&ui, Key::Return);
        draw(&window, 1140, 800);
        assert_eq!(
            queue_action.get(),
            Some((0, false)),
            "Add to queue must target this search row"
        );
        click(&ui, 1107.0, 414.0);
        draw(&window, 1140, 800);
        // Radio is the third item; playlist saving now follows it.
        key(&ui, Key::DownArrow);
        key(&ui, Key::DownArrow);
        key(&ui, Key::DownArrow);
        key(&ui, Key::Return);
        draw(&window, 1140, 800);
        assert_eq!(
            radio_action.get(),
            Some((2, 0)),
            "Radio must target the search song, not the queue"
        );
        radio_action.set(None);
    }
    ui.set_light_mode(false);
    ui.set_search_open(false);
    ui.set_queue_open(true);
    export("queue-dark", 1140, 800, &draw(&window, 1140, 800));
    ui.set_light_mode(true);
    export("queue-light", 1140, 800, &draw(&window, 1140, 800));
    ui.set_queue_open(false);
    // Pinned entries must work even when no saved playlists or Home cards exist.
    let supermix_opens = Rc::new(Cell::new(0));
    let capture = supermix_opens.clone();
    ui.on_open_supermix(move || capture.set(capture.get() + 1));
    let saved_home = ui.get_recommendations();
    ui.set_recommendations(Rc::new(slint::VecModel::<RecommendationRow>::default()).into());
    ui.set_library_open(true);
    for (width, height, light) in [(1140, 800, false), (780, 720, true), (650, 420, false)] {
        ui.set_light_mode(light);
        let pixels = draw(&window, width, height);
        export(&format!("library-supermix-{width}"), width, height, &pixels);
        // The Library search row (48px) sits above the Supermix and Liked tiles.
        let before = supermix_opens.get();
        click(&ui, content_left(&ui, width, height) + 30.0, 240.0);
        assert_eq!(
            supermix_opens.get(),
            before + 1,
            "My Supermix is out of reach at {width}x{height}"
        );
    }
    assert_eq!(
        supermix_opens.get(),
        3,
        "My Supermix stays reachable in Library at every window size"
    );
    ui.set_account_connected(false);
    draw(&window, 650, 420);
    click(&ui, content_left(&ui, 650, 420) + 30.0, 205.0);
    assert_eq!(
        supermix_opens.get(),
        3,
        "Disconnected Supermix must not send a request"
    );
    ui.set_account_connected(true);
    ui.set_recommendations(saved_home);
    ui.set_light_mode(true);
    ui.set_library_playlists(
        Rc::new(slint::VecModel::from(vec![
            PlaylistRow {
                id: "demo-focus".into(),
                title: "Late night focus".into(),
                subtitle: "18 tracks".into(),
                ..Default::default()
            },
            PlaylistRow {
                id: "demo-chill".into(),
                title: "Game night".into(),
                subtitle: "24 tracks".into(),
                ..Default::default()
            },
            PlaylistRow {
                id: "demo-ambient".into(),
                title: "Open water".into(),
                subtitle: "12 tracks".into(),
                ..Default::default()
            },
        ]))
        .into(),
    );
    ui.set_library_open(true);
    export("library-light", 1140, 800, &draw(&window, 1140, 800));
    ui.set_light_mode(false);
    export("library", 1140, 800, &draw(&window, 1140, 800));
    ui.set_compact_mode(true);
    export("compact-library", 780, 720, &draw(&window, 780, 720));
    ui.set_library_open(false);
    ui.set_queue_open(true);
    export("compact-queue", 780, 720, &draw(&window, 780, 720));
    ui.set_queue_open(false);
    ui.set_compact_mode(false);
    ui.set_search_open(true);
    export("search", 1140, 800, &draw(&window, 1140, 800));
    ui.set_search_open(false);
    ui.set_detail_open(true);
    ui.set_detail_title("Late night focus".into());
    ui.set_detail_rows(tracks());
    ui.set_detail_playlist_known(true);
    let playlist_action = Rc::new(Cell::new(None));
    let capture = playlist_action.clone();
    ui.on_play_detail(move || capture.set(Some("play")));
    let capture = playlist_action.clone();
    ui.on_shuffle_detail(move || capture.set(Some("shuffle")));
    let capture = playlist_action.clone();
    ui.on_refresh_detail_playlist(move || capture.set(Some("refresh")));
    export("playlist-detail", 1140, 800, &draw(&window, 1140, 800));
    for (offset, action) in [(46.0, "play"), (90.0, "shuffle"), (134.0, "refresh")] {
        click(
            &ui,
            ui.global::<LayoutMetrics>().get_navigation_wide() + offset,
            200.0,
        );
        assert_eq!(
            playlist_action.get(),
            Some(action),
            "Playlist icon hit target"
        );
    }
    ui.set_light_mode(true);
    export(
        "playlist-detail-light",
        1140,
        800,
        &draw(&window, 1140, 800),
    );
    ui.set_light_mode(false);
    ui.set_detail_playlist_known(false);
    ui.set_detail_is_artist(true);
    ui.set_detail_title("True North".into());
    ui.set_detail_note("Top songs from YouTube Music".into());
    ui.set_track_artist_enabled(true);
    ui.set_audio_quality("Opus · ~160 kbps · 48 kHz".into());
    export("artist-top-songs", 1140, 800, &draw(&window, 1140, 800));
    ui.set_light_mode(true);
    export("artist-light-minimum", 650, 420, &draw(&window, 650, 420));
    ui.set_light_mode(false);
    ui.set_artist_choices(
        Rc::new(slint::VecModel::from(vec![
            ArtistRow {
                id: "UC1234567890123456789012".into(),
                name: "True North".into(),
            },
            ArtistRow {
                id: "UCabcdefghijklmnopqrstuv".into(),
                name: "Guest artist".into(),
            },
        ]))
        .into(),
    );
    let chosen = Rc::new(Cell::new(None));
    let capture = chosen.clone();
    ui.on_choose_artist(move |index| capture.set(Some(index)));
    ui.set_artist_picker_open(true);
    export("artist-choice", 650, 420, &draw(&window, 650, 420));
    click(&ui, 568.0, 32.0);
    click(&ui, 614.0, 32.0);
    assert!(
        !ui.get_settings_open() && !ui.get_account_open(),
        "artist picker must not stack settings/account panels"
    );
    key(&ui, Key::DownArrow);
    key(&ui, Key::Return);
    assert_eq!(
        chosen.get(),
        Some(1),
        "artist choice must support keyboard navigation"
    );
    let back = Rc::new(Cell::new(false));
    let capture = back.clone();
    ui.on_back_detail(move || capture.set(true));
    key(&ui, Key::Escape);
    assert!(back.get(), "Escape must return to the previous view");
    ui.set_artist_picker_open(false);
    ui.set_detail_is_artist(false);
    ui.set_detail_open(false);
    ui.set_settings_open(true);
    ui.set_shortcut_toggle("Ctrl+Alt+P".into());
    ui.set_shortcut_next("Ctrl+Alt+N".into());
    ui.set_shortcut_previous("Ctrl+Alt+B".into());
    let weak = ui.as_weak();
    ui.on_toggle_media_controls(move || {
        let ui = weak.upgrade().unwrap();
        ui.set_media_controls_enabled(!ui.get_media_controls_enabled());
    });
    // Media keys sit on the Controls page, under the shortcuts. The sheet is
    // centred, so it starts at y=250 in this tall window. Rows follow the
    // platform font, so find the switch by its effect.
    ui.set_settings_page(SettingsPage::Controls);
    draw(&window, 1140, 1200);
    for y in (600..720).step_by(4) {
        click(&ui, 970.0, y as f32);
        if !ui.get_media_controls_enabled() {
            break;
        }
    }
    assert!(!ui.get_media_controls_enabled());
    assert_eq!(ui.get_shortcut_toggle(), "Ctrl+Alt+P");
    assert_eq!(ui.get_shortcut_next(), "Ctrl+Alt+N");
    assert_eq!(ui.get_shortcut_previous(), "Ctrl+Alt+B");
    export(
        "gaming-controls-dark",
        1140,
        1200,
        &draw(&window, 1140, 1200),
    );
    ui.set_light_mode(true);
    export("gaming-controls-light", 780, 720, &draw(&window, 780, 720));
    ui.set_settings_open(false);
    ui.set_collapsed(true);
    export("collapsed", 700, 132, &draw(&window, 700, 132));
    ui.set_collapsed(false);
    export("restored", 1140, 800, &draw(&window, 1140, 800));
    ui.set_native_login_available(true);
    ui.set_account_verified(true);
    ui.set_account_status("".into());
    ui.set_account_open(true);
    let login_calls = Rc::new(Cell::new(0));
    let n = login_calls.clone();
    ui.on_native_sign_in(move || n.set(n.get() + 1));
    let cancelled = Rc::new(Cell::new(false));
    let n = cancelled.clone();
    ui.on_cancel_native_sign_in(move || n.set(true));
    export("account-native-login", 1140, 800, &draw(&window, 1140, 800));
    // The sign-in action sits at the right of the account card.
    click(&ui, 970.0, 239.0);
    assert_eq!(
        login_calls.get(),
        1,
        "Native sign-in must use its own callback"
    );
    ui.set_native_login_busy(true);
    draw(&window, 1140, 800);
    click(&ui, 970.0, 224.0);
    assert_eq!(login_calls.get(), 1, "Do not launch a second login helper");
    click(&ui, 970.0, 260.0);
    assert!(
        cancelled.get(),
        "Temporary native sign-in must have a cancel action"
    );
}
