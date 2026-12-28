//! The rest of a long playlist joins the first songs without moving them.
//! Native, no desktop or account.
use slint::platform::{
    software_renderer::{MinimalSoftwareWindow, RepaintBufferType},
    Key, PointerEventButton, WindowEvent,
};
use slint::{ComponentHandle, LogicalPosition, Model, ModelRc, PhysicalSize, Rgb8Pixel, VecModel};
use std::{cell::Cell, rc::Rc};
use tide_music::*;

const WIDTH: u32 = 1140;
const HEIGHT: u32 = 800;

struct TestPlatform(Rc<MinimalSoftwareWindow>);
impl slint::platform::Platform for TestPlatform {
    fn create_window_adapter(
        &self,
    ) -> Result<Rc<dyn slint::platform::WindowAdapter>, slint::PlatformError> {
        Ok(self.0.clone())
    }
}

fn draw(window: &MinimalSoftwareWindow) -> Vec<Rgb8Pixel> {
    window.set_size(PhysicalSize::new(WIDTH, HEIGHT));
    let mut pixels = vec![Rgb8Pixel::default(); (WIDTH * HEIGHT) as usize];
    for _ in 0..3 {
        slint::platform::update_timers_and_animations();
        window.request_redraw();
        window.draw_if_needed(|renderer| {
            renderer.render(&mut pixels, WIDTH as usize);
        });
    }
    pixels
}

fn click(ui: &AppWindow, x: f32, y: f32) {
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

fn rows(range: std::ops::Range<usize>) -> Vec<TrackRow> {
    range
        .map(|i| TrackRow {
            key: format!("{i:011}").into(),
            title: format!("Song {i}").into(),
            artist: "True North".into(),
            duration: "3:36".into(),
            ..Default::default()
        })
        .collect()
}

/// Pixels of the list right of the scrolled title column that changed, leaving
/// out the scroll bar, whose handle shrinks as the list grows.
fn changed(before: &[Rgb8Pixel], after: &[Rgb8Pixel], top: usize) -> usize {
    let width = WIDTH as usize;
    (top..650)
        .flat_map(|y| (260..width - 20).map(move |x| y * width + x))
        .filter(|&at| before[at] != after[at])
        .count()
}

#[test]
fn the_rest_of_a_playlist_arrives_without_moving_or_acting_on_a_partial_list() {
    let window = MinimalSoftwareWindow::new(RepaintBufferType::NewBuffer);
    slint::platform::set_platform(Box::new(TestPlatform(window.clone()))).unwrap();
    let ui = AppWindow::new().unwrap();
    ui.set_light_mode(false);
    let list = Rc::new(VecModel::from(rows(0..100)));
    ui.set_detail_open(true);
    ui.set_detail_title("Long playlist".into());
    ui.set_detail_rows(ModelRc::from(list.clone()));
    ui.set_detail_partial(true);
    ui.set_detail_busy(true);
    let chosen = Rc::new(Cell::new(-1));
    let picked = chosen.clone();
    ui.on_select_detail_track(move |index| picked.set(index));
    ui.show().unwrap();
    draw(&window);
    assert!(!ui.get_detail_play_enabled() && !ui.get_detail_shuffle_enabled());

    // Scrolled into the list when the remaining songs arrive.
    // A far jump lands on a whole row, so finish with a small scroll.
    ui.set_detail_artwork_y(-20.0 * ui.get_detail_row_height());
    draw(&window);
    let scroll = -20.5 * ui.get_detail_row_height();
    ui.set_detail_artwork_y(scroll);
    let before = draw(&window);
    assert_eq!(ui.get_detail_artwork_y(), scroll);
    list.extend(rows(100..2000));
    ui.set_detail_partial(false);
    ui.set_detail_busy(false);
    let after = draw(&window);
    assert_eq!(ui.get_detail_rows().row_count(), 2000);
    assert_eq!(ui.get_detail_artwork_y(), scroll, "the list moved");
    assert_eq!(changed(&before, &after, 60), 0, "visible rows changed");
    assert!(ui.get_detail_play_enabled() && ui.get_detail_shuffle_enabled());

    // Rows past the first part are reachable and keep their own index.
    ui.set_detail_artwork_y(-1500.0 * ui.get_detail_row_height());
    draw(&window);
    click(&ui, 600.0, 400.0);
    assert!((1490..1520).contains(&chosen.get()), "{}", chosen.get());

    // A song menu that is open when the rest arrives stays open; the new
    // songs join the list once it closes.
    let list = Rc::new(VecModel::from(rows(0..100)));
    ui.set_detail_rows(ModelRc::from(list.clone()));
    ui.set_detail_artwork_y(0.0);
    ui.set_detail_partial(true);
    ui.set_detail_busy(true);
    let closed = draw(&window);
    let queued = Rc::new(Cell::new(-1));
    let picked = queued.clone();
    ui.on_queue_detail_track(move |index, _| picked.set(index));
    click(&ui, 1107.0, 260.0);
    let open = draw(&window);
    let menu_area = |a: &[Rgb8Pixel], b: &[Rgb8Pixel]| {
        let width = WIDTH as usize;
        (320..600)
            .flat_map(|y| (880..1100).map(move |x| y * width + x))
            .filter(|&at| a[at] != b[at])
            .count()
    };
    assert!(
        menu_area(&closed, &open) > 1000,
        "the song menu did not open"
    );
    list.extend(rows(100..2000));
    ui.set_detail_partial(false);
    ui.set_detail_busy(false);
    let complete = draw(&window);
    assert_eq!(
        menu_area(&open, &complete),
        0,
        "the song menu closed or moved"
    );
    for key in [Key::DownArrow, Key::Return] {
        let text: slint::SharedString = key.into();
        ui.window()
            .dispatch_event(WindowEvent::KeyPressed { text: text.clone() });
        ui.window()
            .dispatch_event(WindowEvent::KeyReleased { text });
    }
    assert!((0..3).contains(&queued.get()), "{}", queued.get());
    draw(&window);
    ui.set_detail_artwork_y(-1500.0 * ui.get_detail_row_height());
    draw(&window);
    click(&ui, 600.0, 400.0);
    assert!((1490..1520).contains(&chosen.get()), "{}", chosen.get());

    // A failed remainder is not the whole playlist.
    ui.set_detail_partial(true);
    draw(&window);
    assert!(!ui.get_detail_play_enabled() && !ui.get_detail_shuffle_enabled());
}
