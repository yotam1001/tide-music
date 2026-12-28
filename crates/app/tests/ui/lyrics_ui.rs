//! Native lyrics layout and input; no network, account or playback process.
use crate::harness::{app, click, key, snapshot};
use slint::platform::{software_renderer::MinimalSoftwareWindow, Key};
use slint::{ComponentHandle, ModelRc, Rgb8Pixel, VecModel};
use std::{cell::Cell, rc::Rc};
use tide_music::*;

fn draw(window: &MinimalSoftwareWindow, width: u32, height: u32, name: &str) -> Vec<Rgb8Pixel> {
    snapshot(window, width, height, &format!("lyrics-{name}-{width}"))
}

#[test]
fn lyrics_follow_seek_and_close_in_both_themes_and_window_sizes() {
    let (window, ui) = app();
    // Functional hit tests use settled geometry; motion is tested separately.
    ui.set_lyrics_motion_enabled(false);
    ui.set_track_title("A long song title for the lyrics panel".into());
    ui.set_track_artist("Artist name".into());
    ui.set_lyrics_lines(ModelRc::new(VecModel::from(
        (0..40)
            .map(|i| LyricRow {
                text: format!("Lyric line {i}: some words to follow").into(),
                word_timed: true,
            })
            .collect::<Vec<_>>(),
    )));
    ui.set_lyrics_status("Synced lyrics".into());
    ui.set_lyrics_source("Source: native test fixture".into());
    ui.set_lyrics_synced(true);
    ui.show().unwrap();
    let selected = Rc::new(Cell::new(-1));
    let captured = selected.clone();
    ui.on_seek_lyric(move |index| captured.set(index));
    // Each size once, alternating themes: the two do not interact.
    for (width, height, light) in [
        (650, 420, false),
        (780, 800, true),
        (1140, 800, false),
        (1920, 1080, true),
    ] {
        ui.set_light_mode(light);
        ui.set_lyrics_open(true);
        ui.set_lyrics_active(0);
        draw(&window, width, height, "initial");
        ui.set_lyrics_active(25);
        ui.set_lyrics_sung_prefix("".into());
        let unlit = draw(&window, width, height, "before-word");
        ui.set_lyrics_sung_prefix("Lyric line 25:".into());
        let pixels = draw(&window, width, height, if light { "light" } else { "dark" });
        assert!(
            pixels != unlit,
            "The timed prefix must change the rendered lyric"
        );
        // The active line must have been scrolled into view, not left below
        // the viewport. Restrict the probe to the full-page lyrics surface.
        let background = if light {
            Rgb8Pixel::new(105, 49, 67)
        } else {
            Rgb8Pixel::new(255, 247, 250)
        };
        let left = ((width as usize).saturating_sub(1140) / 2) + 30;
        let (x, y) = (110..height as usize - 110)
            .find_map(|y| {
                (left..left + 140)
                    .find(|x| pixels[y * width as usize + x] == background)
                    .map(|x| (x, y))
            })
            .expect("Current lyric did not scroll into view");
        selected.set(-1);
        click(&ui, x as f32, y as f32);
        assert_eq!(
            selected.get(),
            25,
            "Lyric seek index at {width}, light={light}"
        );
        ui.set_jam_guest(true);
        draw(&window, width, height, "guest");
        selected.set(-1);
        click(&ui, x as f32, y as f32);
        assert_eq!(
            selected.get(),
            -1,
            "Guest lyric clicks must not seek the host"
        );
        ui.set_jam_guest(false);
        ui.set_queue_open(true);
        draw(&window, width, height, "queue");
        assert!(!ui.get_lyrics_open(), "Queue and lyrics must not overlap");
        ui.set_lyrics_open(true);
        draw(&window, width, height, "reopen");
        assert!(!ui.get_queue_open());
    }
    key(&ui, Key::Escape);
    assert!(!ui.get_lyrics_open());
}
