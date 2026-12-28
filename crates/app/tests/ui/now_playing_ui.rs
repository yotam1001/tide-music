//! Native render check of Now Playing's backdrop, with synthetic artwork and
//! no account: a static, seamless gradient that never moves.
use crate::harness::{snapshot, stepped_app};
use slint::platform::software_renderer::MinimalSoftwareWindow;
use slint::{ComponentHandle, Rgb8Pixel, Rgba8Pixel, SharedPixelBuffer};
use tide_music::{lyrics_effects::Backdrop, ControlMotion};

fn render(window: &MinimalSoftwareWindow) -> Vec<Rgb8Pixel> {
    snapshot(window, 1140, 800, "now-playing-ambient")
}

/// A strip left of the cover, below the close button: backdrop only.
fn backdrop_strip(pixels: &[Rgb8Pixel]) -> Vec<Rgb8Pixel> {
    (200..680)
        .flat_map(|y| (0..48).map(move |x| pixels[y * 1140 + x]))
        .collect()
}

fn settle(window: &MinimalSoftwareWindow) -> Vec<Rgb8Pixel> {
    crate::support::advance_ms(1100);
    backdrop_strip(&render(window))
}

#[test]
fn backdrop_is_static_and_seamless_while_playing() {
    let (window, ui) = stepped_app();
    ui.show().unwrap();
    let mut cover = SharedPixelBuffer::<Rgba8Pixel>::new(96, 96);
    for (i, pixel) in cover.make_mut_slice().iter_mut().enumerate() {
        let (x, y) = (i % 96, i / 96);
        *pixel = Rgba8Pixel::new((x * 2) as u8, (y * 2) as u8, 200, 255);
    }
    let cover = slint::Image::from_rgba8(cover);
    ui.set_track_artwork(cover.clone());
    ui.set_lyrics_backdrop(Backdrop::default().update(cover));
    ui.set_track_title("Ambient fixture".into());
    ui.set_track_artist("Synthetic artwork, no account or network".into());
    ui.global::<ControlMotion>().set_enabled(true);
    ui.set_paused(false);
    ui.set_now_playing_open(true);
    render(&window);
    assert!(ui.get_now_playing_presented());

    let frame = render(&window);
    // No one-pixel seam lines across the backdrop (the software renderer
    // draws one at an intermediate gradient stop).
    let column: Vec<i32> = (70..700)
        .map(|y| {
            let p = frame[y * 1140 + 1100];
            i32::from(p.r) + i32::from(p.g) + i32::from(p.b)
        })
        .collect();
    for (offset, rows) in column.windows(3).enumerate() {
        let dip = (rows[1] - rows[0]).abs().min((rows[1] - rows[2]).abs());
        assert!(dip <= 8, "seam line at y={}", 71 + offset);
    }
    // The backdrop is a static, cover-tinted gradient: a stretched thumbnail
    // upscaled into visible blocks, and drifting it cost CPU while playing.
    // Colours fade in when the song changes; compare once that is over.
    let start = settle(&window);
    assert_eq!(start, settle(&window), "the backdrop moved while playing");

    ui.set_paused(true);
    assert_eq!(start, settle(&window), "pausing changed the backdrop");
}
