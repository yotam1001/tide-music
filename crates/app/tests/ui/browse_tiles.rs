//! Render the actual cover layout and exercise its source indices at breakpoints.
//! Synthetic review fixtures only; no account, network, or audio engine.
use crate::harness::{app, click, snapshot};
use slint::platform::software_renderer::MinimalSoftwareWindow;
use slint::{ComponentHandle, ModelRc, VecModel};
use std::{cell::Cell, rc::Rc};
use tide_music::*;
#[path = "../../src/browse_layout.rs"]
mod browse_layout;

fn render(window: &MinimalSoftwareWindow, width: u32, light: bool, name: &str) {
    snapshot(window, width, 800, &format!("tiles-{name}-{width}-{light}"));
}

#[test]
fn cover_grid_and_list_preserve_playlist_actions() {
    let (window, ui) = app();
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
            ui.set_library_grid(false);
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
