//! Render the actual cover layout and exercise its source indices at breakpoints.
//! Synthetic review fixtures only; no account, network, or audio engine.
use slint::platform::{
    software_renderer::{MinimalSoftwareWindow, RepaintBufferType},
    PointerEventButton, WindowEvent,
};
use slint::{ComponentHandle, LogicalPosition, ModelRc, PhysicalSize, Rgb8Pixel, VecModel};
use std::{cell::Cell, rc::Rc};
use tide_music::*;
#[path = "../../src/browse_layout.rs"]
mod browse_layout;

struct Platform(Rc<MinimalSoftwareWindow>);
impl slint::platform::Platform for Platform {
    fn create_window_adapter(
        &self,
    ) -> Result<Rc<dyn slint::platform::WindowAdapter>, slint::PlatformError> {
        Ok(self.0.clone())
    }
}
fn render(window: &MinimalSoftwareWindow, width: u32, light: bool, name: &str) {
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
        let bytes = pixels.iter().flat_map(|p| [p.r, p.g, p.b]).collect();
        image::RgbImage::from_raw(width, 800, bytes)
            .unwrap()
            .save(dir.join(format!("tiles-{name}-{width}-{light}.png")))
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
fn cover_grid_and_list_preserve_playlist_actions() {
    let window = MinimalSoftwareWindow::new(RepaintBufferType::NewBuffer);
    slint::platform::set_platform(Box::new(Platform(window.clone()))).unwrap();
    let ui = AppWindow::new().unwrap();
    ui.set_account_connected(true);
    ui.set_account_verified(true);
    ui.set_recommendations(ModelRc::new(VecModel::from(
        (0..12)
            .map(|i| RecommendationRow {
                cover_variant: i % 4,
                title: format!("Song {i} with a long title for clipping").into(),
                subtitle: "Artist with a long name".into(),
                kind: if i == 1 { "playlist" } else { "song" }.into(),
                ..Default::default()
            })
            .collect::<Vec<_>>(),
    )));
    ui.set_library_playlists(ModelRc::new(VecModel::from(
        (0..12)
            .map(|i| PlaylistRow {
                cover_variant: i % 4,
                title: format!("Playlist {i}").into(),
                subtitle: "A collection from your library".into(),
                ..Default::default()
            })
            .collect::<Vec<_>>(),
    )));
    let selected = Rc::new(Cell::new((-1, -1)));
    let capture = selected.clone();
    ui.on_select_library_playlist(move |i| capture.set((1, i)));
    let capture = selected.clone();
    ui.on_open_supermix(move || capture.set((2, 0)));
    let capture = selected.clone();
    ui.on_play_liked(move || capture.set((2, 1)));
    let weak = ui.as_weak();
    ui.on_toggle_library_view(move || {
        let u = weak.upgrade().unwrap();
        u.set_library_grid(!u.get_library_grid());
    });
    ui.show().unwrap();
    for width in [650, 1140] {
        for &light in crate::support::themes() {
            ui.set_light_mode(light);
            ui.set_library_open(false);
            ui.set_library_grid(true);
            render(&window, width, light, "home-initial");
            let columns = ui.get_home_columns();
            assert!(
                width < 1140 || columns >= 4,
                "Home retained a narrow screen's column count after resize"
            );
            let groups =
                browse_layout::home_groups(&vec!["Listen again".into(); 12], columns as usize);
            ui.set_home_browse_rows(ModelRc::new(VecModel::from(
                groups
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
                    .collect::<Vec<_>>(),
            )));
            render(&window, width, light, "home");
            let nav = if width < 900 {
                ui.global::<LayoutMetrics>().get_navigation_narrow()
            } else {
                ui.global::<LayoutMetrics>().get_navigation_wide()
            };
            let left = nav + 28.0;
            // The list ends 8px before the window edge and keeps 16px for its bar.
            let available = width as f32 - left - 8.0 - 16.0;
            ui.set_library_open(true);
            render(&window, width, light, "library-grid");
            let columns = ui.get_library_columns();
            let metrics = ui.global::<LayoutMetrics>();
            let (cover, tile) = (metrics.get_cover_side(), metrics.get_library_tile_height());
            let gap = ((available - columns as f32 * cover) / (columns - 1) as f32).max(8.0);
            // Title, tabs and, at these widths, the search field on its own row.
            let top = 234.0;
            // My Supermix and Liked Songs lead, then the playlists follow in order.
            for place in 0..columns * 2 {
                let (row, column) = (place / columns, place % columns);
                let y = top + row as f32 * tile + 30.0;
                if y > 700.0 {
                    break;
                }
                selected.set((-1, -1));
                click(&ui, left + column as f32 * (cover + gap) + 30.0, y);
                let expected = if place < 2 {
                    (2, place)
                } else {
                    (1, place - 2)
                };
                assert_eq!(
                    selected.get(),
                    expected,
                    "Library tile changed source index at width {width}"
                );
            }
            ui.invoke_toggle_library_view();
            assert!(!ui.get_library_grid());
            render(&window, width, light, "library-list");
            selected.set((-1, -1));
            click(
                &ui,
                left + 100.0,
                top + 2.0 * metrics.get_browse_row_height() + 32.0,
            );
            assert_eq!(
                selected.get(),
                (1, 0),
                "List view must keep the first playlist"
            );
        }
    }
}
