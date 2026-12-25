//! A clock the tests move by hand, so animations settle without real waiting
//! and a slow machine draws the same frames as a fast one.
use std::{cell::Cell, time::Duration};

thread_local!(static NOW: Cell<Duration> = const { Cell::new(Duration::ZERO) });

pub fn now() -> Duration {
    NOW.get()
}
pub fn advance_ms(milliseconds: u64) {
    NOW.set(NOW.get() + Duration::from_millis(milliseconds));
}
/// Themes change colours, not targets, so behaviour is checked in one theme.
/// Exporting review screenshots still covers both.
#[allow(dead_code)] // The lyrics lifecycle test shares only the clock.
pub fn themes() -> &'static [bool] {
    if std::env::var_os("TIDE_UI_REVIEW_DIR").is_some() {
        &[false, true]
    } else {
        &[false]
    }
}
