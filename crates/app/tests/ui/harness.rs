//! A window the tests draw into memory and click, with no desktop behind it.
use super::support;
use slint::platform::{
    software_renderer::{MinimalSoftwareWindow, RepaintBufferType},
    PointerEventButton, WindowEvent,
};
use slint::{ComponentHandle, LogicalPosition, PhysicalSize, Rgb8Pixel, SharedString};
use std::{
    rc::Rc,
    time::{Duration, Instant},
};
use tide_music::AppWindow;

struct Platform {
    window: Rc<MinimalSoftwareWindow>,
    /// Set for real time; otherwise animations follow the clock tests move.
    started: Option<Instant>,
}
impl slint::platform::Platform for Platform {
    fn duration_since_start(&self) -> Duration {
        self.started.map_or_else(support::now, |at| at.elapsed())
    }
    fn create_window_adapter(
        &self,
    ) -> Result<Rc<dyn slint::platform::WindowAdapter>, slint::PlatformError> {
        Ok(self.window.clone())
    }
}

fn start(started: Option<Instant>) -> (Rc<MinimalSoftwareWindow>, AppWindow) {
    // draw() allocates fresh pixels; partial repaint would need a kept buffer.
    let window = MinimalSoftwareWindow::new(RepaintBufferType::NewBuffer);
    let platform = Platform {
        window: window.clone(),
        started,
    };
    slint::platform::set_platform(Box::new(platform)).unwrap();
    (window, AppWindow::new().unwrap())
}
pub fn app() -> (Rc<MinimalSoftwareWindow>, AppWindow) {
    start(Some(Instant::now()))
}
/// The app on the clock in `support`, for checks that depend on animations.
pub fn stepped_app() -> (Rc<MinimalSoftwareWindow>, AppWindow) {
    start(None)
}

pub fn draw(window: &MinimalSoftwareWindow, width: u32, height: u32) -> Vec<Rgb8Pixel> {
    window.set_size(PhysicalSize::new(width, height));
    let mut pixels = vec![Rgb8Pixel::default(); (width * height) as usize];
    for _ in 0..3 {
        support::advance_ms(16);
        slint::platform::update_timers_and_animations();
        window.request_redraw();
        window.draw_if_needed(|renderer| {
            renderer.render(&mut pixels, width as usize);
        });
    }
    pixels
}
/// Saves a picture for review when TIDE_UI_REVIEW_DIR is set.
pub fn export(name: &str, width: u32, height: u32, pixels: &[Rgb8Pixel]) {
    if let Some(folder) = std::env::var_os("TIDE_UI_REVIEW_DIR") {
        let folder = std::path::PathBuf::from(folder);
        std::fs::create_dir_all(&folder).unwrap();
        let bytes = pixels.iter().flat_map(|p| [p.r, p.g, p.b]).collect();
        image::RgbImage::from_raw(width, height, bytes)
            .unwrap()
            .save(folder.join(format!("{name}.png")))
            .unwrap();
    }
}
pub fn snapshot(
    window: &MinimalSoftwareWindow,
    width: u32,
    height: u32,
    name: &str,
) -> Vec<Rgb8Pixel> {
    let pixels = draw(window, width, height);
    export(name, width, height, &pixels);
    pixels
}
/// Settles the capsule and progress transitions before drawing.
pub fn settled(window: &MinimalSoftwareWindow, width: u32, height: u32, name: &str) {
    support::advance_ms(180);
    snapshot(window, width, height, name);
}

pub fn click(ui: &AppWindow, x: f32, y: f32) {
    let position = LogicalPosition::new(x, y);
    let button = PointerEventButton::Left;
    for event in [
        WindowEvent::PointerMoved { position },
        WindowEvent::PointerPressed { position, button },
        WindowEvent::PointerReleased { position, button },
    ] {
        ui.window().dispatch_event(event);
    }
}
pub fn key(ui: &AppWindow, key: impl Into<SharedString>) {
    let text = key.into();
    ui.window()
        .dispatch_event(WindowEvent::KeyPressed { text: text.clone() });
    ui.window()
        .dispatch_event(WindowEvent::KeyReleased { text });
}
