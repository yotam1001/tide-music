//! Scrolling a long playlist while its covers load. Slint aborts with
//! "Recursion detected" when a layout depends on the scroll position it feeds,
//! which once crashed Tide on recaps and generated mixes.
use super::harness::{app, click, draw, export, key};
use slint::platform::{Key, WindowEvent};
use slint::{
    ComponentHandle, Image, LogicalPosition, Model, ModelRc, Rgb8Pixel, SharedPixelBuffer, VecModel,
};
use std::{cell::Cell, rc::Rc};
use tide_music::*;

const WIDTH: u32 = 1140;
const HEIGHT: u32 = 800;
const SONGS: usize = 1000;

fn cover(shade: usize) -> Image {
    let mut pixels = SharedPixelBuffer::<Rgb8Pixel>::new(42, 42);
    let shade = (shade % 200) as u8 + 40;
    pixels.make_mut_slice().fill(Rgb8Pixel::new(shade, 90, 160));
    Image::from_rgb8(pixels)
}

#[test]
fn a_long_playlist_scrolls_while_covers_arrive() {
    let (window, ui) = app();
    let songs = Rc::new(VecModel::from_iter((0..SONGS).map(|i| {
        TrackRow {
            key: format!("{i:011}").into(),
            // Generated lists mix scripts, line breaks and empty fields.
            title: [
                "Song",
                "夜に駆ける 🌙",
                "שיר\nבעברית",
                "",
                "A very long name ",
            ][i % 5]
                .into(),
            artist: if i % 7 == 0 { "" } else { "True North" }.into(),
            recommended: i % 3 == 0,
            ..Default::default()
        }
    })));
    let chosen = Rc::new(Cell::new(-1));
    let picked = chosen.clone();
    ui.on_select_detail_track(move |index| picked.set(index));
    ui.show().unwrap();

    // Every frame, covers finish for rows on screen and just outside it.
    let frame = |step: usize| {
        let row = ui.get_detail_row_height();
        let first = (-ui.get_detail_artwork_y() / row).max(0.0) as usize;
        for index in [first, first + step % 9, first + 12] {
            if let Some(mut song) = songs.row_data(index) {
                song.artwork = cover(index);
                songs.set_row_data(index, song);
            }
        }
        draw(&window, WIDTH, HEIGHT)
    };
    let wheel = |delta_y: f32| {
        let position = LogicalPosition::new(700.0, 600.0);
        ui.window().dispatch_event(WindowEvent::PointerScrolled {
            position,
            delta_x: 0.0,
            delta_y,
        });
        ui.window()
            .dispatch_event(WindowEvent::PointerMoved { position });
    };
    // A playlist, a generated mix and Liked Songs have different headers.
    for (navigation, has_cover) in [("", true), ("supermix", true), ("liked", false)] {
        ui.set_detail_open(false);
        frame(0);
        ui.set_detail_navigation(navigation.into());
        ui.set_detail_has_cover(has_cover);
        ui.set_detail_title("Long playlist".into());
        ui.set_detail_rows(ModelRc::from(songs.clone()));
        ui.set_detail_artwork_y(0.0);
        ui.set_detail_open(true);
        let top = frame(0);

        // Back and forth where the header collapses, then on into the list.
        for step in 0..24 {
            wheel(if step % 4 < 2 { -60.0 } else { 60.0 });
            frame(step);
        }
        for step in 0..12 {
            wheel(-340.0);
            frame(step);
        }
        assert!(ui.get_detail_artwork_y() < -3000.0, "{navigation}: stuck");

        // Jumps, as from dragging the scroll bar, down to the last song.
        let end = -(SONGS as f32) * ui.get_detail_row_height();
        for (step, part) in [0.5, 0.1, 0.9, 0.3, 1.0].into_iter().enumerate() {
            ui.set_detail_artwork_y(end * part);
            frame(step);
        }
        for step in 0..6 {
            wheel(-2000.0);
            frame(step);
        }
        let bottom = frame(0);
        export(
            &format!("long-playlist-end-{navigation}"),
            WIDTH,
            HEIGHT,
            &bottom,
        );
        chosen.set(-1);
        click(&ui, 600.0, 600.0);
        let last = SONGS as i32 - 10..SONGS as i32;
        assert!(last.contains(&chosen.get()), "{navigation}: {chosen:?}");

        // A filter applied here shows its first match and keeps its identity.
        ui.set_detail_filter("night".into());
        ui.set_detail_matches(ModelRc::new(VecModel::from_iter(
            (0..SONGS as i32).step_by(40),
        )));
        ui.set_detail_artwork_y(0.0);
        frame(1);
        wheel(-900.0);
        frame(2);
        chosen.set(-1);
        click(&ui, 600.0, 500.0);
        assert!(chosen.get() > 0 && chosen.get() % 40 == 0, "{chosen:?}");
        ui.set_detail_filter("".into());

        // An open song menu while covers keep arriving.
        ui.set_detail_artwork_y(-400.0 * ui.get_detail_row_height());
        frame(3);
        click(&ui, 1107.0, 400.0);
        for step in 0..4 {
            frame(step);
        }
        key(&ui, Key::Escape);

        // Back at the top, the large header is there again.
        for step in 0..12 {
            wheel(4000.0);
            frame(step);
        }
        wheel(4000.0);
        for step in 0..4 {
            frame(step);
        }
        assert_eq!(ui.get_detail_artwork_y(), 0.0, "{navigation}");
        let title = |pixels: &[Rgb8Pixel]| {
            let at = 200 * WIDTH as usize;
            pixels[at + 480..at + 900].to_vec()
        };
        assert!(
            title(&top) == title(&draw(&window, WIDTH, HEIGHT)),
            "{navigation}: the header did not come back"
        );
    }
}
