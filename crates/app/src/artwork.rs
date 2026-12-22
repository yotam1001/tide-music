//! Memory-only thumbnails. The UI thread owns Slint images; one worker handles
//! public CDN requests and decoding, with bounded queues and allocation limits.
use image::{imageops::FilterType, ImageFormat, ImageReader, Limits};
use slint::{Color, Image, Rgb8Pixel, SharedPixelBuffer};
use std::{
    collections::{HashMap, HashSet, VecDeque},
    io::Cursor,
    sync::{
        atomic::{AtomicBool, AtomicU64, Ordering},
        mpsc::{self, Receiver, SyncSender},
        Arc, Condvar, Mutex,
    },
    time::{Duration, Instant},
};

// Most entries are row covers of about 6 KB; the rest are shelf covers of
// about 100 KB. Enough of both stay cached that scrolling back never reloads.
const CACHE_CAPACITY: usize = 360;
const PENDING_CAPACITY: usize = 96;
// The software renderer scales images by dropping pixels, so each cover is
// decoded at the size it is drawn. These are logical sizes; `set_sizes`
// applies the window's scale and the current shelf cover size.
const SIDE: u32 = 176;
/// Covers in rows, the sidebar and shortcuts.
const ROW_SIDE: u32 = 44;
/// The top search result.
const HERO_SIDE: u32 = 100;
/// The player bar's cover.
const PLAYER_SIDE: u32 = 56;
const FEATURE_SIDE: u32 = 320;
/// Large covers kept at once. Callers must not show more than this many at a
/// time, or they evict each other and the cards swap renditions (jitter).
pub const FEATURE_CAPACITY: usize = 4;
/// Now Playing's large cover; one at a time, evicted like any other entry.
const MAX_RESPONSE_BYTES: usize = 1024 * 1024;
const MAX_SOURCE_PIXELS: u64 = 1_000_000;
const MAX_URL_BYTES: usize = 4096;
const NEGATIVE_TTL: Duration = Duration::from_secs(60);
/// Waits before a failed cover is tried again; a slow network often recovers
/// at once. After these it counts as missing and waits `NEGATIVE_TTL`.
const RETRY_AFTER: [Duration; 3] = [
    Duration::from_secs(2),
    Duration::from_secs(6),
    Duration::from_secs(15),
];
/// Small parallelism hides per-image latency on artwork-led pages while
/// staying a few idle threads and connections.
const FETCHERS: usize = 6;

struct Request {
    url: String,
    side: u32,
    generation: u64,
}

// A few background fetches at a time. The current song jumps ahead of list covers.
#[derive(Default)]
struct RequestQueue {
    items: Mutex<VecDeque<Request>>,
    wake: Condvar,
}

impl RequestQueue {
    fn enqueue(&self, request: Request, priority: bool) -> bool {
        let mut items = self.items.lock().unwrap();
        if let Some(index) = items
            .iter()
            .position(|item| item.url == request.url && item.side == request.side)
        {
            if priority {
                let existing = items.remove(index).unwrap();
                items.push_front(existing);
            }
            return true;
        }
        // Reserve one slot for the playing song even during rapid scrolling.
        if items.len() >= PENDING_CAPACITY + usize::from(priority) {
            return false;
        }
        if priority {
            items.push_front(request);
        } else {
            items.push_back(request);
        }
        self.wake.notify_one();
        true
    }

    fn next(&self, stopped: &AtomicBool) -> Option<Request> {
        let mut items = self.items.lock().unwrap();
        loop {
            if stopped.load(Ordering::Acquire) {
                return None;
            }
            if let Some(request) = items.pop_front() {
                return Some(request);
            }
            items = self.wake.wait(items).unwrap();
        }
    }
}

struct Completion {
    url: String,
    side: u32,
    generation: u64,
    buffer: Option<SharedPixelBuffer<Rgb8Pixel>>,
    tint: Option<[u8; 3]>,
}

struct Entry {
    image: Option<Image>,
    tint: Option<[u8; 3]>,
    stored: Instant,
    last_used: u64,
    /// Downloads of this cover that failed in a row.
    failures: usize,
    /// The interface was told to ask for this failed cover again.
    recalled: bool,
}

impl Entry {
    fn retry_after(&self) -> Duration {
        RETRY_AFTER
            .get(self.failures.saturating_sub(1))
            .copied()
            .unwrap_or(NEGATIVE_TTL)
    }

    /// Failed, but another attempt is coming soon.
    fn retrying(&self) -> bool {
        self.image.is_none() && self.failures <= RETRY_AFTER.len()
    }

    fn retry_due(&self) -> bool {
        self.image.is_none() && self.stored.elapsed() >= self.retry_after()
    }
}

/// The colour Tide wears for a cover: the hue that fills most of it, as strong
/// as it is there, at one set lightness. Works in OKLab, where equal steps look
/// equal, so tan stays tan and a dark blue stays blue.
pub(crate) fn compute_tint_rgb(pixels: &[u8]) -> Option<[u8; 3]> {
    const FAMILIES: usize = 36;
    const NEUTRAL: [u8; 3] = [117, 117, 120];
    const LIGHTNESS: f32 = 0.62;
    // Summed a, b and weight of each hue family, and its pixel count.
    let mut families = [[0.0f32; 4]; FAMILIES];
    let (mut sampled, mut lit) = (0u32, 0.0f32);
    for rgb in pixels.as_chunks::<3>().0.iter().step_by(3) {
        sampled += 1;
        let [lightness, a, b] = to_oklab(*rgb);
        // Black borders and shadows are on most covers.
        if lightness <= 0.22 {
            continue;
        }
        lit += 1.0;
        let chroma = a.hypot(b);
        if chroma <= 0.03 {
            continue;
        }
        let weight = chroma.min(0.16);
        let hue = b.atan2(a).to_degrees().rem_euclid(360.0);
        let family = &mut families[(hue / 10.0) as usize % FAMILIES];
        family[0] += a * weight;
        family[1] += b * weight;
        family[2] += weight;
        family[3] += 1.0;
    }
    if sampled == 0 {
        return None;
    }
    let near = |centre: usize, offset: usize| (centre + FAMILIES + offset - 2) % FAMILIES;
    let score = |centre: usize| -> f32 {
        [0.25, 0.7, 1.0, 0.7, 0.25]
            .iter()
            .enumerate()
            .map(|(offset, share)| families[near(centre, offset)][2] * share)
            .sum()
    };
    let best = (0..FAMILIES).max_by(|&a, &b| score(a).total_cmp(&score(b)))?;
    let mut sum = [0.0f32; 4];
    for offset in 0..5 {
        for (total, part) in sum.iter_mut().zip(families[near(best, offset)]) {
            *total += part;
        }
    }
    let share = sum[3] / lit.max(1.0);
    // A logo or sticker is not the cover's colour.
    if share < 0.05 {
        return Some(NEUTRAL);
    }
    let (a, b) = (sum[0] / sum[2], sum[1] / sum[2]);
    let chroma = (a.hypot(b) * 1.3 * (share / 0.18).min(1.0).powf(0.6)).min(0.13);
    let mut hue = b.atan2(a).to_degrees().rem_euclid(360.0);
    // Yellow turns olive when it is dark, so it leans to gold or to green.
    if (80.0..114.0).contains(&hue) {
        hue = 72.0 + (hue - 80.0) * 0.18;
    } else if (114.0..130.0).contains(&hue) {
        hue = 130.0 + (hue - 114.0) * 0.4;
    }
    let (sin, cos) = hue.to_radians().sin_cos();
    Some(from_oklab([LIGHTNESS, chroma * cos, chroma * sin]))
}

fn to_oklab(rgb: [u8; 3]) -> [f32; 3] {
    let [r, g, b] = rgb.map(|v| {
        let v = f32::from(v) / 255.0;
        if v <= 0.04045 {
            v / 12.92
        } else {
            ((v + 0.055) / 1.055).powf(2.4)
        }
    });
    let l = (0.412_221_46 * r + 0.536_332_55 * g + 0.051_445_995 * b).cbrt();
    let m = (0.211_903_5 * r + 0.680_699_5 * g + 0.107_396_96 * b).cbrt();
    let s = (0.088_302_46 * r + 0.281_718_85 * g + 0.629_978_7 * b).cbrt();
    [
        0.210_454_26 * l + 0.793_617_8 * m - 0.004_072_047 * s,
        1.977_998_5 * l - 2.428_592_2 * m + 0.450_593_7 * s,
        0.025_904_037 * l + 0.782_771_77 * m - 0.808_675_77 * s,
    ]
}

fn from_oklab([lightness, a, b]: [f32; 3]) -> [u8; 3] {
    let l = (lightness + 0.396_337_78 * a + 0.215_803_76 * b).powi(3);
    let m = (lightness - 0.105_561_346 * a - 0.063_854_17 * b).powi(3);
    let s = (lightness - 0.089_484_18 * a - 1.291_485_5 * b).powi(3);
    [
        4.076_741_7 * l - 3.307_711_6 * m + 0.230_969_94 * s,
        -1.268_438 * l + 2.609_757_4 * m - 0.341_319_4 * s,
        -0.004_196_086_3 * l - 0.703_418_6 * m + 1.707_614_7 * s,
    ]
    .map(|v| {
        let v = v.clamp(0.0, 1.0);
        let v = if v <= 0.003_130_8 {
            v * 12.92
        } else {
            1.055 * v.powf(1.0 / 2.4) - 0.055
        };
        (v * 255.0).round() as u8
    })
}

/// Delivers synthetic thumbnails to a cache made by `new_synthetic`.
pub struct SyntheticFeed(SyncSender<Completion>);

impl SyntheticFeed {
    /// Queue a solid-colour thumbnail; false when the bounded queue is full.
    pub fn push(&self, url: &str, shade: u8) -> bool {
        let pixels = vec![shade; (SIDE * SIDE * 3) as usize];
        let tint = compute_tint_rgb(&pixels);
        let buffer = SharedPixelBuffer::<Rgb8Pixel>::clone_from_slice(&pixels, SIDE, SIDE);
        self.0
            .try_send(Completion {
                url: url.to_owned(),
                side: SIDE,
                generation: 0,
                buffer: Some(buffer),
                tint,
            })
            .is_ok()
    }
}

/// Call all methods from the UI thread. `poll()` reports completed requests;
/// refresh visible model rows when it returns true to display images and refill
/// available request slots. Clones handed to models share
/// their pixel storage; model rows should also be bounded by the caller.
pub struct ArtworkCache {
    entries: HashMap<(String, u32), Entry>,
    lru_clock: u64,
    pending: HashSet<(String, u32)>,
    requests: Option<Arc<RequestQueue>>,
    /// Shelf cover size in physical pixels, newest last. Older sizes stay
    /// usable as stand-ins while a resized window loads sharper covers.
    /// One pixel: the UI draws a plain placeholder until the cover arrives.
    loading: Image,
    tile_sides: VecDeque<u32>,
    scale: f32,
    results: Receiver<Completion>,
    generation: Arc<AtomicU64>,
    stopped: Arc<AtomicBool>,
}

impl ArtworkCache {
    /// A cache with networking disabled, for smoke fixtures and offline mode.
    pub fn new_disabled() -> Self {
        let (_, results) = mpsc::sync_channel(PENDING_CAPACITY);
        Self {
            entries: HashMap::with_capacity(CACHE_CAPACITY),
            lru_clock: 0,
            pending: HashSet::with_capacity(PENDING_CAPACITY),
            requests: None,
            loading: Image::from_rgb8(SharedPixelBuffer::<Rgb8Pixel>::new(1, 1)),
            tile_sides: VecDeque::from([SIDE]),
            scale: 1.0,
            results,
            generation: Arc::new(AtomicU64::new(0)),
            stopped: Arc::new(AtomicBool::new(false)),
        }
    }

    /// A networkless cache whose completions are fed by `SyntheticFeed`, so
    /// stress fixtures can exercise the completion/refresh path deterministically.
    pub fn new_synthetic() -> (Self, SyntheticFeed) {
        let (sender, results) = mpsc::sync_channel(PENDING_CAPACITY);
        let cache = Self {
            entries: HashMap::with_capacity(CACHE_CAPACITY),
            lru_clock: 0,
            pending: HashSet::with_capacity(PENDING_CAPACITY),
            requests: None,
            loading: Image::from_rgb8(SharedPixelBuffer::<Rgb8Pixel>::new(1, 1)),
            tile_sides: VecDeque::from([SIDE]),
            scale: 1.0,
            results,
            generation: Arc::new(AtomicU64::new(0)),
            stopped: Arc::new(AtomicBool::new(false)),
        };
        (cache, SyntheticFeed(sender))
    }

    pub fn new() -> Self {
        let requests = Arc::new(RequestQueue::default());
        let (result_tx, results) = mpsc::sync_channel(PENDING_CAPACITY);
        let generation = Arc::new(AtomicU64::new(0));
        let stopped = Arc::new(AtomicBool::new(false));
        let agent = agent();
        // Dropping the handles detaches the workers. Shutdown never joins an HTTP
        // request on the UI thread; closed channels and the flag end the workers.
        let mut spawned = false;
        for index in 0..FETCHERS {
            let request_rx = requests.clone();
            let result_tx = result_tx.clone();
            let worker_generation = generation.clone();
            let worker_stopped = stopped.clone();
            let agent = agent.clone();
            spawned |= std::thread::Builder::new()
                .name(format!("artwork-{index}"))
                .spawn(move || {
                    worker(
                        agent,
                        request_rx,
                        result_tx,
                        worker_generation,
                        worker_stopped,
                    )
                })
                .is_ok();
        }
        Self {
            entries: HashMap::with_capacity(CACHE_CAPACITY),
            lru_clock: 0,
            pending: HashSet::with_capacity(PENDING_CAPACITY),
            requests: spawned.then_some(requests),
            loading: Image::from_rgb8(SharedPixelBuffer::<Rgb8Pixel>::new(1, 1)),
            tile_sides: VecDeque::from([SIDE]),
            scale: 1.0,
            results,
            generation,
            stopped,
        }
    }

    /// Cached representative tint colour for a URL (computed off the UI thread).
    pub fn tint_for(&self, url: &str) -> Option<Color> {
        let lookup = |side: u32| {
            self.entries
                .get(&(url.to_owned(), side))
                .and_then(|entry| entry.tint)
        };
        let rgb = self.sides().into_iter().find_map(lookup)?;
        Some(Color::from_rgb_u8(rgb[0], rgb[1], rgb[2]))
    }

    /// Match decoding to the window: its scale and the shelf cover size.
    pub fn set_sizes(&mut self, tile: f32, scale: f32) {
        self.scale = scale.clamp(1.0, 3.0);
        let side = ((tile * self.scale).round() as u32).clamp(64, 480);
        if self.tile_sides.back() != Some(&side) {
            self.tile_sides.retain(|known| *known != side);
            self.tile_sides.push_back(side);
            if self.tile_sides.len() > 3 {
                self.tile_sides.pop_front();
            }
        }
    }

    fn tile_side(&self) -> u32 {
        self.tile_sides.back().copied().unwrap_or(SIDE)
    }

    fn scaled(&self, side: u32) -> u32 {
        (side as f32 * self.scale).round() as u32
    }

    /// Every size a cover may be cached at, best stand-in first.
    fn sides(&self) -> Vec<u32> {
        let mut sides: Vec<u32> = self.tile_sides.iter().rev().copied().collect();
        sides.extend([
            FEATURE_SIDE,
            self.scaled(HERO_SIDE),
            self.scaled(PLAYER_SIDE),
            self.scaled(ROW_SIDE),
        ]);
        sides
    }

    /// Any cached rendition of this cover, without loading or touching the LRU.
    fn stand_in(&self, url: &str) -> Image {
        self.sides()
            .into_iter()
            .find_map(|side| {
                self.entries
                    .get(&(url.to_owned(), side))
                    .and_then(|entry| entry.image.clone())
            })
            .unwrap_or_default()
    }

    /// What to show for a cover that is not here: nothing once it keeps failing.
    fn awaited(&self, url: &str, side: u32) -> Image {
        match self.entries.get(&(url.to_owned(), side)) {
            Some(entry) if entry.image.is_none() && !entry.retrying() => Image::default(),
            _ => self.loading.clone(),
        }
    }

    /// A shelf cover that is off screen: kept if cached, never requested.
    pub fn cached(&self, url: &str) -> Image {
        let image = self.stand_in(url);
        if image.size().width > 0 {
            image
        } else {
            self.awaited(url, self.tile_side())
        }
    }

    /// A row cover that is off screen: kept if cached, never requested.
    pub fn cached_row(&self, url: &str) -> Image {
        self.entries
            .get(&(url.to_owned(), self.scaled(ROW_SIDE)))
            .and_then(|entry| entry.image.clone())
            .unwrap_or_else(|| self.awaited(url, self.scaled(ROW_SIDE)))
    }

    /// Return a shelf cover, or a stand-in while it loads (empty when there is
    /// none; the UI then draws its placeholder). Never blocks.
    pub fn get_or_request(&mut self, url: &str) -> Image {
        self.sharp_or_stand_in(url, self.tile_side(), false)
    }

    /// A cover for rows, the sidebar and shortcuts.
    pub fn get_or_request_row(&mut self, url: &str) -> Image {
        self.sharp_or_stand_in(url, self.scaled(ROW_SIDE), false)
    }

    pub fn get_or_request_hero(&mut self, url: &str) -> Image {
        self.sharp_or_stand_in(url, self.scaled(HERO_SIDE), false)
    }

    pub fn get_or_request_current(&mut self, url: &str) -> Image {
        self.sharp_or_stand_in(url, self.scaled(PLAYER_SIDE), true)
    }

    /// Fetch an upcoming song's player cover, so its picture and colour are
    /// there the moment it starts.
    pub fn prepare_current(&mut self, url: &str) {
        self.request(url, self.scaled(PLAYER_SIDE), false);
    }

    fn sharp_or_stand_in(&mut self, url: &str, side: u32, priority: bool) -> Image {
        let image = self.request(url, side, priority);
        if image.size().width > 0 {
            image
        } else {
            // A list cover stretched over a tile is a mosaic; the placeholder
            // looks better for the moment the real one takes.
            let image = self.stand_in(url);
            if image.size().width * 2 >= side {
                image
            } else {
                self.awaited(url, side)
            }
        }
    }

    /// The current song's cover at Now Playing size, from a larger source.
    pub fn get_or_request_large(&mut self, url: &str, side: f32) -> Image {
        let side = self.scaled(side.clamp(64.0, 480.0) as u32);
        self.request(&large_url(url), side, true)
    }

    pub fn get_or_request_feature(&mut self, url: &str) -> Image {
        self.sharp_or_stand_in(url, self.tile_side(), false)
    }

    fn next_stamp(&mut self) -> u64 {
        self.lru_clock = self.lru_clock.wrapping_add(1);
        self.lru_clock
    }

    fn request(&mut self, url: &str, side: u32, priority: bool) -> Image {
        // Check the cache before reparsing already validated URLs on every refresh.
        let key = (url.to_owned(), side);
        if let Some(entry) = self.entries.get_mut(&key) {
            if !entry.retry_due() {
                self.lru_clock = self.lru_clock.wrapping_add(1);
                entry.last_used = self.lru_clock;
                return entry.image.clone().unwrap_or_default();
            }
        }
        let pending = self.pending.contains(&key);
        if priority && pending {
            if let Some(requests) = &self.requests {
                let mut items = requests.items.lock().unwrap();
                if let Some(index) = items
                    .iter()
                    .position(|item| item.url == url && item.side == side)
                {
                    let request = items.remove(index).unwrap();
                    items.push_front(request);
                }
            }
            return Image::default();
        }
        if !allowed_url(url)
            || (!priority && (self.pending.len() >= PENDING_CAPACITY || pending))
            || (priority && self.pending.len() > PENDING_CAPACITY && !pending)
        {
            return Image::default();
        }
        if side == FEATURE_SIDE
            && self
                .pending
                .iter()
                .filter(|(_, size)| *size == FEATURE_SIDE)
                .count()
                >= FEATURE_CAPACITY
        {
            return Image::default();
        }
        let request = Request {
            url: key.0.clone(),
            side,
            generation: self.generation.load(Ordering::Acquire),
        };
        if self
            .requests
            .as_ref()
            .is_some_and(|sender| sender.enqueue(request, priority))
        {
            self.pending.insert(key);
        }
        Image::default()
    }

    pub fn poll(&mut self) -> bool {
        let completed = !self.poll_completed().is_empty();
        self.recall_failed() || completed
    }

    /// Whether a failed cover is due another attempt. Pages request covers as
    /// they redraw, so without this a failure would stay until the next scroll.
    fn recall_failed(&mut self) -> bool {
        let mut due = false;
        for entry in self.entries.values_mut() {
            if !entry.recalled && entry.retrying() && entry.retry_due() {
                entry.recalled = true;
                due = true;
            }
        }
        due
    }

    /// Drain completed artwork thumbnails (already packed into SharedPixelBuffers
    /// on worker threads) and return the completed URLs for targeted row updates.
    pub fn poll_completed(&mut self) -> Vec<String> {
        let mut completed = Vec::new();
        while let Ok(result) = self.results.try_recv() {
            if result.generation != self.generation.load(Ordering::Acquire) {
                continue;
            }
            self.pending.remove(&(result.url.clone(), result.side));
            let image = result.buffer.map(Image::from_rgb8);
            completed.push(result.url.clone());
            self.insert_with_tint(result.url, result.side, image, result.tint);
        }
        completed
    }

    /// Clear account-related artwork and invalidate queued/in-progress completions.
    pub fn clear(&mut self) {
        self.generation.fetch_add(1, Ordering::AcqRel);
        self.entries.clear();
        self.pending.clear();
        if let Some(requests) = &self.requests {
            requests.items.lock().unwrap().clear();
        }
        while self.results.try_recv().is_ok() {}
    }

    #[cfg(test)]
    fn insert(&mut self, url: String, side: u32, image: Option<Image>) {
        self.insert_with_tint(url, side, image, None);
    }

    fn insert_with_tint(
        &mut self,
        url: String,
        side: u32,
        image: Option<Image>,
        tint: Option<[u8; 3]>,
    ) {
        let key = (url, side);
        let earlier = self.entries.remove(&key).map_or(0, |entry| entry.failures);
        let failures = if image.is_some() { 0 } else { earlier + 1 };
        if side == FEATURE_SIDE {
            let feature_count = self
                .entries
                .keys()
                .filter(|(_, s)| *s == FEATURE_SIDE)
                .count();
            if feature_count >= FEATURE_CAPACITY {
                if let Some(oldest_key) = self
                    .entries
                    .iter()
                    .filter(|((_, s), _)| *s == FEATURE_SIDE)
                    .min_by_key(|(_, entry)| entry.last_used)
                    .map(|(k, _)| k.clone())
                {
                    self.entries.remove(&oldest_key);
                }
            }
        }
        if self.entries.len() == CACHE_CAPACITY {
            if let Some(oldest_key) = self
                .entries
                .iter()
                .min_by_key(|(_, entry)| entry.last_used)
                .map(|(k, _)| k.clone())
            {
                self.entries.remove(&oldest_key);
            }
        }
        let stamp = self.next_stamp();
        self.entries.insert(
            key,
            Entry {
                image,
                tint,
                stored: Instant::now(),
                last_used: stamp,
                failures,
                recalled: false,
            },
        );
    }
}

impl Drop for ArtworkCache {
    fn drop(&mut self) {
        self.stopped.store(true, Ordering::Release);
        if let Some(requests) = self.requests.take() {
            let _guard = requests.items.lock().unwrap();
            requests.wake.notify_all();
        }
    }
}

fn allowed_url(value: &str) -> bool {
    if value.len() > MAX_URL_BYTES
        || value.contains('\\')
        || value.chars().any(|c| c.is_control() || c.is_whitespace())
    {
        return false;
    }
    let Ok(url) = url::Url::parse(value) else {
        return false;
    };
    if url.scheme() != "https"
        || !url.username().is_empty()
        || url.password().is_some()
        || url.port_or_known_default() != Some(443)
        || url.fragment().is_some()
    {
        return false;
    }
    url.host_str().is_some_and(|host| {
        ["ytimg.com", "ggpht.com", "googleusercontent.com"]
            .iter()
            .any(|suffix| {
                host == *suffix
                    || host
                        .strip_suffix(suffix)
                        .is_some_and(|prefix| prefix.ends_with('.'))
            })
    })
}

fn agent() -> ureq::Agent {
    let config = ureq::Agent::config_builder()
        .https_only(true)
        .max_redirects(0)
        .timeout_global(Some(Duration::from_secs(5)))
        .max_idle_connections(FETCHERS * 3)
        .max_idle_connections_per_host(FETCHERS)
        .input_buffer_size(16 * 1024)
        .output_buffer_size(4096)
        .max_response_header_size(16 * 1024)
        .build();
    config.into()
}

fn worker(
    agent: ureq::Agent,
    requests: Arc<RequestQueue>,
    results: SyncSender<Completion>,
    generation: Arc<AtomicU64>,
    stopped: Arc<AtomicBool>,
) {
    while let Some(request) = requests.next(&stopped) {
        if stopped.load(Ordering::Acquire) {
            break;
        }
        if request.generation != generation.load(Ordering::Acquire) {
            continue;
        }
        // Ask for the size that will be drawn; some covers only exist as listed.
        let sized = sized_url(&request.url, request.side);
        let pixels = fetch(&agent, &sized, request.side).or_else(|| {
            (sized != request.url)
                .then(|| fetch(&agent, &request.url, request.side))
                .flatten()
        });
        let (buffer, tint) = match pixels {
            Some(pixels) => {
                let tint = compute_tint_rgb(&pixels);
                let buffer = SharedPixelBuffer::<Rgb8Pixel>::clone_from_slice(
                    &pixels,
                    request.side,
                    request.side,
                );
                (Some(buffer), tint)
            }
            None => (None, None),
        };
        if stopped.load(Ordering::Acquire) {
            break;
        }
        if request.generation != generation.load(Ordering::Acquire) {
            continue;
        }
        if results
            .send(Completion {
                url: request.url,
                side: request.side,
                generation: request.generation,
                buffer,
                tint,
            })
            .is_err()
        {
            break;
        }
    }
}

fn fetch(agent: &ureq::Agent, url: &str, side: u32) -> Option<Vec<u8>> {
    // No cookies, account authorization, Referer, or custom private headers.
    if !allowed_url(url) {
        return None;
    }
    // Feed the HTTP library the same canonical URL that passed host validation.
    let canonical = url::Url::parse(url).ok()?;
    let mut response = agent.get(canonical.as_str()).call().ok()?;
    if !response.status().is_success()
        || response
            .body()
            .content_length()
            .is_some_and(|size| size > MAX_RESPONSE_BYTES as u64)
    {
        return None;
    }
    let bytes = response
        .body_mut()
        .with_config()
        .limit(MAX_RESPONSE_BYTES as u64)
        .read_to_vec()
        .ok()?;
    decode_thumbnail(&bytes, side)
}

fn decode_thumbnail(bytes: &[u8], side: u32) -> Option<Vec<u8>> {
    if bytes.len() > MAX_RESPONSE_BYTES {
        return None;
    }
    let format = image::guess_format(bytes).ok()?;
    if !matches!(
        format,
        ImageFormat::Png | ImageFormat::Jpeg | ImageFormat::WebP
    ) {
        return None;
    }
    let mut limits = Limits::default();
    limits.max_image_width = Some(4096);
    limits.max_image_height = Some(4096);
    limits.max_alloc = Some(16 * 1024 * 1024);
    let reader = || {
        let mut reader = ImageReader::with_format(Cursor::new(bytes), format);
        reader.limits(limits.clone());
        reader
    };
    // Reject huge dimensions before decoding (including small compressed bombs).
    let (width, height) = reader().into_dimensions().ok()?;
    if width == 0 || height == 0 || u64::from(width) * u64::from(height) > MAX_SOURCE_PIXELS {
        return None;
    }
    let image = reader().decode().ok()?;
    // Crop before resizing: resize_to_fill on a 4096×1 input would first
    // allocate a huge intermediate image despite the source pixel cap.
    let edge = width.min(height);
    // Borrow the crop instead of copying up to a million source pixels. Match
    // the source format so filtering retains its original channel precision.
    macro_rules! resized_rgb {
        ($pixels:expr, $variant:ident) => {{
            let view = image::imageops::crop_imm(
                &$pixels,
                (width - edge) / 2,
                (height - edge) / 2,
                edge,
                edge,
            );
            image::DynamicImage::$variant(image::imageops::resize(
                &*view,
                side,
                side,
                FilterType::Triangle,
            ))
            .into_rgb8()
            .into_raw()
        }};
    }
    use image::DynamicImage::*;
    Some(match image {
        ImageLuma8(pixels) => resized_rgb!(pixels, ImageLuma8),
        ImageLumaA8(pixels) => resized_rgb!(pixels, ImageLumaA8),
        ImageRgb8(pixels) => resized_rgb!(pixels, ImageRgb8),
        ImageRgba8(pixels) => resized_rgb!(pixels, ImageRgba8),
        ImageLuma16(pixels) => resized_rgb!(pixels, ImageLuma16),
        ImageLumaA16(pixels) => resized_rgb!(pixels, ImageLumaA16),
        ImageRgb16(pixels) => resized_rgb!(pixels, ImageRgb16),
        ImageRgba16(pixels) => resized_rgb!(pixels, ImageRgba16),
        ImageRgb32F(pixels) => resized_rgb!(pixels, ImageRgb32F),
        ImageRgba32F(pixels) => resized_rgb!(pixels, ImageRgba32F),
        _ => return None,
    })
}

/// Google-hosted covers take their size from the URL's `=w…-h…` suffix, and
/// listings often link one smaller than it is drawn.
fn sized_url(url: &str, side: u32) -> String {
    let google = url::Url::parse(url).is_ok_and(|parsed| {
        parsed.host_str().is_some_and(|host| {
            host.ends_with("googleusercontent.com") || host.ends_with("ggpht.com")
        })
    });
    match url.rsplit_once('=') {
        Some((base, size)) if google && size.starts_with('w') => {
            format!("{base}=w{side}-h{side}-l90-rj")
        }
        _ => url.to_owned(),
    }
}

/// Ask YouTube's image hosts for a larger rendition of the same cover.
/// Google-hosted covers take their size from the URL's `=w…-h…` suffix;
/// video thumbnails switch to the 480px `hqdefault`. Anything else is kept.
pub fn large_url(url: &str) -> String {
    let Ok(parsed) = url::Url::parse(url) else {
        return url.to_owned();
    };
    let host = parsed.host_str().unwrap_or_default();
    if host.ends_with("googleusercontent.com") || host.ends_with("ggpht.com") {
        if let Some((base, _)) = url.rsplit_once('=') {
            return format!("{base}=w544-h544-l90-rj");
        }
    }
    if host == "i.ytimg.com" {
        if let Some((base, _)) = url.rsplit_once('/') {
            if base.contains("/vi/") {
                return format!("{base}/hqdefault.jpg");
            }
        }
    }
    url.to_owned()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn large_covers_request_a_bigger_rendition_of_the_same_image() {
        assert_eq!(
            large_url("https://lh3.googleusercontent.com/abc=w120-h120-l90-rj"),
            "https://lh3.googleusercontent.com/abc=w544-h544-l90-rj"
        );
        assert_eq!(
            large_url("https://i.ytimg.com/vi/K4DyBUG242c/sddefault.jpg?sqp=x"),
            "https://i.ytimg.com/vi/K4DyBUG242c/hqdefault.jpg"
        );
        assert_eq!(
            large_url("https://example.test/a.jpg"),
            "https://example.test/a.jpg"
        );
    }
    #[test]
    fn only_public_https_thumbnail_hosts_are_allowed() {
        for value in [
            "https://i.ytimg.com/vi/test/hqdefault.jpg",
            "https://lh3.googleusercontent.com/art=w120-h120",
            "https://yt3.ggpht.com/art",
            "https://ytimg.com/art",
        ] {
            assert!(allowed_url(value), "{value}");
        }
        for value in [
            "http://i.ytimg.com/art",
            "https://i.ytimg.com.evil.example/art",
            "https://evilytimg.com/art",
            "https://127.0.0.1/art",
            "https://[::1]/art",
            "https://user:password@i.ytimg.com/art",
            "https://i.ytimg.com:8443/art",
            "https://i.ytimg.com/art#fragment",
            "https://i.ytimg.com\\@evil.example/art",
            " https://i.ytimg.com/art",
            "https://i.ytimg.com/\nart",
            "file:///image.png",
            "",
        ] {
            assert!(!allowed_url(value), "{value}");
        }
        assert!(!allowed_url(&format!(
            "https://i.ytimg.com/{}",
            "a".repeat(4096)
        )));
    }

    #[test]
    fn compressed_large_images_are_rejected_before_decode() {
        let source = image::RgbImage::new(1025, 1025);
        let mut bytes = Cursor::new(Vec::new());
        source.write_to(&mut bytes, ImageFormat::Png).unwrap();
        assert!(bytes.get_ref().len() < MAX_RESPONSE_BYTES);
        assert!(decode_thumbnail(bytes.get_ref(), SIDE).is_none());
        assert!(decode_thumbnail(&vec![0; MAX_RESPONSE_BYTES + 1], SIDE).is_none());
    }

    #[test]
    fn decoded_thumbnails_have_fixed_memory_cost() {
        for (width, height) in [(120, 200), (4096, 1)] {
            let source = image::RgbImage::new(width, height);
            let mut bytes = Cursor::new(Vec::new());
            source.write_to(&mut bytes, ImageFormat::Png).unwrap();
            let pixels = decode_thumbnail(bytes.get_ref(), SIDE).unwrap();
            assert_eq!(pixels.len(), (SIDE * SIDE * 3) as usize);
        }
        assert!(decode_thumbnail(b"not an image", SIDE).is_none());
    }

    #[test]
    fn borrowed_crop_preserves_thumbnail_pixels_and_channel_precision() {
        use image::{DynamicImage, ImageBuffer, Luma, LumaA, Rgb, Rgba};

        let check = |source: DynamicImage, format| {
            let mut bytes = Cursor::new(Vec::new());
            source.write_to(&mut bytes, format).unwrap();
            let decoded = image::load_from_memory(bytes.get_ref()).unwrap();
            let edge = decoded.width().min(decoded.height());
            let expected = decoded
                .crop_imm(
                    (decoded.width() - edge) / 2,
                    (decoded.height() - edge) / 2,
                    edge,
                    edge,
                )
                .resize_exact(SIDE, SIDE, FilterType::Triangle)
                .to_rgb8()
                .into_raw();
            assert_eq!(decode_thumbnail(bytes.get_ref(), SIDE).unwrap(), expected);
        };
        for (width, height) in [(137, 211), (211, 137), (96, 96), (4096, 1)] {
            let value = |x, y| ((x * 123 + y * 456) % 65536) as u16;
            for source in [
                DynamicImage::ImageLuma8(ImageBuffer::from_fn(width, height, |x, y| {
                    Luma([value(x, y) as u8])
                })),
                DynamicImage::ImageLumaA8(ImageBuffer::from_fn(width, height, |x, y| {
                    LumaA([value(x, y) as u8, 173])
                })),
                DynamicImage::ImageRgb8(ImageBuffer::from_fn(width, height, |x, y| {
                    Rgb([value(x, y) as u8, 71, 213])
                })),
                DynamicImage::ImageRgba8(ImageBuffer::from_fn(width, height, |x, y| {
                    Rgba([value(x, y) as u8, 71, 213, 173])
                })),
                DynamicImage::ImageLuma16(ImageBuffer::from_fn(width, height, |x, y| {
                    Luma([value(x, y)])
                })),
                DynamicImage::ImageLumaA16(ImageBuffer::from_fn(width, height, |x, y| {
                    LumaA([value(x, y), 41357])
                })),
                DynamicImage::ImageRgb16(ImageBuffer::from_fn(width, height, |x, y| {
                    Rgb([value(x, y), 13271, 51357])
                })),
                DynamicImage::ImageRgba16(ImageBuffer::from_fn(width, height, |x, y| {
                    Rgba([value(x, y), 13271, 51357, 41357])
                })),
            ] {
                check(source, ImageFormat::Png);
            }
        }
        for format in [ImageFormat::Jpeg, ImageFormat::WebP] {
            check(
                DynamicImage::ImageRgb8(ImageBuffer::from_fn(137, 211, |x, y| {
                    Rgb([x as u8, y as u8, 71])
                })),
                format,
            );
        }
    }

    // Use disconnected channels so cache tests cannot perform network requests.
    fn offline_cache() -> ArtworkCache {
        ArtworkCache::new_disabled()
    }

    #[test]
    fn failure_cache_is_bounded_and_recent_entries_survive_eviction() {
        let mut cache = offline_cache();
        for index in 0..CACHE_CAPACITY {
            cache.insert(format!("https://i.ytimg.com/{index}"), SIDE, None);
        }
        cache.get_or_request("https://i.ytimg.com/0");
        cache.insert("https://i.ytimg.com/new".into(), SIDE, None);
        assert_eq!(cache.entries.len(), CACHE_CAPACITY);
        assert!(cache.entries.keys().any(|(url, _)| url.ends_with("/0")));
        assert!(!cache.entries.keys().any(|(url, _)| url.ends_with("/1")));
        cache.clear();
        assert!(cache.entries.is_empty());
        assert!(cache.pending.is_empty());
        assert_eq!(cache.generation.load(Ordering::Acquire), 1);
    }

    #[test]
    fn every_thumbnail_on_screen_at_once_survives_refresh_passes() {
        // Sidebar covers (40), a track list (up to 40), the queue panel (up to
        // 40), the current song and the playlist header can all be on screen
        // together. A smaller cache evicts covers that are still visible; each
        // refresh then re-requests them, so artwork flickers and downloads
        // never settle.
        const ON_SCREEN: usize = 40 + 40 + 40 + 2;
        let mut cache = offline_cache();
        let urls: Vec<String> = (0..ON_SCREEN)
            .map(|index| format!("https://i.ytimg.com/{index}"))
            .collect();
        for url in &urls {
            let image = Image::from_rgb8(SharedPixelBuffer::<Rgb8Pixel>::new(1, 1));
            cache.insert(url.clone(), SIDE, Some(image));
        }
        for _ in 0..3 {
            for url in &urls {
                assert!(
                    cache.get_or_request(url).size().width > 0,
                    "{url} was evicted while still on screen"
                );
            }
        }
    }

    #[test]
    fn requests_coalesce_and_the_pending_queue_stays_bounded() {
        let mut cache = offline_cache();
        let requests = Arc::new(RequestQueue::default());
        cache.requests = Some(requests.clone());
        for index in 0..PENDING_CAPACITY + 5 {
            let url = format!("https://i.ytimg.com/{index}");
            cache.get_or_request(&url);
            cache.get_or_request(&url);
        }
        assert_eq!(cache.pending.len(), PENDING_CAPACITY);
        assert_eq!(requests.items.lock().unwrap().len(), PENDING_CAPACITY);
        cache.insert("https://i.ytimg.com/failure".into(), SIDE, None);
        cache.pending.clear();
        cache.get_or_request("https://i.ytimg.com/failure");
        assert_eq!(requests.items.lock().unwrap().len(), PENDING_CAPACITY);
    }

    #[test]
    fn current_cover_is_promoted_ahead_of_scrolling_without_unbounding_work() {
        let mut cache = offline_cache();
        let requests = Arc::new(RequestQueue::default());
        cache.requests = Some(requests.clone());
        for index in 0..PENDING_CAPACITY {
            cache.get_or_request(&format!("https://i.ytimg.com/{index}"));
        }
        // The player draws its own size, so it is a download of its own.
        cache.get_or_request_current("https://i.ytimg.com/playing");
        assert_eq!(
            requests.items.lock().unwrap().front().unwrap().url,
            "https://i.ytimg.com/playing"
        );
        assert_eq!(cache.pending.len(), PENDING_CAPACITY + 1);
        // One queued while the song was still upcoming moves to the front.
        cache.clear();
        cache.prepare_current("https://i.ytimg.com/next");
        cache.get_or_request("https://i.ytimg.com/shelf");
        requests.items.lock().unwrap().rotate_left(1);
        cache.get_or_request_current("https://i.ytimg.com/next");
        assert_eq!(
            requests.items.lock().unwrap().front().unwrap().url,
            "https://i.ytimg.com/next"
        );
        assert_eq!(cache.pending.len(), 2);
        for index in 0..=PENDING_CAPACITY {
            cache.get_or_request(&format!("https://i.ytimg.com/{index}"));
        }
        cache.get_or_request_current("https://i.ytimg.com/playing");
        assert_eq!(cache.pending.len(), PENDING_CAPACITY + 1);
        cache.get_or_request_current("https://i.ytimg.com/another");
        assert_eq!(cache.pending.len(), PENDING_CAPACITY + 1);
        cache.clear();
        assert!(requests.items.lock().unwrap().is_empty());
    }

    #[test]
    fn featured_artwork_stays_bounded_and_separate_from_normal_thumbnails() {
        let mut cache = offline_cache();
        let queue = Arc::new(RequestQueue::default());
        cache.requests = Some(queue.clone());
        let url = "https://i.ytimg.com/same";
        cache.get_or_request(url);
        cache.get_or_request_feature(url);
        for index in 0..8 {
            let other = format!("https://i.ytimg.com/feature-{index}");
            cache.get_or_request_feature(&other);
            cache.insert(other, FEATURE_SIDE, None);
        }
        let queued = queue.items.lock().unwrap();
        assert_eq!(
            queued
                .iter()
                .filter(|request| request.side == FEATURE_SIDE)
                .count(),
            FEATURE_CAPACITY
        );
        assert_eq!(
            queued.iter().filter(|request| request.url == url).count(),
            2
        );
        assert_eq!(
            cache
                .entries
                .keys()
                .filter(|(_, side)| *side == FEATURE_SIDE)
                .count(),
            FEATURE_CAPACITY
        );

        let pixels = image::RgbImage::new(400, 400);
        let mut bytes = Cursor::new(Vec::new());
        pixels.write_to(&mut bytes, ImageFormat::Png).unwrap();
        assert_eq!(
            decode_thumbnail(bytes.get_ref(), FEATURE_SIDE)
                .unwrap()
                .len(),
            (FEATURE_SIDE * FEATURE_SIDE * 3) as usize
        );
    }

    #[test]
    fn a_failed_cover_is_recalled_once_per_attempt_then_counts_as_missing() {
        let mut cache = offline_cache();
        let url = "https://i.ytimg.com/slow";
        let key = (url.to_owned(), SIDE);
        for (attempt, wait) in RETRY_AFTER.into_iter().enumerate() {
            cache.insert(url.into(), SIDE, None);
            assert_eq!(cache.entries[&key].failures, attempt + 1);
            assert!(!cache.poll(), "too early for another attempt");
            // Still coming: a plain placeholder rather than a generated cover.
            assert_eq!(cache.get_or_request(url).size().width, 1);
            cache.entries.get_mut(&key).unwrap().stored = Instant::now() - wait;
            assert!(cache.poll());
            assert!(!cache.poll(), "one recall per failure");
        }
        cache.insert(url.into(), SIDE, None);
        assert_eq!(cache.get_or_request(url).size().width, 0);
        let image = Image::from_rgb8(SharedPixelBuffer::<Rgb8Pixel>::new(SIDE, SIDE));
        cache.insert(url.into(), SIDE, Some(image));
        assert_eq!(cache.entries[&key].failures, 0);
        assert_eq!(cache.get_or_request(url).size().width, SIDE);
    }

    #[test]
    fn a_covers_tint_is_its_own_main_colour() {
        let cover = |areas: &[(usize, [u8; 3])]| -> Vec<u8> {
            areas
                .iter()
                .flat_map(|&(count, rgb)| std::iter::repeat_n(rgb, count))
                .flatten()
                .collect()
        };
        let tint = |areas: &[(usize, [u8; 3])]| compute_tint_rgb(&cover(areas)).unwrap();
        let spread = |[r, g, b]: [u8; 3]| r.max(g).max(b) - r.min(g).min(b);

        // Yellow and orange stay warm and golden instead of turning red.
        let [r, g, b] = tint(&[(900, [246, 217, 24]), (100, [200, 60, 40])]);
        assert!(r > g && g > b && r - g < 80, "{r} {g} {b}");
        let [r, g, b] = tint(&[(500, [0, 0, 0]), (500, [30, 70, 200])]);
        assert!(b > g && g > r, "{r} {g} {b}");
        // A black border does not hide the picture; a sticker is not its colour.
        assert!(spread(tint(&[(700, [5, 5, 5]), (300, [180, 150, 110])])) > 20);
        assert!(spread(tint(&[(970, [128, 128, 128]), (30, [250, 230, 20])])) < 8);
        assert!(spread(tint(&[(1000, [230, 230, 230])])) < 8);
        assert_eq!(compute_tint_rgb(&[]), None);
    }

    #[test]
    fn stale_results_cannot_repopulate_a_cleared_cache() {
        let mut cache = offline_cache();
        let (sender, receiver) = mpsc::sync_channel(PENDING_CAPACITY);
        cache.results = receiver;
        cache.clear();
        sender
            .send(Completion {
                url: "https://i.ytimg.com/old".into(),
                side: SIDE,
                generation: 0,
                buffer: Some(SharedPixelBuffer::<Rgb8Pixel>::new(SIDE, SIDE)),
                tint: None,
            })
            .unwrap();
        assert!(!cache.poll());
        assert!(cache.entries.is_empty());
    }
}

/// Four shared vector covers, stable across screens and app restarts.
pub fn fallback_variant(id: &str) -> i32 {
    (id.bytes().fold(2_166_136_261u32, |hash, byte| {
        (hash ^ u32::from(byte)).wrapping_mul(16_777_619)
    }) & 3) as i32
}
#[cfg(test)]
mod fallback_tests {
    #[test]
    fn variants_are_stable_bounded_and_not_all_the_same() {
        let values: Vec<_> = (0..100)
            .map(|i| super::fallback_variant(&format!("playlist-{i}")))
            .collect();
        assert!(values.iter().all(|i| (0..4).contains(i)));
        assert!((0..4).all(|i| values.contains(&i)));
        assert_eq!(
            super::fallback_variant("saved-playlist"),
            super::fallback_variant("saved-playlist")
        );
    }
}
