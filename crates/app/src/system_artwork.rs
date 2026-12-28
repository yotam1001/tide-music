//! Reuse the current bounded cover for Windows media controls, once per change.
use slint::Image;

#[derive(Default)]
pub(super) struct Publisher {
    last: Option<(String, String, u32, u32)>,
}
impl Publisher {
    pub fn reset(&mut self) {
        self.last = None;
    }
    pub fn update(
        &mut self,
        session: &mut crate::platform::MediaSession,
        source: &str,
        artwork_url: &str,
        image: &Image,
    ) {
        let size = image.size();
        if self
            .last
            .as_ref()
            .is_some_and(|(old_source, old_url, width, height)| {
                old_source == source
                    && old_url == artwork_url
                    && *width == size.width
                    && *height == size.height
            })
        {
            return;
        }
        // Avoid a failing OS integration retrying encoding on every UI timer tick.
        self.last = Some((
            source.to_owned(),
            artwork_url.to_owned(),
            size.width,
            size.height,
        ));
        let png = encode(image);
        let _ = session.set_thumbnail(png.as_deref());
    }
}
/// The largest cover the system media controls take, per side.
const MAX_SIDE: u32 = 160;
fn encode(image: &Image) -> Option<Vec<u8>> {
    use image::{
        codecs::png::{CompressionType, FilterType, PngEncoder},
        ExtendedColorType, ImageEncoder,
    };
    let size = image.size();
    // A single pixel is the placeholder for a cover that is still loading.
    if size.width <= 1 || size.height <= 1 {
        return None;
    }
    let pixels = image.to_rgb8()?;
    let mut pixels =
        image::RgbImage::from_raw(size.width, size.height, pixels.as_bytes().to_vec())?;
    // The system accepts small covers only; high display scaling decodes larger ones.
    if size.width > MAX_SIDE || size.height > MAX_SIDE {
        let scale = f64::from(MAX_SIDE) / f64::from(size.width.max(size.height));
        let side = |length: u32| ((f64::from(length) * scale) as u32).clamp(1, MAX_SIDE);
        pixels = image::imageops::thumbnail(&pixels, side(size.width), side(size.height));
    }
    let (width, height) = pixels.dimensions();
    let mut bytes = Vec::with_capacity((width * height * 3) as usize / 2);
    PngEncoder::new_with_quality(&mut bytes, CompressionType::Fast, FilterType::NoFilter)
        .write_image(pixels.as_raw(), width, height, ExtendedColorType::Rgb8)
        .ok()?;
    (bytes.len() <= 128 * 1024).then_some(bytes)
}
#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn system_cover_roundtrips_only_small_decoded_images() {
        let pixels = slint::SharedPixelBuffer::<slint::Rgb8Pixel>::new(160, 160);
        let png = encode(&Image::from_rgb8(pixels)).unwrap();
        let decoded = image::load_from_memory(&png).unwrap();
        assert_eq!((decoded.width(), decoded.height()), (160, 160));
        assert!(encode(&Image::default()).is_none());
        // 56 px at 300% display scaling still gives a cover.
        let png = encode(&Image::from_rgb8(slint::SharedPixelBuffer::new(168, 84))).unwrap();
        let decoded = image::load_from_memory(&png).unwrap();
        assert_eq!((decoded.width(), decoded.height()), (160, 80));
        // The loading placeholder is not a cover.
        assert!(encode(&Image::from_rgb8(slint::SharedPixelBuffer::new(1, 1))).is_none());
    }
}
