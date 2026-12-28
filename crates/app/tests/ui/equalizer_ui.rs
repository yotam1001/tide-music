//! Settings → Audio equalizer presets, synthetic and without playback.
// Click coordinates assume the Windows default font metrics; on macOS the
// settings text wraps differently and shifts the chip grid by a row.
#![cfg(not(target_os = "macos"))]
use crate::harness::{click, settled, stepped_app};
use slint::ComponentHandle;
use std::{cell::RefCell, rc::Rc};
use tide_music::*;

#[test]
fn equalizer_chips_choose_each_preset() {
    let (window, ui) = stepped_app();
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
    settled(&window, 1140, 1000, "equalizer-off");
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
        settled(&window, 1140, 1000, &format!("equalizer-{index}"));
        assert_eq!(
            chosen.borrow().last(),
            Some(&index),
            "chip for preset {index}"
        );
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
        settled(&window, 1140, 1000, &format!("crossfade-{seconds}"));
    }
    assert_eq!(*lengths.borrow(), [3, 6, 9, 12, 0]);
    click(&ui, 1054.0, 533.0);
    settled(&window, 1140, 1000, "fade-on");
    assert_eq!(*fades.borrow(), 1, "Fade between songs switch");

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
    settled(&window, 1140, 1000, "bit-perfect-on");
    assert_eq!(*toggles.borrow(), 1, "Bit-perfect switch");
    ui.set_settings_page(SettingsPage::Playback);
    settled(&window, 1140, 1000, "bit-perfect-playback");
    let before = lengths.borrow().len();
    click(&ui, 688.0, 468.0);
    assert_eq!(
        lengths.borrow().len(),
        before,
        "crossfade must be locked in bit-perfect mode"
    );
}
