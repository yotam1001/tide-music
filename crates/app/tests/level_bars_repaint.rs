//! How often, and how much of the window, the level bars repaint. The clock is
//! virtual, so the counts are exact and do not depend on the machine.
use slint::platform::software_renderer::{MinimalSoftwareWindow, RepaintBufferType};
use slint::{ComponentHandle, ModelRc, PhysicalSize, Rgb8Pixel, SharedString, VecModel};
use std::{cell::Cell, rc::Rc, time::Duration};
use tide_music::{AppWindow, ControlMotion, Theme, TrackRow};

const WIDTH: u32 = 1280;
const HEIGHT: u32 = 720;

thread_local!(static CLOCK: Cell<Duration> = const { Cell::new(Duration::ZERO) });

struct Platform(Rc<MinimalSoftwareWindow>);
impl slint::platform::Platform for Platform {
    fn create_window_adapter(
        &self,
    ) -> Result<Rc<dyn slint::platform::WindowAdapter>, slint::PlatformError> {
        Ok(self.0.clone())
    }
    fn duration_since_start(&self) -> Duration {
        CLOCK.get()
    }
}

struct Screen {
    window: Rc<MinimalSoftwareWindow>,
    pixels: Vec<Rgb8Pixel>,
}

#[derive(Default, Debug)]
struct Painted {
    frames: usize,
    most_areas: usize,
    largest: u32,
    /// Left, top, right and bottom of the last area painted.
    last: [u32; 4],
}

impl Screen {
    /// Run the window as a display with this refresh rate would.
    fn run(&mut self, hertz: u32, millis: u32) -> Painted {
        let mut painted = Painted::default();
        for _ in 0..hertz * millis / 1000 {
            CLOCK.set(CLOCK.get() + Duration::from_secs(1) / hertz);
            slint::platform::update_timers_and_animations();
            let pixels = &mut self.pixels;
            self.window.draw_if_needed(|renderer| {
                let region = renderer.render(pixels, WIDTH as usize);
                let areas: Vec<_> = region.iter().map(|(_, s)| s.width * s.height).collect();
                let total = areas.iter().sum::<u32>();
                if total > 0 {
                    painted.frames += 1;
                    painted.most_areas = painted.most_areas.max(areas.len());
                    painted.largest = painted.largest.max(total);
                    let (at, size) = (region.bounding_box_origin(), region.bounding_box_size());
                    let (x, y) = (at.x as u32, at.y as u32);
                    painted.last = [x, y, x + size.width, y + size.height];
                }
            });
        }
        painted
    }

    /// Where the screen differs from a full repaint of the same state. The next
    /// frame repaints everything, so the stretch after this starts clean.
    fn stale(&self) -> Vec<(u32, u32)> {
        let mut full = vec![Rgb8Pixel::default(); self.pixels.len()];
        self.window.request_redraw();
        self.window.draw_if_needed(|renderer| {
            renderer.set_repaint_buffer_type(RepaintBufferType::NewBuffer);
            renderer.render(&mut full, WIDTH as usize);
            renderer.set_repaint_buffer_type(RepaintBufferType::ReusedBuffer);
        });
        (0..self.pixels.len())
            .filter(|&i| self.pixels[i] != full[i])
            .map(|i| (i as u32 % WIDTH, i as u32 / WIDTH))
            .collect()
    }

    /// Everything stops, and no trace of the bars is left behind.
    fn assert_still(&mut self, state: &str, [left, top, right, bottom]: [u32; 4]) {
        self.run(60, 1000);
        let painted = self.run(60, 1000);
        assert_eq!(painted.frames, 0, "{state}: {painted:?}");
        assert!(!self.window.has_active_animations(), "{state}");
        // Only the bars' own spot: Slint 1.18 blends a whole icon again when
        // part of it is repainted, which page changes do elsewhere.
        let mut stale = self.stale();
        stale.retain(|(x, y)| (left..right).contains(x) && (top..bottom).contains(y));
        assert!(stale.is_empty(), "{state}: {stale:?}");
        self.run(60, 100);
    }
}

fn rows(count: usize) -> ModelRc<TrackRow> {
    ModelRc::new(VecModel::from(
        (0..count)
            .map(|i| TrackRow {
                key: format!("k{i}").into(),
                title: format!("Synthetic song {i}").into(),
                artist: "Synthetic artist".into(),
                ..Default::default()
            })
            .collect::<Vec<_>>(),
    ))
}

#[test]
fn level_bars_repaint_a_small_area_a_few_times_a_second() {
    let window = MinimalSoftwareWindow::new(RepaintBufferType::ReusedBuffer);
    slint::platform::set_platform(Box::new(Platform(window.clone()))).unwrap();
    let ui = AppWindow::new().unwrap();
    ui.show().unwrap();
    window.set_size(PhysicalSize::new(WIDTH, HEIGHT));
    let mut screen = Screen {
        window,
        pixels: vec![Rgb8Pixel::default(); (WIDTH * HEIGHT) as usize],
    };
    let motion = ui.global::<ControlMotion>();
    motion.set_enabled(true);
    ui.set_rows(rows(200));
    ui.set_current_index(3);
    ui.set_track_title(SharedString::from("Synthetic song 3"));
    // No duration yet, so the seek line rests and only the bars can repaint.
    ui.set_duration(0.0);
    ui.set_paused(false);
    ui.set_queue_open(true);
    screen.run(60, 1500);

    // 16.7 steps a second whatever the display, and only the bars' own area.
    let mut bars = [0; 4];
    for hertz in [60, 144, 320] {
        let painted = screen.run(hertz, 3000);
        assert!(
            (45..=51).contains(&painted.frames),
            "{hertz} Hz: {painted:?}"
        );
        assert_eq!(painted.most_areas, 1, "{hertz} Hz: {painted:?}");
        assert!(painted.largest <= 18 * 16, "{hertz} Hz: {painted:?}");
        bars = painted.last;
    }

    // With the seek line moving too, the areas stay apart instead of merging.
    ui.set_duration(214.0);
    screen.run(60, 1000);
    let painted = screen.run(60, 3000);
    assert!(painted.largest < WIDTH * HEIGHT / 50, "{painted:?}");

    // Every step leaves the same picture a full repaint would, in both themes.
    for light in [false, true] {
        ui.global::<Theme>().set_light(light);
        screen.run(60, 1000);
        // Comparing also starts the next stretch from a clean screen.
        screen.stale();
        screen.run(60, 4000);
        assert_eq!(screen.stale(), [], "light: {light}");
    }

    // Two sets of bars at once: the queue and the playlist page.
    ui.set_duration(0.0);
    ui.set_detail_title("Synthetic playlist".into());
    ui.set_detail_has_cover(true);
    ui.set_detail_rows(rows(200));
    ui.set_detail_open(true);
    screen.run(60, 1500);
    screen.stale();
    screen.run(60, 100);
    let painted = screen.run(60, 3000);
    assert!(painted.frames <= 102, "{painted:?}");
    assert!(painted.largest <= 2 * 18 * 16, "{painted:?}");
    assert_eq!(screen.stale(), []);
    ui.set_detail_open(false);

    // Resting states draw nothing at all, and moving again starts cleanly.
    ui.set_paused(true);
    screen.assert_still("paused", bars);
    ui.set_paused(false);
    motion.set_backgrounded(true);
    screen.assert_still("unfocused", bars);
    motion.set_backgrounded(false);
    motion.set_enabled(false);
    screen.assert_still("Motion off", bars);
    motion.set_enabled(true);
    assert!(screen.run(60, 1000).frames > 10);

    // Bars that are not on screen stop costing anything.
    ui.set_queue_artwork_y(-4000.0);
    screen.assert_still("scrolled away", bars);
    ui.set_queue_artwork_y(0.0);
    assert!(screen.run(60, 1000).frames > 10);
    ui.set_queue_open(false);
    screen.assert_still("queue closed", bars);
    ui.set_queue_open(true);
    ui.set_collapsed(true);
    screen.assert_still("Mini", bars);
}
