//! Whether this is a good moment for optional work nobody has asked for yet.
use windows::core::BOOL;
use windows::Win32::System::{
    SystemInformation::{GlobalMemoryStatusEx, MEMORYSTATUSEX},
    Threading::GetCurrentProcessId,
};
use windows::Win32::UI::Shell::{
    SHQueryUserNotificationState, QUERY_USER_NOTIFICATION_STATE, QUNS_BUSY, QUNS_NOT_PRESENT,
    QUNS_PRESENTATION_MODE, QUNS_RUNNING_D3D_FULL_SCREEN,
};
use windows::Win32::UI::WindowsAndMessaging::{GetForegroundWindow, GetWindowThreadProcessId};

/// Getting a song ready briefly needs about 350 MB.
const ENOUGH_MEMORY: u64 = 1024 * 1024 * 1024;

// Declared here because each extra `windows` feature rebuilds the UI toolkit.
windows::core::link!("kernel32.dll" "system" fn GetSystemPowerStatus(status: *mut PowerStatus) -> BOOL);

#[repr(C)]
#[derive(Default)]
struct PowerStatus {
    line: u8,
    battery: u8,
    percent: u8,
    saver: u8,
    seconds_left: u32,
    seconds_full: u32,
}

/// `None` when Windows did not say, which never counts against the work.
#[derive(Clone, Copy, Debug, Default)]
struct Moment {
    free_memory: Option<u64>,
    battery_saver: Option<bool>,
    /// Another app has the foreground; a full-screen Tide is no obstacle.
    elsewhere: bool,
    attention: Option<QUERY_USER_NOTIFICATION_STATE>,
}

impl Moment {
    fn suits_optional_work(&self) -> bool {
        // A game, a presentation, another full-screen app, or a locked screen.
        let occupied = [
            QUNS_NOT_PRESENT,
            QUNS_BUSY,
            QUNS_RUNNING_D3D_FULL_SCREEN,
            QUNS_PRESENTATION_MODE,
        ];
        self.free_memory.is_none_or(|free| free >= ENOUGH_MEMORY)
            && self.battery_saver != Some(true)
            && !(self.elsewhere && self.attention.is_some_and(|s| occupied.contains(&s)))
    }

    fn now() -> Self {
        let mut memory = MEMORYSTATUSEX {
            dwLength: std::mem::size_of::<MEMORYSTATUSEX>() as u32,
            ..Default::default()
        };
        let mut power = PowerStatus::default();
        let mut owner = 0;
        // SAFETY: every pointer is to a live, correctly sized local.
        unsafe {
            GetWindowThreadProcessId(GetForegroundWindow(), Some(&mut owner));
            Self {
                free_memory: GlobalMemoryStatusEx(&mut memory)
                    .is_ok()
                    .then_some(memory.ullAvailPhys),
                battery_saver: GetSystemPowerStatus(&mut power)
                    .as_bool()
                    .then_some(power.saver == 1),
                elsewhere: owner != GetCurrentProcessId(),
                attention: SHQueryUserNotificationState().ok(),
            }
        }
    }
}

/// Asks Windows about free memory, battery saver and full-screen apps.
pub fn suits_optional_work() -> bool {
    Moment::now().suits_optional_work()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn optional_work_needs_memory_and_no_battery_saver() {
        for (free_memory, battery_saver, suits) in [
            // An answer Windows cannot give is not a reason to hold back.
            (None, None, true),
            (Some(ENOUGH_MEMORY), Some(false), true),
            (Some(ENOUGH_MEMORY - 1), Some(false), false),
            (Some(ENOUGH_MEMORY), Some(true), false),
        ] {
            let moment = Moment {
                free_memory,
                battery_saver,
                ..Default::default()
            };
            assert_eq!(moment.suits_optional_work(), suits, "{moment:?}");
        }
    }

    #[test]
    fn only_another_apps_full_screen_holds_work_back() {
        for state in 1..=7 {
            let moment = |elsewhere| Moment {
                elsewhere,
                attention: Some(QUERY_USER_NOTIFICATION_STATE(state)),
                ..Default::default()
            };
            assert_eq!(moment(true).suits_optional_work(), state > 4, "{state}");
            assert!(moment(false).suits_optional_work());
        }
    }

    #[test]
    fn windows_answers_every_question() {
        let started = std::time::Instant::now();
        let moment = Moment::now();
        println!("{moment:?} in {:?}", started.elapsed());
        assert!(moment.free_memory.is_some_and(|free| free > 0));
        assert!(moment.battery_saver.is_some());
    }
}
