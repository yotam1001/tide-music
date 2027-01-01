//! Draws the lyrics page's text: words that swell, rise, fill and glow, lines
//! that blur with distance, and the dots of an instrumental break.
//!
//! Slint's software renderer cannot scale or blur text, or place it between
//! pixels, so this paints one coverage bitmap per frame. It is plain drawing
//! code: no Slint, network, account or playback. The motion follows the public
//! behaviour of Spicy Lyrics; none of its code is used.
use std::borrow::Cow;
use std::f32::consts::PI;
use swash::zeno::{Command, Mask, Origin, Transform, Vector, Verb};

/// Inter Bold (SIL OFL 1.1), subset and renamed. Other scripts use system fonts.
static FONT: &[u8] = include_bytes!("../assets/TideLyrics-Bold.ttf");

/// A line as it is sung. Times are in milliseconds.
#[derive(Clone, Debug, Default, PartialEq)]
pub struct Line {
    pub text: String,
    pub start: f64,
    pub end: f64,
    /// Words or syllables, if each has its own time.
    pub words: Vec<TimedWord>,
}
#[derive(Clone, Debug, PartialEq)]
pub struct TimedWord {
    pub text: String,
    pub start: f64,
    pub end: f64,
    /// The next one continues the same written word.
    pub joined: bool,
}

/// A gap at least this long between lines is an instrumental break.
pub const BREAK_MS: f64 = 3000.0;
/// The dots close this long before the singing starts again.
const DOTS_CLOSE_MS: f64 = 500.0;
/// A word held this long is sung letter by letter.
const HELD_MS: f64 = 1000.0;

// ---- Motion ---------------------------------------------------------------

/// A damped spring, solved exactly so the frame rate does not change its path.
#[derive(Clone, Copy, Debug)]
struct Spring {
    at: f32,
    speed: f32,
    goal: f32,
    omega: f32,
    damping: f32,
}
impl Spring {
    fn new(at: f32, hertz: f32, damping: f32) -> Self {
        let omega = hertz * 2.0 * PI;
        Self {
            at,
            speed: 0.0,
            goal: at,
            omega,
            damping,
        }
    }
    fn jump(&mut self, to: f32) {
        (self.at, self.goal, self.speed) = (to, to, 0.0);
    }
    fn step(&mut self, goal: f32, dt: f32) -> f32 {
        self.goal = goal;
        let (x, v, w, z) = (self.at - goal, self.speed, self.omega, self.damping);
        if z >= 1.0 {
            let decay = (-w * dt).exp();
            let slope = v + w * x;
            self.at = goal + (x + slope * dt) * decay;
            self.speed = (v - w * slope * dt) * decay;
        } else {
            let wd = w * (1.0 - z * z).sqrt();
            let decay = (-z * w * dt).exp();
            let (sin, cos) = (wd * dt).sin_cos();
            let b = (v + z * w * x) / wd;
            self.at = goal + decay * (x * cos + b * sin);
            self.speed = decay * (v * cos - (z * w * b + wd * x) * sin);
        }
        self.at
    }
    fn resting(&self) -> bool {
        (self.at - self.goal).abs() < 3e-4 && self.speed.abs() < 1e-2
    }
}

/// A smooth curve through a few points (a natural cubic spline).
struct Curve {
    points: Vec<(f32, f32)>,
    bend: Vec<f32>,
}
impl Curve {
    fn new(points: &[(f32, f32)]) -> Self {
        let n = points.len();
        let (mut upper, mut right) = (vec![0.0; n], vec![0.0; n]);
        for i in 1..n - 1 {
            let (a, b, c) = (points[i - 1], points[i], points[i + 1]);
            let (before, after) = (b.0 - a.0, c.0 - b.0);
            let slope = 6.0 * ((c.1 - b.1) / after - (b.1 - a.1) / before);
            let pivot = 2.0 * (before + after) - before * upper[i - 1];
            upper[i] = after / pivot;
            right[i] = (slope - before * right[i - 1]) / pivot;
        }
        let mut bend = vec![0.0; n];
        for i in (1..n - 1).rev() {
            bend[i] = right[i] - upper[i] * bend[i + 1];
        }
        Self {
            points: points.to_vec(),
            bend,
        }
    }
    fn at(&self, x: f32) -> f32 {
        let last = self.points.len() - 2;
        let i = (0..last)
            .find(|&i| x < self.points[i + 1].0)
            .unwrap_or(last);
        let ((x0, y0), (x1, y1)) = (self.points[i], self.points[i + 1]);
        let h = x1 - x0;
        let (a, b) = ((x1 - x) / h, (x - x0) / h);
        let bow = (a * a * a - a) * self.bend[i] + (b * b * b - b) * self.bend[i + 1];
        a * y0 + b * y1 + bow * h * h / 6.0
    }
}

struct Curves {
    word_size: Curve,
    word_rise: Curve,
    letter_size: Curve,
    letter_rise: Curve,
    glow: Curve,
    line_glow: Curve,
    dot_size: Curve,
    dot_rise: Curve,
    dot_glow: Curve,
    dot_light: Curve,
}
impl Curves {
    fn new() -> Self {
        let curve = Curve::new;
        Self {
            word_size: curve(&[(0.0, 0.95), (0.7, 1.04), (1.0, 1.0)]),
            word_rise: curve(&[(0.0, 0.01), (0.9, -1.0 / 60.0), (1.0, 0.0)]),
            letter_size: curve(&[(0.0, 0.95), (0.7, 1.175), (1.0, 1.0)]),
            letter_rise: curve(&[(0.0, 0.01), (0.9, -1.0 / 56.0), (1.0, 0.0)]),
            glow: curve(&[(0.0, 0.0), (0.15, 1.0), (0.6, 1.0), (1.0, 0.0)]),
            line_glow: curve(&[(0.0, 0.0), (0.5, 1.0), (1.0, 0.0)]),
            dot_size: curve(&[(0.0, 0.75), (0.7, 1.05), (1.0, 1.0)]),
            dot_rise: curve(&[(0.0, 0.0), (0.9, -0.12), (1.0, 0.0)]),
            dot_glow: curve(&[(0.0, 0.0), (0.6, 1.0), (1.0, 1.0)]),
            dot_light: curve(&[(0.0, 0.35), (0.6, 1.0), (1.0, 1.0)]),
        }
    }
}

/// A CSS-style timing curve.
fn ease(x: f32, (x1, y1, x2, y2): (f32, f32, f32, f32)) -> f32 {
    if x <= 0.0 || x >= 1.0 {
        return x.clamp(0.0, 1.0);
    }
    let bezier = |t: f32, a: f32, b: f32| {
        let u = 1.0 - t;
        3.0 * u * u * t * a + 3.0 * u * t * t * b + t * t * t
    };
    let (mut low, mut high) = (0.0, 1.0);
    for _ in 0..20 {
        let middle = (low + high) / 2.0;
        if bezier(middle, x1, x2) < x {
            low = middle;
        } else {
            high = middle;
        }
    }
    bezier((low + high) / 2.0, y1, y2)
}
const EASE: (f32, f32, f32, f32) = (0.25, 0.1, 0.25, 1.0);
const FADE: (f32, f32, f32, f32) = (0.61, 1.0, 0.88, 1.0);
const SWAY: (f32, f32, f32, f32) = (0.37, 0.0, 0.63, 1.0);
const GLIDE: (f32, f32, f32, f32) = (0.22, 1.0, 0.36, 1.0);
/// The dots swell a little before they close.
const CLOSE: [(f32, f32); 14] = [
    (0.0, 0.0),
    (0.094, -0.006),
    (0.18, -0.029),
    (0.433, -0.157),
    (0.514, -0.185),
    (0.559, -0.189),
    (0.6, -0.182),
    (0.639, -0.163),
    (0.676, -0.133),
    (0.723, -0.074),
    (0.767, 0.006),
    (0.85, 0.238),
    (0.927, 0.566),
    (1.0, 1.0),
];

/// A value on its way from one place to another.
#[derive(Clone, Copy, Debug)]
struct Fade {
    from: f32,
    to: f32,
    since: f32,
}
impl Fade {
    fn still(at: f32) -> Self {
        Self {
            from: at,
            to: at,
            since: f32::NEG_INFINITY,
        }
    }
    fn at(&self, now: f32, seconds: f32, curve: (f32, f32, f32, f32)) -> f32 {
        let passed = ((now - self.since) / seconds).clamp(0.0, 1.0);
        self.from + (self.to - self.from) * ease(passed, curve)
    }
    fn aim(&mut self, to: f32, now: f32, seconds: f32, curve: (f32, f32, f32, f32)) {
        if to != self.to {
            *self = Self {
                from: self.at(now, seconds, curve),
                to,
                since: now,
            };
        }
    }
    fn moving(&self, now: f32, seconds: f32) -> bool {
        self.from != self.to && now - self.since < seconds
    }
}

// ---- Bitmaps ---------------------------------------------------------------

/// Coverage, one byte a pixel, placed on the page.
#[derive(Clone, Debug, Default, PartialEq)]
struct Sprite {
    left: i32,
    top: i32,
    width: usize,
    height: usize,
    cover: Vec<u8>,
}
impl Sprite {
    fn draw(outline: &[Command], placed: Transform) -> Self {
        if outline.is_empty() {
            return Self::default();
        }
        let (cover, place) = Mask::new(outline)
            .origin(Origin::TopLeft)
            .transform(Some(placed))
            .render();
        Self {
            left: place.left,
            top: place.top,
            width: place.width as usize,
            height: place.height as usize,
            cover,
        }
    }
    /// Blurred as CSS shadows are: `radius` is twice the standard deviation.
    fn blurred(&self, radius: f32) -> Self {
        let sigma = radius / 2.0;
        if sigma < 0.05 || self.cover.is_empty() {
            return self.clone();
        }
        let reach = (sigma * 3.0).ceil() as usize;
        let mut kernel: Vec<f32> = (0..=2 * reach)
            .map(|i| {
                let x = i as f32 - reach as f32;
                (-x * x / (2.0 * sigma * sigma)).exp()
            })
            .collect();
        let sum: f32 = kernel.iter().sum();
        kernel.iter_mut().for_each(|weight| *weight /= sum);
        let (width, height) = (self.width + 2 * reach, self.height + 2 * reach);
        // Spread each pixel rather than gather: most of them are empty.
        let mut across = vec![0.0_f32; width * self.height];
        for y in 0..self.height {
            let out = &mut across[y * width..][..width];
            for (x, &cover) in self.cover[y * self.width..][..self.width]
                .iter()
                .enumerate()
            {
                if cover > 0 {
                    let cover = f32::from(cover);
                    for (out, weight) in out[x..].iter_mut().zip(&kernel) {
                        *out += cover * weight;
                    }
                }
            }
        }
        let mut down = vec![0.0_f32; width * height];
        for y in 0..self.height {
            let row = &across[y * width..][..width];
            for (k, &weight) in kernel.iter().enumerate() {
                let out = &mut down[(y + k) * width..][..width];
                for (out, value) in out.iter_mut().zip(row) {
                    *out += value * weight;
                }
            }
        }
        Self {
            left: self.left - reach as i32,
            top: self.top - reach as i32,
            width,
            height,
            cover: down.iter().map(|value| (value + 0.5) as u8).collect(),
        }
    }
}

/// The page: light laid over light, all in one colour.
#[derive(Default)]
struct Page {
    width: usize,
    height: usize,
    light: Vec<u8>,
}
impl Page {
    /// Lay a sprite down. `strength` gives its opacity at a page pixel.
    fn lay(&mut self, sprite: &Sprite, strength: impl Fn(i32, i32) -> f32, along_x: bool) {
        let left = sprite.left.max(0);
        let right = (sprite.left + sprite.width as i32).min(self.width as i32);
        if right <= left {
            return;
        }
        let columns: Vec<u32> = if along_x {
            (left..right)
                .map(|x| (strength(x, 0).clamp(0.0, 1.0) * 256.0) as u32)
                .collect()
        } else {
            Vec::new()
        };
        for row in 0..sprite.height {
            let y = sprite.top + row as i32;
            if y < 0 || y >= self.height as i32 {
                continue;
            }
            let source = &sprite.cover[row * sprite.width..][..sprite.width];
            let source = &source[(left - sprite.left) as usize..(right - sprite.left) as usize];
            let out = &mut self.light[y as usize * self.width..][left as usize..right as usize];
            if along_x {
                for ((out, &cover), &strength) in out.iter_mut().zip(source).zip(&columns) {
                    add(out, u32::from(cover) * strength / 256);
                }
            } else {
                let strength = (strength(0, y).clamp(0.0, 1.0) * 256.0) as u32;
                for (out, &cover) in out.iter_mut().zip(source) {
                    add(out, u32::from(cover) * strength / 256);
                }
            }
        }
    }
    /// Lay a sprite down moved by part of a pixel.
    fn lay_between(&mut self, sprite: &Sprite, down: f32, strength: f32) {
        let whole = down.floor();
        let below = ((down - whole) * 256.0) as u32;
        let strength = (strength.clamp(0.0, 1.0) * 256.0) as u32;
        let left = sprite.left.max(0);
        let right = (sprite.left + sprite.width as i32).min(self.width as i32);
        if right <= left || strength == 0 || sprite.height == 0 {
            return;
        }
        let (from, to) = (
            (left - sprite.left) as usize,
            (right - sprite.left) as usize,
        );
        let line = |row: usize| &sprite.cover[row * sprite.width..][from..to];
        for row in 0..=sprite.height {
            let y = sprite.top + whole as i32 + row as i32;
            if y < 0 || y >= self.height as i32 {
                continue;
            }
            let out = &mut self.light[y as usize * self.width..][left as usize..right as usize];
            let here = (row < sprite.height).then(|| line(row));
            let above = (row > 0 && below > 0).then(|| line(row - 1));
            for (x, out) in out.iter_mut().enumerate() {
                let here = here.map_or(0, |line| u32::from(line[x])) * (256 - below);
                let above = above.map_or(0, |line| u32::from(line[x])) * below;
                let cover = (here + above) >> 8;
                if cover > 0 {
                    add(out, cover * strength / 256);
                }
            }
        }
    }
}
fn add(out: &mut u8, light: u32) {
    *out += (light * (255 - u32::from(*out)) / 255) as u8;
}

// ---- Text ------------------------------------------------------------------

/// An outline relative to the top left of its box.
#[derive(Clone, Debug, Default)]
struct Shape {
    outline: Vec<Command>,
    width: f32,
    rows: usize,
}

struct Fonts {
    fonts: parley::FontContext,
    layouts: parley::LayoutContext<()>,
    scale: swash::scale::ScaleContext,
}
impl Fonts {
    fn new() -> Self {
        let mut fonts = parley::FontContext::new();
        let data: &'static [u8] = FONT;
        fonts
            .collection
            .register_fonts(parley::fontique::Blob::new(std::sync::Arc::new(data)), None);
        Self {
            fonts,
            layouts: parley::LayoutContext::new(),
            scale: swash::scale::ScaleContext::new(),
        }
    }

    fn shape(&mut self, text: &str, size: f32, pitch: f32, room: Option<f32>) -> Shape {
        use parley::{Alignment, AlignmentOptions, FontFamily, FontWeight, StyleProperty};
        let mut builder = self
            .layouts
            .ranged_builder(&mut self.fonts, text, 1.0, false);
        builder.push_default(StyleProperty::FontSize(size));
        builder.push_default(StyleProperty::FontWeight(FontWeight::BOLD));
        builder.push_default(StyleProperty::FontFamily(FontFamily::Source(
            Cow::Borrowed("'Tide Lyrics', 'Segoe UI', system-ui, sans-serif"),
        )));
        let mut layout: parley::Layout<()> = builder.build(text);
        layout.break_all_lines(room);
        layout.align(Alignment::Start, AlignmentOptions::default());
        let mut shape = Shape {
            width: layout.width(),
            ..Shape::default()
        };
        for line in layout.lines() {
            // Every script sits on the same baseline, whatever its font.
            let baseline = shape.rows as f32 * pitch + baseline(size, pitch);
            shape.rows += 1;
            for item in line.items() {
                let parley::PositionedLayoutItem::GlyphRun(glyphs) = item else {
                    continue;
                };
                let run = glyphs.run();
                let font = run.font();
                let Some(face) =
                    swash::FontRef::from_index(font.data.as_ref(), font.index as usize)
                else {
                    continue;
                };
                let mut scaler = self
                    .scale
                    .builder(face)
                    .size(run.font_size())
                    .normalized_coords(run.normalized_coords())
                    .build();
                let heavier = if run.synthesis().embolden() {
                    size / 40.0
                } else {
                    0.0
                };
                for glyph in glyphs.positioned_glyphs() {
                    let Some(mut outline) = scaler.scale_outline(glyph.id as u16) else {
                        continue;
                    };
                    if heavier > 0.0 {
                        outline.embolden(heavier, heavier);
                    }
                    trace(
                        outline.points(),
                        outline.verbs(),
                        glyph.x,
                        baseline,
                        &mut shape.outline,
                    );
                }
            }
        }
        shape
    }
}
/// Where letters stand in a row `pitch` high.
fn baseline(size: f32, pitch: f32) -> f32 {
    let (above, below) = ((size * 0.96875).round(), (size * 0.2412).round());
    (pitch - above - below) / 2.0 + above
}
fn trace(points: &[Vector], verbs: &[Verb], x: f32, baseline: f32, out: &mut Vec<Command>) {
    let mut points = points
        .iter()
        .map(|point| Vector::new(x + point.x, baseline - point.y));
    let mut next = || points.next().unwrap_or(Vector::ZERO);
    for verb in verbs {
        out.push(match verb {
            Verb::MoveTo => Command::MoveTo(next()),
            Verb::LineTo => Command::LineTo(next()),
            Verb::QuadTo => Command::QuadTo(next(), next()),
            Verb::CurveTo => Command::CurveTo(next(), next(), next()),
            Verb::Close => Command::Close,
        });
    }
}

// ---- What is on the page ---------------------------------------------------

#[derive(Clone, Copy, Debug, PartialEq)]
enum State {
    Waiting,
    Singing,
    Sung,
}
fn state(now: f64, start: f64, end: f64) -> State {
    if now < start {
        State::Waiting
    } else if now >= end {
        State::Sung
    } else {
        State::Singing
    }
}
fn passed(now: f64, start: f64, end: f64) -> f32 {
    if now >= end {
        1.0
    } else if now <= start {
        0.0
    } else {
        ((now - start) / (end - start)) as f32
    }
}

/// Size, rise and glow of a word, letter or dot.
#[derive(Clone, Copy, Debug)]
struct Motion {
    size: Spring,
    rise: Spring,
    glow: Spring,
}
impl Motion {
    fn word(rise: f32) -> Self {
        Self {
            size: Spring::new(0.95, 0.88, 0.64),
            rise: Spring::new(rise, 1.45, 0.52),
            glow: Spring::new(0.0, 1.18, 0.56),
        }
    }
    fn letter() -> Self {
        Self {
            size: Spring::new(0.95, 0.88, 0.8),
            rise: Spring::new(0.01, 1.45, 0.75),
            glow: Spring::new(0.0, 1.18, 0.56),
        }
    }
    fn dot() -> Self {
        Self {
            size: Spring::new(0.75, 0.7, 0.6),
            rise: Spring::new(0.0, 1.25, 0.4),
            glow: Spring::new(0.0, 1.0, 0.5),
        }
    }
    fn step(&mut self, size: f32, rise: f32, glow: f32, dt: f32, jump: bool) {
        for (spring, goal) in [
            (&mut self.size, size),
            (&mut self.rise, rise),
            (&mut self.glow, glow),
        ] {
            if jump {
                spring.jump(goal);
            } else {
                spring.step(goal, dt);
            }
        }
    }
    fn resting(&self) -> bool {
        self.size.resting() && self.rise.resting() && self.glow.resting()
    }
}

struct Letter {
    shape: Shape,
    x: f32,
    start: f64,
    end: f64,
    fill: f32,
    motion: Motion,
}
struct Word {
    shape: Shape,
    letters: Vec<Letter>,
    x: f32,
    row: usize,
    /// The box includes the space after the word.
    width: f32,
    /// Where the box grows from, as a share of its width.
    anchor: f32,
    start: f64,
    end: f64,
    fill: f32,
    motion: Motion,
}
struct Dot {
    start: f64,
    end: f64,
    motion: Motion,
    light: Spring,
}
enum Kind {
    Words(Vec<Word>),
    Whole(Shape, Spring, f32),
    Dots(Vec<Dot>, Fade, bool),
}
struct Row {
    kind: Kind,
    /// The lyric line it shows; breaks show none.
    line: Option<usize>,
    start: f64,
    end: f64,
    state: State,
    top: f32,
    height: f32,
    /// Left over from a change of layout above it.
    shift: Fade,
    strength: Fade,
    size: Fade,
    blur: f32,
    hover: Fade,
    kept: Option<(Sprite, f32)>,
    resting: bool,
}

const STRENGTH: [f32; 3] = [0.51, 1.0, 0.497];

/// Where a lyric line can be clicked, in page pixels before scrolling.
#[derive(Clone, Copy, Debug, Default, PartialEq)]
pub struct Place {
    pub top: f32,
    pub height: f32,
}

pub struct Canvas {
    fonts: Option<Fonts>,
    curves: Curves,
    lines: Vec<Line>,
    synced: bool,
    rows: Vec<Row>,
    dot: Shape,
    page: Page,
    scale: f32,
    size: f32,
    /// Seconds since the canvas was made, counting frames.
    now: f32,
    last: f64,
    scroll: Spring,
    aim: f32,
    fresh: bool,
    content: f32,
    following: bool,
    motion: bool,
    glows: bool,
    hovered: Option<usize>,
    focus: Option<usize>,
}

impl Default for Canvas {
    fn default() -> Self {
        Self {
            fonts: None,
            curves: Curves::new(),
            lines: Vec::new(),
            synced: false,
            rows: Vec::new(),
            dot: Shape::default(),
            page: Page::default(),
            scale: 1.0,
            size: 40.0,
            now: 0.0,
            last: f64::NAN,
            scroll: Spring::new(0.0, 1.0, 1.0),
            aim: 0.0,
            fresh: true,
            content: 0.0,
            following: true,
            motion: true,
            glows: true,
            hovered: None,
            focus: None,
        }
    }
}

/// The side margin of the text, in logical pixels.
const SIDE: f32 = 20.0;

impl Canvas {
    pub fn set_lines(&mut self, lines: Vec<Line>, synced: bool) {
        (self.lines, self.synced) = (lines, synced);
        self.rebuild();
    }
    pub fn clear(&mut self) {
        *self = Self::default();
    }
    /// The page in device pixels, and how many of them a logical pixel has.
    pub fn resize(&mut self, width: usize, height: usize, scale: f32) {
        if (self.page.width, self.page.height, self.scale) == (width, height, scale) {
            return;
        }
        let short = |height: usize| (height as f32) < 560.0 * scale;
        let rebuild = self.page.width != width
            || self.scale != scale
            || (self.page.height != height && (short(height) || short(self.page.height)));
        self.scale = scale;
        self.page = Page {
            width,
            height,
            light: vec![0; width * height],
        };
        if rebuild {
            self.rebuild();
        }
        self.fresh = true;
    }
    pub fn set_style(&mut self, motion: bool, glows: bool) {
        (self.motion, self.glows) = (motion, glows);
    }
    pub fn set_following(&mut self, following: bool) {
        self.following = following;
    }
    pub fn hover(&mut self, line: Option<usize>) {
        self.hovered = line;
    }
    pub fn scroll_by(&mut self, pixels: f32) {
        self.aim = (self.aim + pixels).clamp(0.0, self.furthest());
    }
    pub fn scrolled(&self) -> f32 {
        self.scroll.at
    }
    pub fn light(&self) -> (&[u8], usize, usize) {
        (&self.page.light, self.page.width, self.page.height)
    }
    /// One place for each lyric line.
    pub fn places(&self) -> Vec<Place> {
        let mut places = vec![Place::default(); self.lines.len()];
        for row in &self.rows {
            if let Some(line) = row.line {
                places[line] = Place {
                    top: row.top,
                    height: row.height,
                };
            }
        }
        places
    }
    /// Whether the next frame would differ with the song standing still.
    pub fn moving(&self) -> bool {
        !self.scroll.resting()
            || self.rows.iter().any(|row| {
                !row.resting
                    || row.shift.moving(self.now, 0.5)
                    || row.strength.moving(self.now, 0.2)
                    || row.size.moving(self.now, 0.2)
                    || row.hover.moving(self.now, 0.25)
            })
    }
    fn furthest(&self) -> f32 {
        if self.synced {
            self.content
        } else {
            (self.content - self.page.height as f32).max(0.0)
        }
    }

    fn rebuild(&mut self) {
        self.rows.clear();
        self.fresh = true;
        self.focus = None;
        self.last = f64::NAN;
        if self.lines.is_empty() || self.page.width == 0 {
            return;
        }
        let fonts = self.fonts.get_or_insert_with(Fonts::new);
        let width = self.page.width as f32;
        let scale = self.scale;
        let (share, least, most) = if self.synced {
            (0.07, 29.6, 56.0)
        } else {
            (0.05, 20.0, 34.0)
        };
        let size = (width * share).clamp(least * scale, most * scale);
        // A short window still shows a few lines.
        let size = size.min((self.page.height as f32 * 0.11).max(20.0 * scale));
        self.size = size;
        let pitch = size * 13.0 / 11.0;
        // Lines stop a little short of the right edge.
        let room = ((width - 2.0 * SIDE * scale) * 0.95).max(size);
        let gap = fonts.shape("0", size, pitch, None).width * 0.32;
        self.dot = fonts.shape("•", size * 1.3, size * 1.3 * 0.65, None);
        let mut sung = 0.0;
        for (index, line) in self.lines.iter().enumerate() {
            if line.text.is_empty() {
                continue;
            }
            if self.synced && line.start - sung >= BREAK_MS {
                self.rows.push(Row::new(
                    Kind::Dots(dots(sung, line.start), Fade::still(0.0), false),
                    None,
                    sung,
                    line.start,
                ));
            }
            sung = line.end;
            let kind = if line.words.is_empty() || !self.synced {
                let shape = fonts.shape(&line.text, size, pitch, Some(room));
                Kind::Whole(shape, Spring::new(0.0, 1.0, 0.5), 0.0)
            } else {
                Kind::Words(words(fonts, &line.words, size, pitch, gap, room))
            };
            self.rows
                .push(Row::new(kind, Some(index), line.start, line.end));
        }
        self.arrange(0.0);
    }

    /// Stack the rows. A break only takes room while it lasts.
    fn arrange(&mut self, dt: f32) {
        let pitch = self.size * 13.0 / 11.0;
        let gap = self.page.width as f32 / 100.0 + if self.synced { 0.0 } else { self.size * 0.3 };
        let mut top = 0.0;
        for row in &mut self.rows {
            let (height, gap) = match &row.kind {
                Kind::Words(words) => {
                    let rows = words.last().map_or(0, |word| word.row) + 1;
                    (rows as f32 * pitch, gap)
                }
                Kind::Whole(shape, ..) => (shape.rows.max(1) as f32 * pitch, gap),
                Kind::Dots(..) if row.state == State::Singing => (self.size * 1.3 * 0.65, gap),
                Kind::Dots(..) => (0.0, 0.0),
            };
            if (row.top - top).abs() > 0.5 && !self.fresh {
                row.shift = Fade {
                    from: row.top - top + row.shift.at(self.now, 0.5, GLIDE),
                    to: 0.0,
                    since: self.now - dt,
                };
            }
            (row.top, row.height) = (top, height);
            top += height + gap;
        }
        self.content = top;
    }

    /// Move to `position` (in milliseconds) and paint the page.
    pub fn frame(&mut self, position: f64, dt: f32) {
        let dt = dt.clamp(0.0, 0.1);
        self.now += dt;
        // A seek puts everything in place at once; only the page still glides.
        let jump = !self.motion || !(-50.0..1000.0).contains(&(position - self.last));
        self.last = position;
        self.advance(position, dt, jump);
        self.follow(dt);
        self.paint();
        self.fresh = false;
    }

    fn advance(&mut self, position: f64, dt: f32, jump: bool) {
        let mut moved = false;
        let mut singing = None;
        for (index, row) in self.rows.iter_mut().enumerate() {
            let next = if self.synced {
                state(position, row.start, row.end)
            } else {
                State::Waiting
            };
            if next == State::Singing && singing.is_none() {
                singing = Some(index);
            }
            if next != row.state {
                moved |= matches!(row.kind, Kind::Dots(..));
                row.state = next;
                row.kept = None;
                row.resting = false;
            }
            let goal = STRENGTH[next as usize];
            let goal = if self.hovered.is_some() && self.hovered == row.line {
                1.0
            } else if self.synced {
                goal
            } else {
                1.0
            };
            let hover = f32::from(self.hovered.is_some() && self.hovered == row.line);
            let size = f32::from(next == State::Singing && matches!(row.kind, Kind::Whole(..)));
            if jump {
                row.strength = Fade::still(goal);
                row.size = Fade::still(size);
                row.hover = Fade::still(hover);
            } else {
                // Under way in the frame that starts them.
                let since = self.now - dt;
                row.strength.aim(goal, since, 0.2, FADE);
                row.size.aim(size, since, 0.2, SWAY);
                row.hover.aim(hover, since, 0.25, EASE);
            }
            row.advance(&self.curves, position, self.now, dt, jump);
        }
        if let Some(active) = singing.filter(|_| singing != self.focus) {
            self.focus = singing;
            // Distance is counted from the last line sung, also after it ends.
            for (index, row) in self.rows.iter_mut().enumerate() {
                let blur = (index.abs_diff(active) as f32 * 1.25).min(6.83);
                if row.blur != blur {
                    row.blur = blur;
                    row.kept = None;
                }
            }
        }
        if moved {
            self.arrange(dt);
        }
    }

    fn follow(&mut self, dt: f32) {
        if self.following && self.synced {
            // Before the first line, wait with it in the middle.
            if let Some(row) = self.rows.get(self.focus.unwrap_or(0)) {
                self.aim = row.top + row.height / 2.0;
            }
        }
        // The line being sung stands a little above the middle.
        let offset = if self.synced {
            let middle = self.page.height as f32 / 2.0;
            // Unless that would put it where lines fade out.
            let clear = middle - self.fade().1 - self.size;
            middle - (60.0 * self.scale).min(clear.max(0.0))
        } else {
            0.0
        };
        let goal = self.aim - offset;
        if self.fresh || !self.motion || (goal - self.scroll.at).abs() > self.page.height as f32 {
            self.scroll.jump(goal);
        } else {
            self.scroll.step(goal, dt);
        }
    }

    /// How far from the edges lines are gone, and how far they are whole.
    fn fade(&self) -> (f32, f32) {
        let height = self.page.height as f32;
        (
            (16.0 * self.scale).min(height * 0.06),
            (64.0 * self.scale).min(height * 0.25),
        )
    }

    fn paint(&mut self) {
        self.page.light.fill(0);
        let scale = self.scale;
        let left = SIDE * scale;
        let look = Look {
            left,
            scale,
            size: self.size,
            now: self.now,
            glows: self.glows,
            clear: !self.synced,
        };
        let bottom = self.page.height as f32 + self.size;
        for row in &mut self.rows {
            let top = row.top + row.shift.at(self.now, 0.5, GLIDE) - self.scroll.at;
            if top + row.height < -self.size || top > bottom {
                row.kept = None;
                continue;
            }
            row.paint(&mut self.page, &self.dot, top, &look);
        }
        // Lines fade out towards the top and bottom.
        if self.synced {
            let height = self.page.height;
            let (none, full) = self.fade();
            for y in 0..(full.ceil() as usize).min(height) {
                let keep = ((y as f32 + 0.5 - none) / (full - none)).clamp(0.0, 1.0);
                let keep = (keep * 256.0) as u32;
                for y in [y, height - 1 - y] {
                    for light in &mut self.page.light[y * self.page.width..][..self.page.width] {
                        *light = (u32::from(*light) * keep / 256) as u8;
                    }
                }
            }
        }
    }
}

/// Three dots share a break, and are done before the singing starts.
fn dots(start: f64, end: f64) -> Vec<Dot> {
    let third = (end - start - DOTS_CLOSE_MS - 50.0) / 3.0;
    (0..3)
        .map(|i| Dot {
            start: start + third * f64::from(i),
            end: start + third * f64::from(i + 1),
            motion: Motion::dot(),
            light: Spring::new(0.35, 1.0, 0.5),
        })
        .collect()
}

/// Scripts whose letters join or combine must not be drawn one by one.
fn separable(text: &str) -> bool {
    text.chars().all(|c| {
        matches!(c, '\u{20}'..='\u{2ff}' | '\u{370}'..='\u{52f}' | '\u{1e00}'..='\u{206f}'
            | '\u{2e80}'..='\u{d7af}' | '\u{f900}'..='\u{faff}' | '\u{ff00}'..='\u{ffef}')
    })
}

fn words(
    fonts: &mut Fonts,
    timed: &[TimedWord],
    size: f32,
    pitch: f32,
    gap: f32,
    room: f32,
) -> Vec<Word> {
    let mut words: Vec<Word> = Vec::with_capacity(timed.len());
    for (index, word) in timed.iter().enumerate() {
        let shape = fonts.shape(&word.text, size, pitch, None);
        let held = word.end - word.start >= HELD_MS && separable(&word.text);
        let mut width = shape.width;
        let mut letters = Vec::new();
        let mut end = word.end;
        if held {
            // The last letter lands a little before the word is over.
            end -= 250.0;
            let count = word.text.chars().count() as f64;
            let each = (end - word.start) / count;
            width = 0.0;
            for (i, letter) in word.text.chars().enumerate() {
                let shape = fonts.shape(letter.encode_utf8(&mut [0; 4]), size, pitch, None);
                let x = width;
                width += shape.width;
                letters.push(Letter {
                    shape,
                    x,
                    start: word.start + each * i as f64,
                    end: word.start + each * (i + 1) as f64,
                    fill: -0.2,
                    motion: Motion::letter(),
                });
            }
        }
        if !word.joined && index + 1 < timed.len() {
            width += gap;
        }
        let before = index.checked_sub(1).is_some_and(|i| timed[i].joined);
        words.push(Word {
            shape,
            letters,
            x: 0.0,
            row: 0,
            width,
            // Joined pieces grow away from each other's seam.
            anchor: match (before, word.joined) {
                (false, true) => 1.0,
                (true, false) => 0.0,
                _ => 0.5,
            },
            start: word.start,
            end,
            fill: -0.2,
            motion: Motion::word(if held { 0.02 } else { 0.01 }),
        });
    }
    // Wrap between written words, never inside one.
    let (mut x, mut row, mut index) = (0.0, 0, 0);
    while index < words.len() {
        let mut last = index;
        while timed[last].joined && last + 1 < words.len() {
            last += 1;
        }
        let width: f32 = words[index..=last].iter().map(|word| word.width).sum();
        if x > 0.0 && x + width > room + 0.01 {
            (x, row) = (0.0, row + 1);
        }
        for word in &mut words[index..=last] {
            (word.x, word.row) = (x, row);
            x += word.width;
        }
        index = last + 1;
    }
    words
}

struct Look {
    left: f32,
    scale: f32,
    size: f32,
    now: f32,
    glows: bool,
    clear: bool,
}

/// How strongly a word is lit where `along` (0 to 1) lies, filled to `fill`.
fn lit(along: f32, fill: f32, rest: f32) -> f32 {
    0.85 + (rest - 0.85) * ((along - fill) / 0.2).clamp(0.0, 1.0)
}

impl Row {
    fn new(kind: Kind, line: Option<usize>, start: f64, end: f64) -> Self {
        Self {
            kind,
            line,
            start,
            end,
            state: State::Waiting,
            top: 0.0,
            height: 0.0,
            shift: Fade::still(0.0),
            strength: Fade::still(STRENGTH[0]),
            size: Fade::still(0.0),
            blur: 0.0,
            hover: Fade::still(0.0),
            kept: None,
            resting: true,
        }
    }

    fn advance(&mut self, curves: &Curves, now: f64, clock: f32, dt: f32, jump: bool) {
        let row = self.state;
        match &mut self.kind {
            Kind::Words(words) => {
                if row == State::Waiting {
                    // Only a seek back finds words that have moved.
                    if !self.resting || jump {
                        for word in words.iter_mut() {
                            let held = !word.letters.is_empty();
                            word.motion = Motion::word(if held { 0.02 } else { 0.01 });
                            word.fill = -0.2;
                            for letter in &mut word.letters {
                                letter.motion = Motion::letter();
                                letter.fill = -0.2;
                            }
                        }
                        self.kept = None;
                        self.resting = true;
                    }
                    return;
                }
                if row == State::Sung && self.resting && !jump {
                    return;
                }
                let mut resting = true;
                for word in words.iter_mut() {
                    let share = passed(now, word.start, word.end);
                    word.motion.step(
                        curves.word_size.at(share),
                        curves.word_rise.at(share),
                        curves.glow.at(share),
                        dt,
                        jump,
                    );
                    word.fill = if share >= 1.0 { 1.0 } else { 1.2 * share - 0.2 };
                    resting &= word.motion.resting();
                    for letter in &mut word.letters {
                        let share = passed(now, letter.start, letter.end);
                        let glow = if now >= word.end {
                            0.0
                        } else {
                            curves.glow.at(passed(now, letter.start, word.end)).min(1.0)
                        };
                        letter.motion.step(
                            curves.letter_size.at(share),
                            curves.letter_rise.at(share),
                            glow,
                            dt,
                            jump,
                        );
                        letter.fill = if share >= 1.0 {
                            1.0
                        } else {
                            1.2 * (share * PI / 2.0).sin() - 0.2
                        };
                        resting &= letter.motion.resting();
                    }
                }
                self.resting = resting;
            }
            Kind::Whole(_, glow, fill) => {
                if row == State::Singing {
                    let share = passed(now, self.start, self.end);
                    let goal = curves.line_glow.at(share);
                    if jump {
                        glow.jump(goal);
                    } else {
                        glow.step(goal, dt);
                    }
                    *fill = share;
                    self.resting = glow.resting();
                } else {
                    glow.jump(0.0);
                    self.resting = true;
                }
            }
            Kind::Dots(dots, open, closing) => {
                if row != State::Singing {
                    *open = Fade::still(0.0);
                    *closing = false;
                    for dot in dots {
                        dot.motion = Motion::dot();
                        dot.light = Spring::new(0.35, 1.0, 0.5);
                    }
                    self.resting = true;
                    return;
                }
                let close = now > self.end - DOTS_CLOSE_MS;
                if close != *closing || (!close && open.to != 1.0) {
                    let from = open.at(clock, 0.3, EASE);
                    *open = Fade {
                        from: if close { 1.0_f32.min(from) } else { from },
                        to: f32::from(!close),
                        since: clock - dt,
                    };
                    *closing = close;
                }
                let mut resting = clock - open.since > 0.4;
                for dot in dots {
                    let share = passed(now, dot.start, dot.end);
                    dot.motion.step(
                        curves.dot_size.at(share),
                        curves.dot_rise.at(share),
                        curves.dot_glow.at(share),
                        dt,
                        jump,
                    );
                    let light = curves.dot_light.at(share);
                    if jump {
                        dot.light.jump(light);
                    } else {
                        dot.light.step(light, dt);
                    }
                    resting &= dot.motion.resting() && dot.light.resting();
                }
                self.resting = resting;
            }
        }
    }

    /// Every outline of the line with its place on the page.
    fn outlines(&self, left: f32, top: f32, size: f32, grown: f32) -> Vec<(&Shape, Transform)> {
        let pitch = size * 13.0 / 11.0;
        match &self.kind {
            Kind::Whole(shape, ..) => {
                let y = top + self.height / 2.0 * (1.0 - grown);
                vec![(shape, Transform::new(grown, 0.0, 0.0, grown, left, y))]
            }
            Kind::Words(words) => words
                .iter()
                .flat_map(|word| {
                    let (placed, letters) = word.placed(left, top, size, pitch);
                    if word.letters.is_empty() {
                        vec![(&word.shape, placed)]
                    } else {
                        word.letters.iter().map(|l| &l.shape).zip(letters).collect()
                    }
                })
                .collect(),
            Kind::Dots(..) => Vec::new(),
        }
    }

    fn paint(&mut self, page: &mut Page, dot: &Shape, top: f32, look: &Look) {
        let strength = self.strength.at(look.now, 0.2, FADE);
        let hover = self.hover.at(look.now, 0.25, EASE);
        if hover > 0.0 {
            let grown = 0.9 + 0.15 * hover;
            plate(
                page,
                look,
                top + self.height / 2.0,
                self.height,
                grown,
                0.1 * hover,
            );
        }
        if let Kind::Dots(dots, open, closing) = &self.kind {
            let opened = if *closing {
                let share = ((look.now - open.since) / 0.4).clamp(0.0, 1.0);
                let i = CLOSE
                    .iter()
                    .rposition(|p| p.0 <= share)
                    .unwrap_or(0)
                    .min(12);
                let ((x0, y0), (x1, y1)) = (CLOSE[i], CLOSE[i + 1]);
                open.from * (1.0 - (y0 + (y1 - y0) * (share - x0) / (x1 - x0)))
            } else {
                open.at(look.now, 0.3, EASE)
            };
            if self.state == State::Singing && opened > 0.001 {
                paint_dots(page, dots, dot, top, opened, strength, look);
            }
            return;
        }
        if self.state != State::Singing {
            let level = if look.clear {
                0.92
            } else if self.state == State::Sung {
                0.85
            } else if matches!(self.kind, Kind::Whole(..)) {
                0.35
            } else {
                0.5
            };
            let blur = if self.hovering() { 0.0 } else { self.blur };
            let grown = 1.0 + 0.05 * self.size.at(look.now, 0.2, SWAY);
            let moving = !self.resting || grown != 1.0;
            if moving || self.kept.as_ref().is_none_or(|(_, kept)| *kept != blur) {
                let mut line = Page::default();
                let pad = (look.size * 0.5) as i32;
                line.width = page.width;
                line.height = self.height as usize + 2 * pad as usize + 2;
                line.light = vec![0; line.width * line.height];
                for (shape, placed) in self.outlines(look.left, pad as f32, look.size, grown) {
                    line.lay(&Sprite::draw(&shape.outline, placed), |_, _| 1.0, true);
                }
                let sprite = Sprite {
                    left: 0,
                    top: -pad,
                    width: line.width,
                    height: line.height,
                    cover: line.light,
                };
                // Not worth keeping while it still moves.
                let marked = if moving { -1.0 } else { blur };
                self.kept = Some((sprite.blurred(blur * look.scale), marked));
            }
            if let Some((sprite, _)) = &self.kept {
                page.lay_between(sprite, top, level * strength);
            }
            return;
        }
        let pitch = look.size * 13.0 / 11.0;
        match &self.kind {
            Kind::Words(words) => {
                for word in words {
                    let (placed, letters) = word.placed(look.left, top, look.size, pitch);
                    if word.letters.is_empty() {
                        let glow = word.motion.glow.at;
                        let glow = ((4.0 + 2.0 * glow) * look.scale, (glow * 0.35).min(1.0));
                        let span = (placed.x, word.width * placed.xx);
                        light(
                            page,
                            &word.shape,
                            placed,
                            span,
                            word.fill,
                            glow,
                            strength,
                            look,
                        );
                    }
                    for (letter, placed) in word.letters.iter().zip(letters) {
                        let glow = letter.motion.glow.at;
                        let glow = ((4.0 + 8.0 * glow) * look.scale, (glow * 0.8).min(1.0));
                        let span = (placed.x, letter.shape.width * placed.xx);
                        light(
                            page,
                            &letter.shape,
                            placed,
                            span,
                            letter.fill,
                            glow,
                            strength,
                            look,
                        );
                    }
                }
            }
            Kind::Whole(shape, glow, fill) => {
                let size = 1.0 + 0.05 * self.size.at(look.now, 0.2, SWAY);
                let middle = top + self.height / 2.0;
                let placed = Transform::new(
                    size,
                    0.0,
                    0.0,
                    size,
                    look.left,
                    middle - self.height / 2.0 * size,
                );
                let sprite = Sprite::draw(&shape.outline, placed);
                if look.glows && glow.at > 0.02 {
                    let shine = sprite.blurred((4.0 + 8.0 * glow.at) * look.scale);
                    page.lay(&shine, |_, _| glow.at * 0.5 * strength, true);
                }
                let (from, height) = (placed.y, self.height * size);
                let along =
                    |_, y: i32| lit((y as f32 + 0.5 - from) / height, *fill, 0.35) * strength;
                page.lay(&sprite, along, false);
            }
            Kind::Dots(..) => {}
        }
    }
    fn hovering(&self) -> bool {
        self.hover.to > 0.0
    }
}

impl Word {
    /// Where the word is now, and each of its letters.
    fn placed(&self, left: f32, top: f32, size: f32, pitch: f32) -> (Transform, Vec<Transform>) {
        let grown = self.motion.size.at;
        let x = left + self.x + self.width * self.anchor * (1.0 - grown);
        let row = top + self.row as f32 * pitch;
        let y = row + pitch / 2.0 * (1.0 - grown) + self.motion.rise.at * size * grown;
        let letters = self
            .letters
            .iter()
            .map(|letter| {
                let own = letter.motion.size.at;
                let inner_x = letter.x + letter.shape.width / 2.0 * (1.0 - own);
                let inner_y = pitch / 2.0 * (1.0 - own) + 2.0 * letter.motion.rise.at * size * own;
                let both = grown * own;
                Transform::new(
                    both,
                    0.0,
                    0.0,
                    both,
                    x + inner_x * grown,
                    y + inner_y * grown,
                )
            })
            .collect();
        (Transform::new(grown, 0.0, 0.0, grown, x, y), letters)
    }
}

/// Draw a word or letter: its glow, then its letters filled from the left.
#[allow(clippy::too_many_arguments)]
fn light(
    page: &mut Page,
    shape: &Shape,
    placed: Transform,
    (from, width): (f32, f32),
    fill: f32,
    (radius, glow): (f32, f32),
    strength: f32,
    look: &Look,
) {
    let sprite = Sprite::draw(&shape.outline, placed);
    if look.glows && glow > 0.01 {
        page.lay(&sprite.blurred(radius), |_, _| glow * strength, true);
    }
    let along = |x: i32, _| lit((x as f32 + 0.5 - from) / width, fill, 0.5) * strength;
    page.lay(&sprite, along, true);
}

fn paint_dots(
    page: &mut Page,
    dots: &[Dot],
    shape: &Shape,
    top: f32,
    opened: f32,
    strength: f32,
    look: &Look,
) {
    let height = look.size * 1.3 * 0.65;
    let step = shape.width + 2.88 * look.scale;
    let all = step * 3.0 - 2.88 * look.scale;
    for (i, dot) in dots.iter().enumerate() {
        let own = dot.motion.size.at;
        // Each dot grows around itself, and all three around their middle.
        let x = step * i as f32 + shape.width / 2.0 * (1.0 - own);
        let y = height / 2.0 * (1.0 - own) + dot.motion.rise.at * look.size * own;
        let placed = Transform::new(
            own * opened,
            0.0,
            0.0,
            own * opened,
            look.left + all / 2.0 + (x - all / 2.0) * opened,
            top + height / 2.0 + (y - height / 2.0) * opened,
        );
        let sprite = Sprite::draw(&shape.outline, placed);
        let light = dot.light.at.clamp(0.0, 1.0) * strength;
        let glow = dot.motion.glow.at;
        if look.glows && glow > 0.01 {
            let shine = sprite.blurred((4.0 + 6.0 * glow) * look.scale * own * opened);
            page.lay(&shine, |_, _| (glow * 0.9).min(1.0) * light, true);
        }
        page.lay(&sprite, |_, _| 0.85 * light, true);
    }
}

/// The soft plate behind a line under the pointer.
fn plate(page: &mut Page, look: &Look, middle: f32, height: f32, grown: f32, strength: f32) {
    let room = page.width as f32 - 2.0 * look.left;
    let (half_w, half_h) = (
        (room * 1.005 / 2.0) * grown.min(1.0 + look.left / room),
        (height + room * 0.017) / 2.0 * grown,
    );
    let (centre, corner) = (page.width as f32 / 2.0, 16.0 * look.scale);
    let first = (middle - half_h).floor().max(0.0) as usize;
    let last = ((middle + half_h).ceil().max(0.0) as usize).min(page.height);
    let level = strength * 255.0;
    for y in first..last {
        let up = ((y as f32 + 0.5 - middle).abs() - half_h + corner).max(0.0);
        for (x, out) in page.light[y * page.width..][..page.width]
            .iter_mut()
            .enumerate()
        {
            let side = ((x as f32 + 0.5 - centre).abs() - half_w + corner).max(0.0);
            let inside = (corner + 0.5 - (side * side + up * up).sqrt()).clamp(0.0, 1.0);
            if inside > 0.0 {
                add(out, (level * inside + 0.5) as u32);
            }
        }
    }
}
