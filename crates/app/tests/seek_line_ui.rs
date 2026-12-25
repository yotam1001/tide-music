//! The seek line glides while Tide has focus and only follows the reported
//! position, once a second, while another app does.
use slint::platform::software_renderer::{MinimalSoftwareWindow, RepaintBufferType};
use slint::{ComponentHandle, PhysicalSize, Rgb8Pixel};
use std::{cell::Cell, rc::Rc, time::Duration};
use tide_music::*;

const WIDTH: u32 = 1140;
const HEIGHT: u32 = 800;

struct ClockPlatform {
    window: Rc<MinimalSoftwareWindow>,
    now: Rc<Cell<Duration>>,
}
impl slint::platform::Platform for ClockPlatform {
    fn create_window_adapter(
        &self,
    ) -> Result<Rc<dyn slint::platform::WindowAdapter>, slint::PlatformError> {
        Ok(self.window.clone())
    }
    fn duration_since_start(&self) -> Duration {
        self.now.get()
    }
}

struct Player {
    ui: AppWindow,
    window: Rc<MinimalSoftwareWindow>,
    now: Rc<Cell<Duration>>,
    pixels: Vec<Rgb8Pixel>,
}
impl Player {
    /// Runs the clock for `ticks` steps of 50 ms and counts the frames drawn.
    fn run(&mut self, ticks: u32) -> u32 {
        let mut frames = 0;
        for _ in 0..ticks {
            self.now.set(self.now.get() + Duration::from_millis(50));
            slint::platform::update_timers_and_animations();
            let pixels = &mut self.pixels;
            frames += u32::from(self.window.draw_if_needed(|renderer| {
                renderer.render(pixels, WIDTH as usize);
            }));
        }
        frames
    }
    /// Plays for `seconds`, reporting the position once a second as Tide does
    /// while another app has focus.
    fn play(&mut self, seconds: u32) -> u32 {
        (0..seconds)
            .map(|_| {
                self.ui.set_position(self.ui.get_position() + 1.0);
                self.run(20)
            })
            .sum()
    }
}

#[test]
fn seek_line_rests_between_reports_in_the_background() {
    let window = MinimalSoftwareWindow::new(RepaintBufferType::ReusedBuffer);
    let now = Rc::new(Cell::new(Duration::ZERO));
    slint::platform::set_platform(Box::new(ClockPlatform {
        window: window.clone(),
        now: now.clone(),
    }))
    .unwrap();
    let ui = AppWindow::new().unwrap();
    ui.set_rows(Rc::new(slint::VecModel::from(vec![TrackRow::default()])).into());
    ui.set_current_index(0);
    ui.set_track_title("Song".into());
    ui.set_duration(200.0);
    ui.set_position(100.0);
    ui.set_paused(false);
    ui.global::<ControlMotion>().set_enabled(true);
    ui.show().unwrap();
    window.set_size(PhysicalSize::new(WIDTH, HEIGHT));
    let mut player = Player {
        ui,
        window,
        now,
        pixels: vec![Rgb8Pixel::default(); (WIDTH * HEIGHT) as usize],
    };
    player.run(40); // Let opening animations finish.

    let focused = player.play(4);
    assert!(focused >= 16, "the focused line stopped gliding: {focused}");

    let motion = |player: &Player, away| player.ui.global::<ControlMotion>().set_backgrounded(away);
    motion(&player, true);
    player.play(1);
    let start = player.pixels.clone();
    let away = player.play(4);
    // Up to two frames per report: the bar, then anything that follows it.
    assert!(
        (4..=8).contains(&away),
        "background line drew {away} frames"
    );
    assert_ne!(start, player.pixels, "the background line stopped moving");

    // Back in front: right place at the first report, then gliding again.
    motion(&player, false);
    let back = player.play(4);
    assert!(back >= 16, "the line did not resume: {back}");
}
