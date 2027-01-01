//! What the lyrics backdrop costs and how it looks, measured on the real page
//! with the native software renderer, a stepped clock and no account.
use slint::platform::software_renderer::{
    MinimalSoftwareWindow, PremultipliedRgbaColor, RepaintBufferType, TargetPixel,
};
use slint::platform::WindowAdapter;
use slint::{
    Color, ComponentHandle, Image, ModelRc, PhysicalSize, Rgb8Pixel, Rgba8Pixel, SharedPixelBuffer,
    VecModel,
};
use std::{
    cell::{Cell, RefCell},
    rc::Rc,
    time::Duration,
};
use tide_music::{
    lyrics_effects::{compose_backdrop, release_ui, Backdrop},
    AppWindow, LyricRow, LyricsBackdrop,
};

thread_local!(static BLENDED: Cell<usize> = const { Cell::new(0) });

/// A pixel that counts how often the renderer mixes a colour into it.
#[derive(Clone, Copy, Default)]
struct Counted(Rgb8Pixel);
impl TargetPixel for Counted {
    fn blend(&mut self, color: PremultipliedRgbaColor) {
        BLENDED.set(BLENDED.get() + 1);
        self.0.blend(color);
    }
    fn from_rgb(r: u8, g: u8, b: u8) -> Self {
        Self(Rgb8Pixel::new(r, g, b))
    }
}

struct Platform(Rc<MinimalSoftwareWindow>);
impl slint::platform::Platform for Platform {
    fn create_window_adapter(&self) -> Result<Rc<dyn WindowAdapter>, slint::PlatformError> {
        Ok(self.0.clone())
    }
    fn duration_since_start(&self) -> Duration {
        crate::support::now()
    }
}

/// Advance the clock, then return the repainted and the blended pixel counts.
fn step(window: &MinimalSoftwareWindow, pixels: &mut [Counted], millis: u64) -> (usize, usize) {
    crate::support::advance_ms(millis);
    slint::platform::update_timers_and_animations();
    BLENDED.set(0);
    let mut painted = 0;
    let stride = window.window().size().width as usize;
    window.draw_if_needed(|renderer| {
        painted = renderer
            .render(pixels, stride)
            .iter()
            .map(|(_, size)| (size.width * size.height) as usize)
            .sum();
    });
    (painted, BLENDED.get())
}

fn cover(pixel: impl Fn(u32, u32) -> [u8; 3]) -> Image {
    let mut cover = SharedPixelBuffer::<Rgba8Pixel>::new(96, 96);
    for (i, out) in cover.make_mut_slice().iter_mut().enumerate() {
        let [r, g, b] = pixel(i as u32 % 96, i as u32 / 96);
        *out = Rgba8Pixel::new(r, g, b, 255);
    }
    Image::from_rgba8(cover)
}

fn blurred(pixel: impl Fn(u32, u32) -> [u8; 3]) -> Image {
    Backdrop::default().update(cover(pixel))
}

fn luminance([r, g, b]: [f64; 3]) -> f64 {
    let linear = |v: f64| {
        let v = v / 255.0;
        if v <= 0.04045 {
            v / 12.92
        } else {
            ((v + 0.055) / 1.055).powf(2.4)
        }
    };
    0.2126 * linear(r) + 0.7152 * linear(g) + 0.0722 * linear(b)
}

/// The last composed bitmap is no longer owned by anything but this handle.
fn only_owner(image: Image) -> bool {
    let mut buffer = image.to_rgb8().unwrap();
    drop(image);
    let before = buffer.as_bytes().as_ptr();
    // Writing copies the pixels first while another owner still shares them.
    std::ptr::eq(before, buffer.make_mut_bytes().as_ptr())
}

#[test]
fn the_page_paints_one_opaque_backdrop_that_follows_theme_size_and_lifetime() {
    let window = MinimalSoftwareWindow::new(RepaintBufferType::ReusedBuffer);
    slint::platform::set_platform(Box::new(Platform(window.clone()))).unwrap();
    let ui = AppWindow::new().unwrap();
    let last = Rc::new(RefCell::new(Image::default()));
    let composed = Rc::new(Cell::new(0));
    {
        let (last, composed) = (last.clone(), composed.clone());
        ui.global::<LyricsBackdrop>().on_compose(
            move |cover, window, light, width, height, margin| {
                composed.set(composed.get() + 1);
                let image = compose_backdrop(&cover, window, light, width, height, margin);
                *last.borrow_mut() = image.clone();
                image
            },
        );
    }
    ui.show().unwrap();
    window.set_size(PhysicalSize::new(1140, 800));
    let mut pixels = vec![Counted::default(); 1600 * 1000];
    let backdrop = blurred(|x, y| [(x * 2) as u8, (y * 2) as u8, 200]);
    let open = || {
        ui.set_lyrics_backdrop(backdrop.clone());
        ui.set_lyrics_effects_active(true);
        ui.set_lyrics_lines(ModelRc::new(VecModel::from(vec![
            LyricRow {
                text: "Synthetic line".into(),
                word_timed: false,
                break_before: false,
            };
            20
        ])));
        ui.set_lyrics_synced(true);
        ui.set_lyrics_active(2);
        ui.set_lyrics_open(true);
    };
    ui.set_paused(false);
    open();
    for _ in 0..60 {
        step(&window, &mut pixels, 16);
    }

    // Moving the backdrop repaints the page. The bitmap is copied, not blended:
    // only text and rounded controls mix colours. A translucent cover under a
    // translucent scrim blended every pixel at least twice.
    let page = 1140 * 600;
    let before = composed.get();
    let mut moves = 0;
    for _ in 0..40 {
        let (painted, blended) = step(&window, &mut pixels, 150);
        if painted > page {
            moves += 1;
            assert!(
                blended * 4 < painted,
                "{blended} blends for {painted} repainted pixels"
            );
        }
    }
    assert!(moves > 10, "The backdrop moved only {moves} times");
    assert_eq!(composed.get(), before, "Moving must not compose again");

    // Theme, size and scale reach the bitmap in the very next frame.
    let corner = |pixels: &[Counted], at: usize| {
        let p = pixels[at].0;
        luminance([p.r.into(), p.g.into(), p.b.into()])
    };
    assert!(corner(&pixels, 0) < 0.2);
    ui.set_light_mode(true);
    step(&window, &mut pixels, 16);
    assert!(corner(&pixels, 0) > 0.4, "Stale dark backdrop");
    ui.set_light_mode(false);
    step(&window, &mut pixels, 16);
    assert!(corner(&pixels, 0) < 0.2, "Stale light backdrop");
    let before = last.borrow().clone();
    ui.set_now_tint(Color::from_rgb_u8(230, 30, 30));
    ui.set_has_now_tint(true);
    ui.set_current_index(0);
    ui.set_tint_window(true);
    for _ in 0..60 {
        step(&window, &mut pixels, 16);
    }
    assert!(
        before.to_rgb8().unwrap().as_bytes() != last.borrow().to_rgb8().unwrap().as_bytes(),
        "The window tint did not reach the backdrop"
    );
    ui.set_tint_window(false);
    for (scale, size) in [
        (1.0, PhysicalSize::new(1600, 420)),
        (1.0, PhysicalSize::new(660, 1000)),
        (1.5, PhysicalSize::new(1500, 1000)),
    ] {
        window
            .window()
            .dispatch_event(slint::platform::WindowEvent::ScaleFactorChanged {
                scale_factor: scale,
            });
        window.set_size(size);
        step(&window, &mut pixels, 16);
        let bitmap = last.borrow().size();
        let texel = if size.width >= 1600 { 16.0 } else { 8.0 };
        let margins = 80.0 * scale;
        assert!(bitmap.width as f32 * texel >= size.width as f32 + margins);
        assert!(
            (bitmap.width as f32 - 1.0) * texel < size.width as f32 + margins,
            "{bitmap:?} for {size:?} at {scale}"
        );
        assert!(bitmap.height as f32 * texel >= size.height as f32 - 110.0 * scale + margins);
    }

    // Every way out of the page releases the bitmap, not only the cover.
    for exit in 0..4 {
        ui.set_collapsed(false);
        ui.window().set_minimized(false);
        ui.set_settings_open(false);
        open();
        for _ in 0..3 {
            step(&window, &mut pixels, 16);
        }
        assert!(ui.get_lyrics_presented());
        assert!(!only_owner(last.take()), "The page should own the bitmap");
        ui.set_paused(!ui.get_paused());
        ui.set_light_mode(!ui.get_light_mode());
        step(&window, &mut pixels, 16);
        match exit {
            0 => ui.set_lyrics_open(false),
            1 => ui.set_collapsed(true),
            2 => ui.window().set_minimized(true),
            _ => ui.set_settings_open(true),
        }
        release_ui(&ui);
        window.request_redraw();
        step(&window, &mut pixels, 16);
        assert!(!ui.get_lyrics_presented());
        assert!(only_owner(last.take()), "Exit {exit} kept the bitmap");
    }
}

/// The page as it was drawn before: cover over window colour, scrim on top.
fn layered(cover: [f64; 3], window: Color, light: bool, along: f64) -> [f64; 3] {
    let (scrim, from, to, opacity) = if light {
        ([244.0, 238.0, 230.0], 176.0, 224.0, 0.32)
    } else {
        ([17.0, 19.0, 24.0], 102.0, 224.0, 0.62)
    };
    let alpha = (from + (to - from) * along) / 255.0;
    let base = [window.red(), window.green(), window.blue()].map(f64::from);
    std::array::from_fn(|i| {
        (base[i] * (1.0 - opacity) + cover[i] * opacity) * (1.0 - alpha) + scrim[i] * alpha
    })
}

#[test]
fn the_bitmap_keeps_the_scrim_so_text_stays_as_readable() {
    for (light, window, flat) in [
        (false, Color::from_rgb_u8(14, 16, 20), 255_u8),
        (true, Color::from_rgb_u8(244, 238, 230), 0),
    ] {
        let source = blurred(|_, _| [flat; 3]);
        let (width, height, margin) = (120.0_f32, 60.0_f32, 2.5_f32);
        let image = compose_backdrop(&source, window, light, width, height, margin)
            .to_rgb8()
            .unwrap();
        assert_eq!((image.width(), image.height()), (125, 65));
        for (i, pixel) in image.as_slice().iter().enumerate() {
            let x = (i % 125) as f64 + 0.5;
            let y = (i / 125) as f64 + 0.5;
            // Wherever the bitmap drifts to (24 by 20 px, or 1.95 texels along
            // the diagonal), the scrim is at least as strong as a fixed one.
            for drift in [-1.95, 0.0, 1.95] {
                let along = (x + y - 5.0 + drift) / 180.0;
                let old = luminance(layered(
                    [flat.into(); 3],
                    window,
                    light,
                    along.clamp(0.0, 1.0),
                ));
                let new = luminance([pixel.r.into(), pixel.g.into(), pixel.b.into()]);
                let slack = 0.004; // one 8-bit step
                if light {
                    assert!(new >= old - slack, "{x},{y}: {new} darker than {old}");
                } else {
                    assert!(new <= old + slack, "{x},{y}: {new} brighter than {old}");
                }
                assert!((new - old).abs() < 0.03, "{x},{y}: {new} against {old}");
            }
        }
    }
}

#[test]
fn neighbouring_blocks_differ_by_barely_visible_steps() {
    // The hardest edge a cover can have, on the narrowest page of each grid.
    let source = blurred(|x, _| if x < 48 { [0; 3] } else { [255; 3] });
    let window = Color::from_rgb_u8(14, 16, 20);
    for (columns, rows, margin) in [(100.0, 55.0, 2.5), (81.25, 41.25, 5.0)] {
        let image = compose_backdrop(&source, window, false, columns, rows, margin)
            .to_rgb8()
            .unwrap();
        let width = image.width() as usize;
        let pixels = image.as_slice();
        let largest = (0..pixels.len())
            .filter(|i| i % width > 0)
            .map(|i| pixels[i].r.abs_diff(pixels[i - 1].r))
            .max()
            .unwrap();
        assert!(largest <= 4, "A visible step of {largest}");
    }
}

#[test]
fn no_cover_and_unusable_sizes_are_safe() {
    let window = Color::from_rgb_u8(14, 16, 20);
    let plain = compose_backdrop(&Image::default(), window, false, 70.0, 40.0, 2.5);
    assert_eq!(plain.size().width, 75);
    for (width, height) in [(0.0, 40.0), (40.0, -1.0), (f32::NAN, 40.0)] {
        let none = compose_backdrop(&Image::default(), window, false, width, height, 2.5);
        assert_eq!(none.size().width, 0);
    }
    let huge = compose_backdrop(&Image::default(), window, false, f32::INFINITY, 1.0, 2.5);
    assert!(huge.size().width <= 1024);
}
