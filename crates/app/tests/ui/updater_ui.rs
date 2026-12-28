//! Synthetic native updater controls. No network, account or installer is used.
use crate::harness::{click, settled, stepped_app};
use slint::ComponentHandle;
use std::{cell::Cell, rc::Rc};

#[test]
fn header_updates_remain_reachable_without_interrupting_playback() {
    let (window, ui) = stepped_app();
    ui.set_update_available(true);
    ui.set_update_installable(true);
    ui.set_track_title("Synthetic update fixture".into());
    let downloads = Rc::new(Cell::new(0));
    let restarts = Rc::new(Cell::new(0));
    let cancellations = Rc::new(Cell::new(0));
    let playback = Rc::new(Cell::new(0));
    let d = downloads.clone();
    let r = restarts.clone();
    let weak = ui.as_weak();
    ui.on_install_update(move || {
        let ui = weak.upgrade().unwrap();
        if ui.get_update_phase() == 2 {
            r.set(r.get() + 1);
        } else {
            d.set(d.get() + 1);
            ui.set_update_phase(1);
            ui.set_update_progress(37.0);
            ui.set_update_busy(true);
            // The same status text the updater sets in the app.
            ui.set_update_status("Tide checks the download before it installs.".into());
        }
    });
    let c = cancellations.clone();
    let weak = ui.as_weak();
    ui.on_cancel_update(move || {
        c.set(c.get() + 1);
        let ui = weak.upgrade().unwrap();
        ui.set_update_phase(3);
    });
    let p = playback.clone();
    ui.on_toggle_pause(move || p.set(p.get() + 1));
    ui.show().unwrap();
    for &light in crate::support::themes() {
        ui.set_light_mode(light);
        let theme = if light { "light" } else { "dark" };
        ui.set_update_panel_open(false);
        ui.set_update_phase(0);
        ui.set_update_busy(false);
        ui.set_update_progress(0.0);
        ui.set_update_status("About 48 MB to download".into());
        ui.set_update_version("1.0.0".into());
        settled(&window, 1140, 800, &format!("updater-available-{theme}"));
        click(&ui, 982.0, 32.0);
        assert!(
            ui.get_update_panel_open(),
            "Update panel is reachable from the header"
        );
        settled(&window, 1140, 800, &format!("updater-dialog-{theme}"));
        let d = downloads.get();
        click(&ui, 570.0, 443.0);
        assert_eq!(downloads.get(), d + 1, "Update action is not reachable");
        settled(&window, 1140, 800, &format!("updater-downloading-{theme}"));
        click(&ui, 570.0, 443.0);
        assert_eq!(
            downloads.get(),
            d + 1,
            "Busy update started another download"
        );
        let c = cancellations.get();
        click(&ui, 734.0, 443.0);
        assert_eq!(cancellations.get(), c + 1, "Cancel is not reachable");
        settled(&window, 1140, 800, "updater-canceling");
        click(&ui, 734.0, 443.0);
        assert_eq!(cancellations.get(), c + 1);
        ui.set_update_phase(2);
        ui.set_update_busy(false);
        ui.set_update_progress(100.0);
        ui.set_update_status("Update verified and ready. Restart when convenient.".into());
        settled(&window, 1140, 800, &format!("updater-ready-{theme}"));
        let r = restarts.get();
        click(&ui, 570.0, 443.0);
        assert_eq!(restarts.get(), r + 1, "Restart is not reachable");
        ui.set_update_phase(4);
        ui.set_update_busy(true);
        settled(&window, 1140, 800, "updater-preparing-restart");
        click(&ui, 570.0, 443.0);
        assert_eq!(
            restarts.get(),
            r + 1,
            "Preparing started a duplicate restart"
        );
        let c = cancellations.get();
        click(&ui, 734.0, 443.0);
        assert_eq!(
            cancellations.get(),
            c + 1,
            "Preparing restart could not be canceled"
        );
        ui.set_update_phase(2);
        ui.set_update_busy(false);
        settled(&window, 1140, 800, "updater-retry-restart");
        click(&ui, 570.0, 443.0);
        assert_eq!(
            restarts.get(),
            r + 2,
            "Restart remained blocked after a failed/canceled attempt"
        );
        assert_eq!(playback.get(), 0);
    }
    click(&ui, 721.0, 495.0);
    assert!(!ui.get_update_panel_open());

    // A portable copy can recheck installation eligibility even at minimum size.
    ui.set_update_phase(0);
    ui.set_update_installable(false);
    let checks = Rc::new(Cell::new(0));
    let count = checks.clone();
    let weak = ui.as_weak();
    ui.on_check_updates(move || {
        count.set(count.get() + 1);
        weak.upgrade().unwrap().set_update_installable(true);
    });
    settled(&window, 650, 420, "updater-narrow-header");
    click(&ui, 492.0, 32.0);
    assert!(ui.get_update_panel_open());
    settled(&window, 650, 420, "updater-narrow-recheck");
    click(&ui, 325.0, 243.0);
    assert_eq!(checks.get(), 1);
    settled(&window, 650, 420, "updater-narrow-download");
    let before = downloads.get();
    click(&ui, 325.0, 243.0);
    assert_eq!(downloads.get(), before + 1);
    assert_eq!(playback.get(), 0);
}
