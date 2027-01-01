//! Native lyrics layout and input; no network, account or playback process.
use crate::harness::{app, click, key, snapshot, stepped_app};
use slint::platform::{software_renderer::MinimalSoftwareWindow, Key};
use slint::{ComponentHandle, ModelRc, Rgb8Pixel, VecModel};
use std::{cell::Cell, rc::Rc};
use tide_music::*;

fn draw(window: &MinimalSoftwareWindow, width: u32, height: u32, name: &str) -> Vec<Rgb8Pixel> {
    snapshot(window, width, height, &format!("lyrics-{name}-{width}"))
}

/// Show a line's words, a second each, with the first `sung` of them filled.
fn sing(ui: &AppWindow, text: &str, sung: f32) {
    ui.set_lyrics_position(sung * 1000.0);
    ui.set_lyrics_words(ModelRc::new(VecModel::from(
        text.split(' ')
            .enumerate()
            .map(|(i, word)| LyricWord {
                text: word.into(),
                start: i as f32 * 1000.0,
                end: (i + 1) as f32 * 1000.0,
                phase: (sung > i as f32) as i32 + (sung >= (i + 1) as f32) as i32,
                emphasis: 1.0,
                spaced: true,
            })
            .collect::<Vec<_>>(),
    )));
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
                break_before: false,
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
        sing(&ui, "Lyric line 25: some words to follow", 0.0);
        let unlit = draw(&window, width, height, "before-word");
        sing(&ui, "Lyric line 25: some words to follow", 3.0);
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

#[test]
fn breaks_show_dots_that_light_up_and_held_words_glow_past_their_letters() {
    let (window, ui) = stepped_app();
    let lines = [
        ("Baby, I like your style", false),
        (
            "Grips on your waist, front way, back way, and a line that has to wrap",
            true,
        ),
        ("You know that I don't play", false),
        ("Streets not safe, but I never run away", false),
        ("Even when I'm away", true),
        ("Tell me when you get this on your way", false),
    ];
    ui.set_lyrics_lines(ModelRc::new(VecModel::from(
        lines
            .map(|(text, break_before)| LyricRow {
                text: text.into(),
                word_timed: true,
                break_before,
            })
            .to_vec(),
    )));
    ui.set_track_title("Lyrics fixture".into());
    ui.set_lyrics_synced(true);
    ui.set_lyrics_gap_next(1);
    ui.set_lyrics_gap_end(4000.0);
    // Paused, the page shows exactly the position it is given.
    ui.set_paused(true);
    ui.set_lyrics_open(true);
    ui.show().unwrap();
    // Opens in the middle of a break, already scrolled to its dots.
    let mut shown = Vec::new();
    for (name, passed) in [("start", 0.0), ("middle", 0.5), ("end", 1.0)] {
        ui.set_lyrics_position(passed * 4000.0);
        draw(&window, 1140, 800, "settling");
        crate::support::advance_ms(700);
        shown.push(draw(&window, 1140, 800, &format!("dots-{name}")));
    }
    let lit = |pixels: &[Rgb8Pixel]| {
        (300..500)
            .flat_map(|y| (20..160).map(move |x| y * 1140 + x))
            .filter(|&i| pixels[i].r > 240)
            .count()
    };
    let lit: Vec<_> = shown.iter().map(|pixels| lit(pixels)).collect();
    assert!(
        lit[0] == 0 && lit[1] > 100 && lit[2] > lit[1] * 2,
        "{lit:?}"
    );

    ui.set_lyrics_gap_next(-1);
    ui.set_lyrics_active(1);
    for (name, sung, light) in [
        ("held", 3.5, false),
        ("wrapped", 11.5, false),
        ("light", 11.5, true),
    ] {
        ui.set_light_mode(light);
        sing(&ui, lines[1].0, sung);
        draw(&window, 1140, 800, "settling");
        crate::support::advance_ms(700);
        let pixels = draw(&window, 1140, 800, &format!("word-{name}"));
        if name == "held" {
            ui.set_lyrics_motion_enabled(false);
            crate::support::advance_ms(700);
            let still = draw(&window, 1140, 800, "word-still");
            assert!(pixels != still, "Motion on must light up a held word");
            ui.set_lyrics_motion_enabled(true);
        }
    }
    // Letters keep their weight and place: only their colour changes.
    ui.set_light_mode(false);
    ui.set_lyrics_motion_enabled(false);
    let ink = |sung| {
        sing(&ui, lines[1].0, sung);
        crate::support::advance_ms(700);
        draw(&window, 1140, 800, "settling")
    };
    let (before, during, after) = (ink(3.0), ink(3.5), ink(4.0));
    for ((a, b), c) in before.iter().zip(&during).zip(&after) {
        assert!(a.r <= b.r && b.r <= c.r, "{a:?} {b:?} {c:?}");
    }
    // Playing, the fill advances by itself between position updates.
    ui.set_lyrics_motion_enabled(true);
    ui.set_paused(false);
    sing(&ui, lines[1].0, 3.2);
    let first = draw(&window, 1140, 800, "settling");
    crate::support::advance_ms(300);
    let later = draw(&window, 1140, 800, "settling");
    let light = |p: &[Rgb8Pixel]| p.iter().map(|p| p.r as u64).sum::<u64>();
    assert!(
        light(&later) > light(&first),
        "The fill waited for an update"
    );
}
