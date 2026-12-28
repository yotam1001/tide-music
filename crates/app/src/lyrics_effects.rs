//! View-owned album backdrop. No URL fetching or global image cache.
//! Blur a small bitmap once per cover, rather than blurring the window per frame,
//! and mix it with the window colour and the scrim once per cover, theme or page
//! size, rather than blending three full-page layers per frame.
use slint::{Color, ComponentHandle, Image, Rgb8Pixel, Rgba8Pixel, SharedPixelBuffer};

/// Let the lyrics page compose its background. The page owns the result, so it
/// goes away with the page.
pub fn install(ui: &crate::AppWindow) {
    ui.global::<crate::LyricsBackdrop>().on_compose(
        |cover, window, light, width, height, margin| {
            compose_backdrop(&cover, window, light, width, height, margin)
        },
    );
}

/// Drop the UI's owners as well as the controller's owners. An empty image
/// removes the software renderer's source; the page is conditionally destroyed.
pub fn release_ui(ui: &crate::AppWindow) {
    ui.set_lyrics_lines(slint::ModelRc::new(
        slint::VecModel::<crate::LyricRow>::default(),
    ));
    ui.set_lyrics_active(-1);
    ui.set_lyrics_sung_prefix("".into());
    ui.set_lyrics_sung_before("".into());
    ui.set_lyrics_word_progress(1.0);
    ui.set_lyrics_gap_next(-1);
    ui.set_lyrics_synced(false);
    ui.set_lyrics_source("".into());
    ui.set_lyrics_backdrop(Image::default());
    ui.set_lyrics_effects_active(false);
}

pub const BACKDROP_SIDE: u32 = 32;
pub const BACKDROP_BYTES: usize = (BACKDROP_SIDE * BACKDROP_SIDE * 4) as usize;

#[derive(Default)]
pub struct Backdrop {
    source: Option<Image>,
    image: Image,
}
impl Backdrop {
    pub fn update(&mut self, source: Image) -> Image {
        let _ = self.update_if_changed(source);
        self.image.clone()
    }

    pub fn update_if_changed(&mut self, source: Image) -> Option<Image> {
        if self.source.as_ref() != Some(&source) {
            self.image = make_backdrop(&source);
            self.source = Some(source);
            return Some(self.image.clone());
        }
        None
    }

    pub fn clear(&mut self) {
        // Replace, rather than clear a retained pixel vector. The ordinary
        // player may still share the original cover; this view keeps no clone.
        *self = Self::default();
    }

    pub fn allocated_bytes(&self) -> usize {
        (self.image.size().width * self.image.size().height * 4) as usize
    }
}

fn make_backdrop(source: &Image) -> Image {
    let size = source.size();
    // Ordinary artwork is already a bounded 96px thumbnail. Reject unexpectedly
    // large inputs before requesting a CPU pixel conversion.
    if size.width == 0 || size.height == 0 || size.width > 512 || size.height > 512 {
        return Image::default();
    }
    let Some(pixels) = source.to_rgba8() else {
        return Image::default();
    };
    let Some(original) =
        image::RgbaImage::from_raw(size.width, size.height, pixels.as_bytes().to_vec())
    else {
        return Image::default();
    };
    // Blurring 32x32 pixels is enough: compose_backdrop interpolates them.
    let tiny = image::imageops::resize(
        &original,
        BACKDROP_SIDE,
        BACKDROP_SIDE,
        image::imageops::FilterType::Triangle,
    );
    let blurred = image::imageops::blur(&tiny, 4.0);
    Image::from_rgba8(SharedPixelBuffer::<Rgba8Pixel>::clone_from_slice(
        blurred.as_raw(),
        BACKDROP_SIDE,
        BACKDROP_SIDE,
    ))
}

/// Paint the window colour, the dimmed cover and the scrim into one opaque
/// bitmap. The software renderer copies an opaque RGB image and skips what is
/// behind it; translucent layers were blended over the whole page every frame.
///
/// Sizes count bitmap pixels: the visible page, plus the margin on each side
/// that the page moves the bitmap within.
pub fn compose_backdrop(
    cover: &Image,
    window: Color,
    light: bool,
    width: f32,
    height: f32,
    margin: f32,
) -> Image {
    if !(width > 0.0 && height > 0.0 && margin >= 0.0) {
        return Image::default();
    }
    let side = |length: f32| (length + 2.0 * margin).ceil().clamp(1.0, 1024.0) as u32;
    let (columns, rows) = (side(width), side(height));
    // Blending the layers on screen rounded down several times. Light text on
    // the dark theme got its contrast from that, so keep it: `darken` is in
    // 8-bit colour steps.
    let (scrim, scrim_start, scrim_end, opacity, darken) = if light {
        ([0xf4, 0xee, 0xe6], 0xb0, 0xe0, 0.32, 0.0)
    } else {
        ([0x11, 0x13, 0x18], 0x66, 0xe0, 0.62, 3.0)
    };
    let scrim = scrim.map(|c| c as f32);
    let window = [window.red(), window.green(), window.blue()].map(f32::from);
    let cover = cover.to_rgba8();
    let cover = cover.as_ref().filter(|c| c.width() > 0 && c.height() > 0);
    // Fill the page with the cover, cropping its longer side.
    let zoom = cover.map_or(0.0, |c| {
        (c.width() as f32 / columns as f32).min(c.height() as f32 / rows as f32)
    });
    let sample = |x: f32, y: f32| -> [f32; 4] {
        let Some(cover) = cover else {
            return [0.0; 4];
        };
        let (w, h) = (cover.width() as usize, cover.height() as usize);
        let locate = |at: f32, count: u32, length: usize| {
            let at = (at - count as f32 / 2.0) * zoom + length as f32 / 2.0 - 0.5;
            let at = at.clamp(0.0, (length - 1) as f32);
            let first = at as usize;
            (first, (first + 1).min(length - 1), at - first as f32)
        };
        let (left, right, fx) = locate(x, columns, w);
        let (top, bottom, fy) = locate(y, rows, h);
        let pixels = cover.as_slice();
        let at = |x: usize, y: usize| {
            let p = pixels[y * w + x];
            [p.r, p.g, p.b, p.a].map(f32::from)
        };
        let (a, b, c, d) = (
            at(left, top),
            at(right, top),
            at(left, bottom),
            at(right, bottom),
        );
        std::array::from_fn(|i| {
            let (upper, lower) = (a[i] + (b[i] - a[i]) * fx, c[i] + (d[i] - c[i]) * fx);
            upper + (lower - upper) * fy
        })
    };
    // The scrim now moves with the cover, by up to 0.8 margins along its
    // diagonal. Start it that much earlier, so it is never weaker behind the
    // text than a fixed one.
    let lead = margin * 0.8;
    let mut bitmap = SharedPixelBuffer::<Rgb8Pixel>::new(columns, rows);
    for (i, out) in bitmap.make_mut_slice().iter_mut().enumerate() {
        let x = (i as u32 % columns) as f32 + 0.5;
        let y = (i as u32 / columns) as f32 + 0.5;
        let along = ((x + y - 2.0 * margin + lead) / (width + height)).clamp(0.0, 1.0);
        let shade = (scrim_start as f32 + (scrim_end - scrim_start) as f32 * along) / 255.0;
        let pixel = sample(x, y);
        let art = pixel[3] / 255.0 * opacity;
        let [r, g, b] = std::array::from_fn(|i| {
            let page = window[i] + (pixel[i] - window[i]) * art;
            (page + (scrim[i] - page) * shade - darken).round() as u8
        });
        *out = Rgb8Pixel::new(r, g, b);
    }
    Image::from_rgb8(bitmap)
}
