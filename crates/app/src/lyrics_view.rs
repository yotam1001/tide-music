//! Connects the lyrics canvas to the page: the song's clock, the pictures the
//! page shows, and where its lines can be clicked.
use crate::lyrics_canvas::{Canvas, Line, Place};
use crate::{AppWindow, LyricPlace, LyricsCanvas};
use slint::{
    ComponentHandle, Image, Model, ModelRc, Rgba8Pixel, SharedPixelBuffer, VecModel, Weak,
};
use std::{cell::RefCell, rc::Rc};

/// Device pixels; the page stacks the bands this far apart.
const BAND: usize = 64;

struct View {
    canvas: Canvas,
    bands: Rc<VecModel<Image>>,
    /// What the bands show, to repaint only those that change.
    shown: Vec<u8>,
    ink: [u8; 3],
    places: Vec<Place>,
    /// The last frame's time and song position, in milliseconds.
    tick: Option<f64>,
    position: f64,
    heard: Option<(f64, bool)>,
    running: bool,
}
impl View {
    fn new() -> Self {
        Self {
            canvas: Canvas::default(),
            bands: Rc::new(VecModel::default()),
            shown: Vec::new(),
            ink: [0; 3],
            places: Vec::new(),
            tick: None,
            position: 0.0,
            heard: None,
            running: false,
        }
    }

    /// Run on from the last frame. Reports of the song's position come about
    /// ten times a second; lean towards them gently so that nothing jerks.
    fn keep_time(&mut self, tick: f64) -> f32 {
        let passed = self.tick.map_or(0.0, |last| (tick - last).max(0.0));
        self.tick = Some(tick);
        if self.running {
            self.position += passed;
        }
        if let Some((heard, running)) = self.heard.take() {
            let off = heard - self.position;
            if running && self.running && off.abs() < 250.0 {
                self.position += off * 0.1;
            } else {
                self.position = heard;
            }
            self.running = running;
        }
        (passed / 1000.0) as f32
    }

    fn publish(&mut self, ui: &AppWindow, light_theme: bool) {
        let ink = if light_theme {
            [0x69, 0x31, 0x43]
        } else {
            [0xff, 0xf7, 0xfa]
        };
        let (light, width, height) = self.canvas.light();
        let all = self.shown.len() != light.len()
            || self.ink != ink
            || self.bands.row_count() != height.div_ceil(BAND);
        if all {
            self.bands
                .set_vec(vec![Image::default(); height.div_ceil(BAND)]);
            self.shown = vec![0; light.len()];
            self.ink = ink;
        }
        if width > 0 {
            let shade: Vec<Rgba8Pixel> = (0..=255_u32)
                .map(|a| {
                    // Faint ink is harder to read on a light page.
                    let a = if light_theme {
                        ((a as f32 / 255.0).powf(0.65) * 255.0).round() as u32
                    } else {
                        a
                    };
                    let [r, g, b] = ink.map(|c| (u32::from(c) * a / 255) as u8);
                    Rgba8Pixel::new(r, g, b, a as u8)
                })
                .collect();
            let rows = light
                .chunks(width * BAND)
                .zip(self.shown.chunks_mut(width * BAND));
            for (index, (new, old)) in rows.enumerate() {
                if new == old {
                    continue;
                }
                old.copy_from_slice(new);
                let image = if new.iter().all(|&light| light == 0) {
                    Image::default()
                } else {
                    let mut pixels =
                        SharedPixelBuffer::new(width as u32, (new.len() / width) as u32);
                    for (pixel, &light) in pixels.make_mut_slice().iter_mut().zip(new) {
                        *pixel = shade[usize::from(light)];
                    }
                    Image::from_rgba8_premultiplied(pixels)
                };
                self.bands.set_row_data(index, image);
            }
        }
        let page = ui.global::<LyricsCanvas>();
        page.set_scrolled(self.canvas.scrolled());
        let places = self.canvas.places();
        if places != self.places {
            page.set_places(ModelRc::new(VecModel::from(
                places
                    .iter()
                    .map(|place| LyricPlace {
                        top: place.top,
                        height: place.height,
                    })
                    .collect::<Vec<_>>(),
            )));
            self.places = places;
        }
    }
}

/// The lyrics page's canvas. Everything it holds goes when the page closes.
#[derive(Clone)]
pub struct LyricsView {
    view: Rc<RefCell<View>>,
    ui: Weak<AppWindow>,
}
impl LyricsView {
    pub fn install(ui: &AppWindow) -> Self {
        let this = Self {
            view: Rc::new(RefCell::new(View::new())),
            ui: ui.as_weak(),
        };
        let page = ui.global::<LyricsCanvas>();
        page.set_bands(this.view.borrow().bands.clone().into());
        let view = this.clone();
        page.on_frame(
            move |tick, width, height, scale, light, motion, following, hovered| {
                let Some(ui) = view.ui.upgrade() else {
                    return;
                };
                let mut v = view.view.borrow_mut();
                let side = |length: f32| length.round().clamp(0.0, 8192.0) as usize;
                let dt = v.keep_time(f64::from(tick));
                v.canvas.resize(side(width), side(height), scale);
                v.canvas.set_style(motion, !light);
                v.canvas.set_following(following);
                v.canvas.hover(usize::try_from(hovered).ok());
                let position = v.position;
                v.canvas.frame(position, dt);
                v.publish(&ui, light);
                let moving = motion && v.canvas.moving();
                drop(v);
                ui.global::<LyricsCanvas>().set_moving(moving);
            },
        );
        let view = this.clone();
        page.on_scroll(move |pixels| {
            view.view.borrow_mut().canvas.scroll_by(pixels);
            view.wake();
        });
        this
    }
    /// Ask the page for at least one more frame.
    fn wake(&self) {
        if let Some(ui) = self.ui.upgrade() {
            ui.global::<LyricsCanvas>().set_moving(true);
        }
    }
    pub fn set_lines(&self, lines: Vec<Line>, synced: bool) {
        self.view.borrow_mut().canvas.set_lines(lines, synced);
        self.wake();
    }
    /// Tell the page where the song is, in milliseconds, and if it is playing.
    pub fn set_position(&self, position: f64, running: bool) {
        let mut v = self.view.borrow_mut();
        let changed = running || v.running || position != v.position;
        v.heard = Some((position, running));
        drop(v);
        if changed {
            self.wake();
        }
    }
    pub fn clear(&self) {
        let mut v = self.view.borrow_mut();
        let bands = v.bands.clone();
        bands.set_vec(Vec::new());
        *v = View {
            bands,
            ..View::new()
        };
        drop(v);
        if let Some(ui) = self.ui.upgrade() {
            ui.global::<LyricsCanvas>().set_places(ModelRc::default());
        }
    }
}
