//! The suggestion list is one list for the keyboard: songs played from search
//! before, then text suggestions.
use slint::platform::{
    software_renderer::{MinimalSoftwareWindow, RepaintBufferType},
    Key, PointerEventButton, WindowEvent,
};
use slint::{
    ComponentHandle, LogicalPosition, ModelRc, PhysicalSize, Rgb8Pixel, SharedString, VecModel,
};
use std::{cell::RefCell, rc::Rc};
use tide_music::*;

struct TestPlatform(Rc<MinimalSoftwareWindow>);
impl slint::platform::Platform for TestPlatform {
    fn create_window_adapter(
        &self,
    ) -> Result<Rc<dyn slint::platform::WindowAdapter>, slint::PlatformError> {
        Ok(self.0.clone())
    }
}

/// Conditional parts such as the header exist only once they have been drawn.
fn draw(window: &MinimalSoftwareWindow) {
    let mut pixels = vec![Rgb8Pixel::default(); 1140 * 800];
    for _ in 0..3 {
        slint::platform::update_timers_and_animations();
        window.request_redraw();
        window.draw_if_needed(|renderer| {
            renderer.render(&mut pixels, 1140);
        });
    }
}

#[test]
fn arrow_keys_reach_played_songs_before_text_suggestions() {
    let window = MinimalSoftwareWindow::new(RepaintBufferType::NewBuffer);
    slint::platform::set_platform(Box::new(TestPlatform(window.clone()))).unwrap();
    let ui = AppWindow::new().unwrap();
    ui.show().unwrap();
    window.set_size(PhysicalSize::new(1140, 800));
    ui.set_account_connected(true);
    let chosen = Rc::new(RefCell::new(Vec::<String>::new()));
    let log = chosen.clone();
    ui.on_play_recent_pick(move |index| log.borrow_mut().push(format!("pick {index}")));
    let log = chosen.clone();
    ui.on_choose_suggestion(move |text| log.borrow_mut().push(format!("search {text}")));
    // The second remembered song is the one that matches the typed text.
    let picks: Vec<SharedString> = vec!["Other · Artist".into(), "Song · Artist".into()];
    ui.set_recent_picks(ModelRc::new(VecModel::from(picks)));

    let press = |text: SharedString| {
        for event in [
            WindowEvent::KeyPressed { text: text.clone() },
            WindowEvent::KeyReleased { text },
        ] {
            ui.window().dispatch_event(event);
        }
        draw(&window);
    };
    let choose = |downs: usize| {
        draw(&window);
        let (position, button) = (LogicalPosition::new(300.0, 32.0), PointerEventButton::Left);
        for event in [
            WindowEvent::PointerMoved { position },
            WindowEvent::PointerPressed { position, button },
            WindowEvent::PointerReleased { position, button },
        ] {
            ui.window().dispatch_event(event);
        }
        press("s".into());
        ui.set_suggested_picks(ModelRc::new(VecModel::from(vec![1])));
        let suggestions: Vec<SharedString> = vec!["song title".into()];
        ui.set_search_suggestions(ModelRc::new(VecModel::from(suggestions)));
        draw(&window);
        assert!(ui.get_suggestions_open(), "typing opens the list");
        for _ in 0..downs {
            press(Key::DownArrow.into());
        }
        press(Key::Return.into());
        ui.set_source_input("".into());
    };
    choose(1);
    choose(2);
    choose(3);
    assert_eq!(*chosen.borrow(), ["pick 1", "search song title", "pick 1"]);
}
