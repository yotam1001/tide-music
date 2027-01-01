//! Native lyrics layout and input; no network, account or playback process.
use crate::harness::{app, click, key, snapshot, stepped_app};
use slint::platform::{software_renderer::MinimalSoftwareWindow, Key};
use slint::{ComponentHandle, ModelRc, Rgb8Pixel, VecModel};
use std::{cell::Cell, rc::Rc};
use tide_music::{
    lyrics_canvas::{Canvas, Line, TimedWord},
    lyrics_view::LyricsView,
    *,
};

fn draw(window: &MinimalSoftwareWindow, width: u32, height: u32, name: &str) -> Vec<Rgb8Pixel> {
    snapshot(window, width, height, &format!("lyrics-{name}-{width}"))
}

/// A line whose words take `each` milliseconds.
fn sung(text: &str, start: f64, each: f64) -> Line {
    let words: Vec<_> = text
        .split(' ')
        .enumerate()
        .map(|(i, word)| TimedWord {
            text: word.into(),
            start: start + each * i as f64,
            end: start + each * (i + 1) as f64,
            joined: false,
        })
        .collect();
    Line {
        text: text.into(),
        start,
        end: start + each * words.len() as f64,
        words,
    }
}
/// Give the page and its canvas the same lines.
fn show(ui: &AppWindow, view: &LyricsView, lines: Vec<Line>) {
    ui.set_lyrics_lines(ModelRc::new(VecModel::from(
        lines
            .iter()
            .map(|line| LyricRow {
                text: line.text.clone().into(),
                word_timed: true,
            })
            .collect::<Vec<_>>(),
    )));
    ui.set_lyrics_synced(true);
    view.set_lines(lines, true);
}

#[test]
fn lyrics_follow_seek_and_close_in_both_themes_and_window_sizes() {
    let (window, ui) = app();
    // Functional hit tests use settled geometry; motion is tested separately.
    ui.set_lyrics_motion_enabled(false);
    ui.set_track_title("A long song title for the lyrics panel".into());
    ui.set_track_artist("Artist name".into());
    let view = LyricsView::install(&ui);
    let lines = (0..40)
        .map(|i| {
            let text = format!("Lyric line {i}: some words to follow");
            sung(&text, f64::from(i) * 4000.0, 500.0)
        })
        .collect();
    show(&ui, &view, lines);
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
        view.set_position(0.0, false);
        draw(&window, width, height, "initial");
        view.set_position(100_000.0, false);
        let unlit = draw(&window, width, height, "before-word");
        view.set_position(101_500.0, false);
        let pixels = draw(&window, width, height, if light { "light" } else { "dark" });
        assert!(
            pixels != unlit,
            "The timed words must change the rendered lyric"
        );
        // The line being sung must have been scrolled into view: the strongest
        // ink on the page is where its first words are.
        let left = ((width as usize).saturating_sub(1140) / 2) + 30;
        let strength = |p: Rgb8Pixel| if light { 255 - p.g } else { p.g };
        // Below the page's own header.
        let top = if height < 500 { 100 } else { 190 };
        let (x, y) = (top..height as usize - 120)
            .flat_map(|y| (left + 20..left + 140).map(move |x| (x, y)))
            .max_by_key(|(x, y)| strength(pixels[y * width as usize + x]))
            .unwrap();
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
fn dots_light_up_words_rise_and_glow_and_a_paused_page_rests() {
    let (window, ui) = stepped_app();
    let view = LyricsView::install(&ui);
    show(
        &ui,
        &view,
        vec![
            sung("Baby I like your style", 6000.0, 400.0),
            sung("Grips on your waaaist front way back way", 8100.0, 1200.0),
            sung("You know that I do not play", 18000.0, 400.0),
        ],
    );
    ui.set_track_title("Lyrics fixture".into());
    ui.set_lyrics_open(true);
    ui.show().unwrap();
    // Plays from `from` for a second, then shows the page there.
    let play = |from: f64, name: &str| {
        ui.set_paused(false);
        view.set_position(from, true);
        for _ in 0..60 {
            crate::support::advance_ms(16);
            slint::platform::update_timers_and_animations();
            window.draw_if_needed(|_| {});
        }
        draw(&window, 1140, 800, name)
    };
    let bright = |pixels: &[Rgb8Pixel], over: u8| {
        pixels[1140 * 190..1140 * 690]
            .iter()
            .filter(|p| p.r > over)
            .count()
    };
    draw(&window, 1140, 800, "settling");
    let dots: Vec<_> = [(0.0, "start"), (1800.0, "middle"), (4200.0, "end")]
        .map(|(at, name)| bright(&play(at, &format!("dots-{name}")), 200))
        .into();
    assert!(dots[0] < dots[1] && dots[1] < dots[2], "{dots:?}");

    // The held word is lit in part, and its glow reaches past the letters.
    let held = play(11900.0, "word-held");
    ui.set_lyrics_motion_enabled(false);
    let still = play(11900.0, "word-still");
    assert!(held != still, "Motion must move and light a held word");
    ui.set_lyrics_motion_enabled(true);

    // Between reports of the position the words move on by themselves.
    let first = play(13000.0, "playing");
    crate::support::advance_ms(90);
    assert!(draw(&window, 1140, 800, "later") != first);

    // Paused, everything settles and no more frames are asked for.
    ui.set_paused(true);
    view.set_position(13500.0, false);
    for _ in 0..400 {
        crate::support::advance_ms(16);
        slint::platform::update_timers_and_animations();
        window.draw_if_needed(|_| {});
    }
    assert!(!ui.global::<LyricsCanvas>().get_moving());
    let paused = draw(&window, 1140, 800, "paused");
    crate::support::advance_ms(500);
    assert!(draw(&window, 1140, 800, "paused") == paused);
}

#[test]
fn the_canvas_follows_seeks_and_handles_any_text() {
    let mut canvas = Canvas::default();
    canvas.resize(600, 400, 1.0);
    let pictures = |canvas: &mut Canvas, path: &[f64]| {
        for &at in path {
            canvas.frame(at, 0.016);
        }
        // Let the page finish gliding, with the song standing still.
        for _ in 0..600 {
            canvas.frame(path[path.len() - 1], 0.016);
        }
        assert!(!canvas.moving());
        canvas.light().0.to_vec()
    };
    let lines = vec![
        sung("One two three", 1000.0, 300.0),
        sung("Four five six", 2000.0, 1500.0),
        sung("Seven eight", 12000.0, 300.0),
    ];
    canvas.set_lines(lines.clone(), true);
    let straight = pictures(&mut canvas, &[2700.0]);
    assert!(straight.iter().any(|&light| light > 200));
    // Seeking back from later on leaves nothing behind.
    let back = pictures(&mut canvas, &[12100.0, 12116.0, 2700.0]);
    let far = straight
        .iter()
        .zip(&back)
        .filter(|(a, b)| a.abs_diff(**b) > 3)
        .count();
    assert_eq!(far, 0);
    // A place for every line, one below the other.
    let places = canvas.places();
    assert!(places
        .windows(2)
        .all(|p| p[0].top + p[0].height <= p[1].top));

    // Right to left, combining, without spaces, emoji, empty, and endless words.
    let odd = [
        "\u{5e9}\u{5dc}\u{5d5}\u{5dd} \u{5e2}\u{5d5}\u{5dc}\u{5dd}",
        "\u{645}\u{631}\u{62d}\u{628}\u{627}",
        "\u{928}\u{92e}\u{938}\u{94d}\u{924}\u{947}",
        "\u{541b}\u{306e}\u{58f0}\u{304c}",
        "\u{1f30a} wave",
        "",
        &"a".repeat(300),
    ];
    for synced in [true, false] {
        let lines = odd
            .iter()
            .enumerate()
            .map(|(i, text)| sung(text, i as f64 * 2000.0, 1200.0))
            .collect();
        canvas.set_lines(lines, synced);
        for at in 0..20 {
            canvas.frame(f64::from(at) * 700.0, 0.016);
        }
    }
    canvas.resize(1, 1, 2.0);
    canvas.frame(0.0, 0.016);
    canvas.resize(0, 0, 1.0);
    canvas.frame(0.0, 0.016);
}
