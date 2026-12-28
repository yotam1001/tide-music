//! Settings → Audio equalizer presets, synthetic and without playback.
// Click coordinates assume the Windows default font metrics; on macOS the
// settings text wraps differently and shifts the chip grid by a row.
#![cfg(not(target_os = "macos"))]
use slint::platform::{
    software_renderer::{MinimalSoftwareWindow, RepaintBufferType},
    PointerEventButton, WindowEvent,
};
use slint::{ComponentHandle, LogicalPosition, PhysicalSize, Rgb8Pixel};
use std::{cell::RefCell, rc::Rc};
use tide_music::*;
struct Platform(Rc<MinimalSoftwareWindow>);
impl slint::platform::Platform for Platform {
    fn duration_since_start(&self) -> std::time::Duration {
        crate::support::now()
    }
    fn create_window_adapter(
        &self,
    ) -> Result<Rc<dyn slint::platform::WindowAdapter>, slint::PlatformError> {
        Ok(self.0.clone())
    }
}
fn draw(window: &MinimalSoftwareWindow, width: u32, height: u32, name: &str) {
    window.set_size(PhysicalSize::new(width, height));
    let mut pixels = vec![Rgb8Pixel::default(); width as usize * height as usize];
    // Settle the capsule/progress transitions before hit-testing and snapshots.
    crate::support::advance_ms(180);
    for _ in 0..3 {
        crate::support::advance_ms(16);
        slint::platform::update_timers_and_animations();
        window.request_redraw();
        window.draw_if_needed(|renderer| {
            renderer.render(&mut pixels, width as usize);
        });
    }
    if let Some(path) = std::env::var_os("TIDE_UI_REVIEW_DIR") {
        let path = std::path::PathBuf::from(path);
        std::fs::create_dir_all(&path).unwrap();
        let bytes = pixels.into_iter().flat_map(|p| [p.r, p.g, p.b]).collect();
        image::RgbImage::from_raw(width, height, bytes)
            .unwrap()
            .save(path.join(format!("{name}.png")))
            .unwrap();
    }
}
fn click(ui: &AppWindow, x: f32, y: f32) {
    let position = LogicalPosition::new(x, y);
    ui.window()
        .dispatch_event(WindowEvent::PointerMoved { position });
    ui.window().dispatch_event(WindowEvent::PointerPressed {
        position,
        button: PointerEventButton::Left,
    });
    ui.window().dispatch_event(WindowEvent::PointerReleased {
        position,
        button: PointerEventButton::Left,
    });
}
#[test]
fn equalizer_chips_choose_each_preset() {
    let window = MinimalSoftwareWindow::new(RepaintBufferType::NewBuffer);
    slint::platform::set_platform(Box::new(Platform(window.clone()))).unwrap();
    let ui = AppWindow::new().unwrap();
    ui.set_settings_open(true);
    ui.set_settings_page(SettingsPage::Audio);
    let chosen = Rc::new(RefCell::new(Vec::new()));
    let captured = chosen.clone();
    let weak = ui.as_weak();
    ui.on_choose_equalizer(move |index| {
        captured.borrow_mut().push(index);
        weak.upgrade().unwrap().set_equalizer(index);
    });
    ui.show().unwrap();
    draw(&window, 1140, 1000, "equalizer-off");
    // Two rows of three presets: Off, Bass boost, Bass reducer / Treble boost,
    // Vocal, Loudness.
    for (index, (x, y)) in [
        (1, (798.0, 802.0)),
        (2, (987.0, 802.0)),
        (3, (609.0, 888.0)),
        (4, (798.0, 888.0)),
        (5, (987.0, 888.0)),
        (0, (609.0, 802.0)),
    ] {
        click(&ui, x, y);
        draw(&window, 1140, 1000, &format!("equalizer-{index}"));
        assert_eq!(
            chosen.borrow().last(),
            Some(&index),
            "chip for preset {index}"
        );
        assert_eq!(ui.get_equalizer(), index);
    }
    assert_eq!(*chosen.borrow(), [1, 2, 3, 4, 5, 0]);

    let fades = Rc::new(RefCell::new(0));
    let captured = fades.clone();
    let weak = ui.as_weak();
    ui.on_toggle_fade_transitions(move || {
        *captured.borrow_mut() += 1;
        let ui = weak.upgrade().unwrap();
        ui.set_fade_transitions(!ui.get_fade_transitions());
    });
    let lengths = Rc::new(RefCell::new(Vec::new()));
    let captured = lengths.clone();
    let weak = ui.as_weak();
    ui.on_choose_crossfade(move |seconds| {
        captured.borrow_mut().push(seconds);
        weak.upgrade().unwrap().set_crossfade_seconds(seconds);
    });
    // Crossfade and fades live on the Playback page.
    ui.set_settings_page(SettingsPage::Playback);
    for (seconds, x) in [(3, 688.0), (6, 798.0), (9, 908.0), (12, 1018.0), (0, 578.0)] {
        click(&ui, x, 468.0);
        draw(&window, 1140, 1000, &format!("crossfade-{seconds}"));
        assert_eq!(
            ui.get_crossfade_seconds(),
            seconds,
            "crossfade chip {seconds}"
        );
    }
    assert_eq!(*lengths.borrow(), [3, 6, 9, 12, 0]);
    click(&ui, 1054.0, 533.0);
    draw(&window, 1140, 1000, "fade-on");
    assert_eq!(*fades.borrow(), 1, "Fade between songs switch");
    assert!(ui.get_fade_transitions());

    // Bit-perfect output takes over: effects step aside and can't be changed.
    let toggles = Rc::new(RefCell::new(0));
    let captured = toggles.clone();
    let weak = ui.as_weak();
    ui.on_toggle_bit_perfect(move || {
        *captured.borrow_mut() += 1;
        let ui = weak.upgrade().unwrap();
        ui.set_bit_perfect(!ui.get_bit_perfect());
    });
    ui.set_settings_page(SettingsPage::Audio);
    click(&ui, 1054.0, 533.0);
    draw(&window, 1140, 1000, "bit-perfect-on");
    assert_eq!(*toggles.borrow(), 1, "Bit-perfect switch");
    assert!(ui.get_bit_perfect());
    ui.set_settings_page(SettingsPage::Playback);
    draw(&window, 1140, 1000, "bit-perfect-playback");
    let before = lengths.borrow().len();
    click(&ui, 688.0, 468.0);
    assert_eq!(
        lengths.borrow().len(),
        before,
        "crossfade must be locked in bit-perfect mode"
    );
    assert_eq!(ui.get_crossfade_seconds(), 0);
}
