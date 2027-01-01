//! On-demand lyrics. One cancellable worker, one song, no disk cache.
use super::*;
use tide_provider::{LyricLine, Response, SavedConnection};

#[derive(Clone, PartialEq, Eq)]
struct Key {
    generation: u64,
    video: String,
    connection: SavedConnection,
}
struct Work {
    key: Key,
    cancel: Arc<AtomicBool>,
    handle: std::thread::JoinHandle<()>,
    receiver: mpsc::Receiver<Result<Response, String>>,
}
#[derive(Default)]
struct Runtime {
    key: Option<Key>,
    worker: Option<Work>,
    lines: Vec<LyricLine>,
    attempted: bool,
    external_after: Option<Instant>,
    clock: Clock,
    /// The line whose words are on screen, and those words.
    sung: Option<(usize, Vec<Word>, Rc<VecModel<LyricWord>>)>,
    backdrop: tide_music::lyrics_effects::Backdrop,
}
impl Runtime {
    fn accepts(&self, key: &Key, cancelled: bool) -> bool {
        !cancelled && self.key.as_ref() == Some(key)
    }

    fn release_view(&mut self) {
        if let Some(work) = &self.worker {
            work.cancel.store(true, Ordering::Release);
        }
        self.key = None;
        self.lines = Vec::new();
        self.sung = None;
        self.attempted = false;
        self.backdrop.clear();
    }
}

pub struct Lyrics {
    timer: slint::Timer,
    runtime: Rc<RefCell<Runtime>>,
}
impl Drop for Lyrics {
    fn drop(&mut self) {
        self.timer.stop();
        if let Some(work) = self.runtime.borrow_mut().worker.take() {
            work.cancel.store(true, Ordering::Release);
            let _ = work.handle.join();
        }
    }
}

fn valid(lines: &[LyricLine], synced: bool, source: &str) -> bool {
    if lines.len() > 1000 || source.len() > 512 || source.chars().any(char::is_control) {
        return false;
    }
    let mut total_bytes = 0_usize;
    let mut prev_start: Option<u64> = None;
    for l in lines {
        total_bytes = total_bytes.saturating_add(l.text.len());
        if total_bytes > 128_000 || l.words.len() > 100 {
            return false;
        }
        let mut char_count = 0_usize;
        for c in l.text.chars() {
            char_count += 1;
            if char_count > 500 || c.is_control() {
                return false;
            }
        }
        if synced {
            let Some(start) = l.start_ms else {
                return false;
            };
            if start > 86_400_000 || l.end_ms.is_some_and(|end| end < start || end > 86_400_000) {
                return false;
            }
            if prev_start.is_some_and(|p| p > start) {
                return false;
            }
            prev_start = Some(start);
        } else if l.start_ms.is_some() || l.end_ms.is_some() {
            return false;
        }
        let mut prev_word: Option<(u64, usize)> = None;
        for word in &l.words {
            if !l.start_ms.is_some_and(|start| {
                (start..=l.end_ms.unwrap_or(86_400_000)).contains(&word.start_ms)
            }) || word.end_byte == 0
                || !l.text.is_char_boundary(word.end_byte)
            {
                return false;
            }
            if let Some((ps, pe)) = prev_word {
                if ps > word.start_ms || pe >= word.end_byte {
                    return false;
                }
            }
            prev_word = Some((word.start_ms, word.end_byte));
        }
        if l.words
            .last()
            .is_some_and(|word| word.end_byte != l.text.len())
        {
            return false;
        }
    }
    true
}

/// Player positions arrive every quarter second, too coarse for a word. Count
/// on between them while the song plays.
#[derive(Default)]
struct Clock {
    generation: u64,
    reported: f64,
    base: f64,
    at: Option<Instant>,
}
impl Clock {
    fn read(&mut self, generation: u64, reported: f64, running: bool, now: Instant) -> f64 {
        let since = self
            .at
            .filter(|_| running && generation == self.generation && reported.is_finite())
            .map(|at| now.saturating_duration_since(at).as_secs_f64());
        let Some(since) = since else {
            (self.generation, self.reported, self.base) = (generation, reported, reported);
            self.at = Some(now);
            return reported;
        };
        // Without news for a second, playback has probably stalled.
        let counted = self.base + since.min(1.0);
        if reported == self.reported {
            return counted;
        }
        self.reported = reported;
        self.at = Some(now);
        // A report is already a little old when it is read, so being slightly
        // ahead of it is right. Anything more is a seek.
        self.base = if (0.0..0.4).contains(&(counted - reported)) {
            counted
        } else {
            reported
        };
        self.base
    }
}

/// Choose the line one timer tick ahead, so it is never late.
const TICK_MS: u64 = 100;
/// A shorter pause between lines is a breath, not an instrumental break.
const BREAK_MS: u64 = 2000;

/// When the singing of line `index` stops: its own end, or the empty line that
/// marks a break. `None` if it simply lasts until the next line.
fn sung_until(lines: &[LyricLine], index: usize) -> Option<u64> {
    lines[index].end_ms.or_else(|| {
        lines
            .get(index + 1)
            .filter(|next| next.text.is_empty())
            .and_then(|next| next.start_ms)
    })
}

/// When the instrumental break before line `index` begins, if there is one.
fn break_before(lines: &[LyricLine], index: usize) -> Option<u64> {
    let start = lines[index].start_ms?;
    if lines[index].text.is_empty() {
        return None;
    }
    let begins = match lines[..index]
        .iter()
        .rposition(|line| !line.text.is_empty())
    {
        Some(previous) => sung_until(lines, previous)?,
        None => 0,
    };
    (start.saturating_sub(begins) >= BREAK_MS).then_some(begins)
}

/// Where a synced song is: the line being sung or, in a gap, the next line and
/// when the gap began.
#[derive(Clone, Copy, Debug, PartialEq)]
enum Stage {
    Nothing,
    Line(usize),
    Gap(usize, u64),
}
fn stage(lines: &[LyricLine], position: f64) -> Stage {
    if !position.is_finite() || position < 0.0 || lines.first().is_none_or(|l| l.start_ms.is_none())
    {
        return Stage::Nothing;
    }
    let now = position * 1000.0;
    let started = lines.partition_point(|l| l.start_ms.unwrap_or(u64::MAX) as f64 <= now);
    let current = lines[..started].iter().rposition(|l| !l.text.is_empty());
    if let Some(index) = current {
        if sung_until(lines, index).is_none_or(|end| now < end as f64) {
            return Stage::Line(index);
        }
    }
    let next = lines[started..]
        .iter()
        .position(|l| !l.text.is_empty())
        .map(|offset| started + offset);
    let Some(next) = next else {
        return Stage::Nothing;
    };
    match (break_before(lines, next), current) {
        (Some(begins), _) => Stage::Gap(next, begins),
        // Keep the last line lit through a breath instead of blinking.
        (None, Some(index)) => Stage::Line(index),
        (None, None) => Stage::Gap(next, 0),
    }
}

/// A word on screen and when it is sung, in milliseconds.
#[derive(Clone, Debug, PartialEq)]
struct Word {
    text: String,
    start: f64,
    end: f64,
    emphasis: f32,
    spaced: bool,
}
impl Word {
    /// Before, around or after the word. The page's own clock may be slightly
    /// off, so it follows the word from a little before to a little after.
    fn phase(&self, position: f64) -> i32 {
        let now = position * 1000.0;
        if now + 250.0 < self.start {
            0
        } else if now < self.end + 250.0 {
            1
        } else {
            2
        }
    }
}

fn visible_chars(text: &str) -> usize {
    text.chars().filter(|c| !c.is_whitespace()).count()
}

/// The timed pieces of a line: text, start and end in milliseconds.
fn pieces(line: &LyricLine) -> impl Iterator<Item = (&str, f64, f64)> {
    line.words.iter().enumerate().map(|(index, word)| {
        let from = index
            .checked_sub(1)
            .map_or(0, |previous| line.words[previous].end_byte);
        let begins = word.start_ms as f64;
        let ends = line
            .words
            .get(index + 1)
            .map(|next| next.start_ms)
            .or(line.end_ms)
            .map_or(begins + 600.0, |ms| ms as f64);
        (
            line.text.get(from..word.end_byte).unwrap_or(""),
            begins,
            ends,
        )
    })
}

/// Split a word-timed line into the words to draw. Empty when one of them might
/// not fit the page: a word cannot wrap, so the whole line is lit instead.
fn words(line: &LyricLine) -> Vec<Word> {
    // Chinese, Japanese and similar text has no spaces to wrap at.
    let wide = |c: char| c >= '\u{2e80}';
    let spaced = line.text.contains(char::is_whitespace) || !line.text.contains(wide);
    let parts: Vec<&str> = if spaced {
        line.text.split_whitespace().collect()
    } else {
        pieces(line).map(|(text, ..)| text).collect()
    };
    let width = |text: &str| -> usize { text.chars().map(|c| 1 + usize::from(wide(c))).sum() };
    if line.words.is_empty() || parts.iter().any(|part| width(part) > 24) {
        return Vec::new();
    }
    let mut from = 0.0;
    parts
        .into_iter()
        .map(|text| {
            let length = visible_chars(text) as f64;
            // Timing may cover syllables or several words at once.
            let (mut at, mut start, mut end) = (0.0, None, 0.0);
            for (piece, begins, ends) in pieces(line) {
                let count = visible_chars(piece) as f64;
                let (first, last) = (f64::max(from, at), f64::min(from + length, at + count));
                if last > first {
                    let time = |char: f64| begins + (ends - begins).max(0.0) * (char - at) / count;
                    start.get_or_insert(time(first));
                    end = time(last);
                }
                at += count;
            }
            from += length;
            let start = start.unwrap_or(end);
            Word {
                text: text.to_owned(),
                start,
                end,
                // Quick words pass without a glow.
                emphasis: ((end - start - 250.0) / 650.0).clamp(0.0, 1.0) as f32,
                spaced,
            }
        })
        .collect()
}

/// Publish the words of the active line, then only phases that change.
fn show_words(r: &mut Runtime, ui: &AppWindow, active: Option<usize>, position: f64) {
    let Some((index, line)) = active.and_then(|i| r.lines.get(i).map(|line| (i, line))) else {
        if r.sung.take().is_some() {
            ui.set_lyrics_words(ModelRc::default());
        }
        return;
    };
    if let Some((shown, words, model)) = &r.sung {
        if *shown == index {
            for (row, word) in words.iter().enumerate() {
                let phase = word.phase(position);
                if let Some(mut data) = model.row_data(row).filter(|data| data.phase != phase) {
                    data.phase = phase;
                    model.set_row_data(row, data);
                }
            }
            return;
        }
    }
    let words = words(line);
    let model = Rc::new(VecModel::from(
        words
            .iter()
            .map(|word| LyricWord {
                text: word.text.clone().into(),
                start: word.start as f32,
                end: word.end as f32,
                phase: word.phase(position),
                emphasis: word.emphasis,
                spaced: word.spaced,
            })
            .collect::<Vec<_>>(),
    ));
    ui.set_lyrics_words(model.clone().into());
    r.sung = Some((index, words, model));
}

fn clear(ui: &AppWindow) {
    tide_music::lyrics_effects::release_ui(ui);
}

pub fn install(state: &Rc<RefCell<State>>, ui: &AppWindow) -> Lyrics {
    tide_music::lyrics_effects::install(ui);
    let runtime = Rc::new(RefCell::new(Runtime::default()));
    {
        let runtime = runtime.clone();
        let weak = ui.as_weak();
        ui.on_lyrics_visibility_changed(move |visible| {
            if !visible {
                runtime.borrow_mut().release_view();
                if let Some(ui) = weak.upgrade() {
                    clear(&ui);
                }
            }
        });
    }
    {
        let runtime = runtime.clone();
        let weak = ui.as_weak();
        ui.on_reload_lyrics(move || {
            let mut r = runtime.borrow_mut();
            if r.worker.is_none() {
                r.attempted = false;
                r.lines = Vec::new();
                r.sung = None;
                // `clear` drops the page's backdrop; publish it again.
                r.backdrop.clear();
                if let Some(ui) = weak.upgrade() {
                    clear(&ui);
                }
            }
        });
    }
    {
        let state = state.clone();
        let runtime = runtime.clone();
        let weak = ui.as_weak();
        ui.on_seek_lyric(move |index| {
            let Some(ui) = weak.upgrade() else {
                return;
            };
            let s = state.borrow();
            let r = runtime.borrow();
            let Some(key) = &r.key else {
                return;
            };
            if !s.active_playback
                || !local_controls_allowed(&s)
                || key.generation != s.generation
                || s.saved_connection.as_ref() != Some(&key.connection)
                || current_video_id(&s).as_deref() != Some(key.video.as_str())
            {
                return;
            }
            let time = usize::try_from(index)
                .ok()
                .and_then(|i| r.lines.get(i))
                .and_then(|l| l.start_ms);
            drop(r);
            drop(s);
            if let Some(time) = time {
                ui.invoke_seek(time as f32 / 1000.0);
            }
        });
    }
    let timer = slint::Timer::default();
    {
        let state = state.clone();
        let runtime = runtime.clone();
        let weak = ui.as_weak();
        timer.start(
            slint::TimerMode::Repeated,
            Duration::from_millis(TICK_MS),
            move || {
                let Some(ui) = weak.upgrade() else {
                    return;
                };
                let wanted = ui.get_lyrics_wanted();
                if !wanted {
                    // Fast exit when lyrics & Now Playing are both closed: avoid
                    // borrowing State, parsing URLs, or allocating unless cleanup is needed.
                    let mut r = runtime.borrow_mut();
                    if r.key.is_some() {
                        r.release_view();
                        clear(&ui);
                    }
                    if r.worker.as_ref().is_some_and(|w| w.handle.is_finished()) {
                        let work = r.worker.take().unwrap();
                        let _ = work.handle.join();
                    }
                    return;
                }
                let s = state.borrow();
                let active_key_parts = if ui.window().is_visible() && s.active_playback {
                    let video = s
                        .settings
                        .queue
                        .current
                        .and_then(|i| s.settings.queue.tracks.get(i))
                        .and_then(|t| artists::video_id_cow(&t.source));
                    video.zip(s.saved_connection.as_ref())
                } else {
                    None
                };
                // Visibility can dispatch its release callback. Evaluate it
                // before borrowing the controller for this polling pass.
                let mut r = runtime.borrow_mut();
                let key_matches = match (&r.key, &active_key_parts) {
                    (None, None) => true,
                    (Some(existing), Some((video, connection))) => {
                        existing.generation == s.generation
                            && existing.video == video.as_ref()
                            && &existing.connection == *connection
                    }
                    _ => false,
                };
                if !key_matches {
                    let next_key = active_key_parts.map(|(video, connection)| Key {
                        generation: s.generation,
                        video: video.into_owned(),
                        connection: connection.clone(),
                    });
                    // Cancellation is nonblocking. Keep at most this one worker
                    // until it exits; its stale/cancelled result is rejected.
                    r.release_view();
                    r.key = next_key;
                    clear(&ui);
                    ui.set_lyrics_status(
                        if r.key.is_some() {
                            "Loading lyrics…"
                        } else {
                            "Play a YouTube Music song to see its lyrics."
                        }
                        .into(),
                    );
                }
                // Only build and publish the blurred backdrop when LyricsPage is
                // actually presented; Now Playing renders its own gradient and
                // never displays lyrics-backdrop.
                if r.key.is_some() && ui.get_lyrics_presented() {
                    if let Some(image) = r.backdrop.update_if_changed(ui.get_track_artwork()) {
                        ui.set_lyrics_backdrop(image);
                    }
                    if !ui.get_lyrics_effects_active() {
                        ui.set_lyrics_effects_active(true);
                    }
                }
                let key = r.key.clone();
                if r.worker.as_ref().is_some_and(|w| w.handle.is_finished()) {
                    let work = r.worker.take().unwrap();
                    let _ = work.handle.join();
                    let reply = work.receiver.try_recv();
                    // Honor service cooldowns even when the user skipped the
                    // song before its read completed.
                    if let Ok(Ok(Response::Lyrics {
                        retry_after_seconds,
                        ..
                    })) = &reply
                    {
                        if *retry_after_seconds > 0 {
                            r.external_after = Some(
                                Instant::now()
                                    + Duration::from_secs(u64::from(
                                        (*retry_after_seconds).min(86400),
                                    )),
                            );
                        }
                    }
                    if r.accepts(&work.key, work.cancel.load(Ordering::Acquire)) {
                        r.attempted = true;
                        match reply {
                            Ok(Ok(Response::Lyrics {
                                lines,
                                synced,
                                source,
                                ..
                            })) if valid(&lines, synced, &source) => {
                                ui.set_lyrics_synced(synced);
                                ui.set_lyrics_source(source.into());
                                ui.set_lyrics_status(
                                    if lines.is_empty() {
                                        "Lyrics aren’t available for this song."
                                    } else if lines.iter().any(|line| !line.words.is_empty()) {
                                        "Karaoke lyrics"
                                    } else if synced {
                                        "Synced lyrics"
                                    } else {
                                        "Lyrics · timing unavailable"
                                    }
                                    .into(),
                                );
                                ui.set_lyrics_lines(ModelRc::new(VecModel::from(
                                    lines
                                        .iter()
                                        .enumerate()
                                        .map(|(index, l)| LyricRow {
                                            text: l.text.clone().into(),
                                            word_timed: !l.words.is_empty(),
                                            break_before: break_before(&lines, index).is_some(),
                                        })
                                        .collect::<Vec<_>>(),
                                )));
                                r.lines = lines;
                            }
                            _ => ui.set_lyrics_status("Couldn’t load lyrics. Try again.".into()),
                        }
                    }
                }
                if key.is_none() && ui.get_lyrics_open() {
                    let message = if s.active_playback && current_video_id(&s).is_some() {
                        "Connect your YouTube Music account to load lyrics."
                    } else {
                        "Play a YouTube Music song to see its lyrics."
                    };
                    if ui.get_lyrics_status().as_str() != message {
                        ui.set_lyrics_status(message.into());
                    }
                }
                if let Some(key) = key {
                    if !r.attempted && r.worker.is_none() {
                        r.attempted = true;
                        ui.set_lyrics_status("Loading lyrics…".into());
                        if let Some(provider) = s.provider.clone() {
                            let (tx, receiver) = mpsc::sync_channel(1);
                            let cancel = Arc::new(AtomicBool::new(false));
                            let flag = cancel.clone();
                            let video_id = key.video.clone();
                            let allow_external =
                                r.external_after.is_none_or(|until| Instant::now() >= until);
                            match std::thread::Builder::new()
                                .name("tide-lyrics".into())
                                .spawn(move || {
                                    let _ = tx.try_send(provider.execute(
                                        tide_provider::Request::Lyrics {
                                            video_id,
                                            allow_external,
                                        },
                                        flag,
                                    ));
                                }) {
                                Ok(handle) => {
                                    r.worker = Some(Work {
                                        key: key.clone(),
                                        cancel,
                                        handle,
                                        receiver,
                                    })
                                }
                                Err(_) => {
                                    ui.set_lyrics_status("Couldn’t load lyrics. Try again.".into())
                                }
                            }
                        } else {
                            ui.set_lyrics_status(
                                "Connect your YouTube Music account to load lyrics.".into(),
                            );
                        }
                    }
                    let (position, running) = s
                        .engine
                        .as_ref()
                        .map(|e| e.snapshot())
                        .filter(|p| p.generation == key.generation && !p.loading)
                        .map_or((f64::NAN, false), |p| {
                            let running = !p.paused && !p.buffering && !p.ended;
                            let now = Instant::now();
                            let at = r.clock.read(p.generation, p.position, running, now);
                            (at, running)
                        });
                    let ahead = if running {
                        TICK_MS as f64 / 1000.0
                    } else {
                        0.0
                    };
                    let (active, gap, begins) = match stage(&r.lines, position + ahead) {
                        Stage::Nothing => (-1, -1, 0),
                        Stage::Line(index) => (index as i32, -1, 0),
                        Stage::Gap(next, begins) => (-1, next as i32, begins),
                    };
                    // Only the lyrics page draws separate words.
                    let sung = usize::try_from(active)
                        .ok()
                        .filter(|_| ui.get_lyrics_presented());
                    show_words(&mut r, &ui, sung, position);
                    if position.is_finite() {
                        ui.set_lyrics_position((position * 1000.0) as f32);
                    }
                    if let Some(ends) = usize::try_from(gap)
                        .ok()
                        .and_then(|next| r.lines.get(next))
                        .and_then(|line| line.start_ms)
                    {
                        ui.set_lyrics_gap_start(begins as f32);
                        ui.set_lyrics_gap_end(ends as f32);
                    }
                    if ui.get_lyrics_gap_next() != gap {
                        ui.set_lyrics_gap_next(gap);
                    }
                    if ui.get_lyrics_active() != active {
                        ui.set_lyrics_active(active);
                    }
                }
            },
        );
    }
    Lyrics { timer, runtime }
}

/// Read-only maintainer probe: counts only, never lyrics or account material.
pub fn probe(video: String) -> Result<(), String> {
    if video.len() != 11
        || !video
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || b == b'_' || b == b'-')
    {
        return Err("Expected a YouTube video ID".into());
    }
    match tide_provider::Provider::new()?.execute(
        tide_provider::Request::Lyrics {
            video_id: video,
            allow_external: true,
        },
        Arc::new(AtomicBool::new(false)),
    )? {
        Response::Lyrics {
            lines,
            synced,
            source,
            ..
        } if valid(&lines, synced, &source) => {
            println!("PASS lyrics read: {} lines, synced={}", lines.len(), synced);
            Ok(())
        }
        _ => Err("Lyrics could not be read".into()),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    fn line(time: Option<u64>, text: &str) -> LyricLine {
        LyricLine {
            text: text.into(),
            start_ms: time,
            end_ms: None,
            words: Vec::new(),
        }
    }
    #[test]
    fn leaving_releases_lyrics_capacity_and_cancels_inflight_work() {
        let flag = Arc::new(AtomicBool::new(false));
        let worker_flag = flag.clone();
        let (tx, receiver) = mpsc::channel();
        let handle = std::thread::spawn(move || {
            while !worker_flag.load(Ordering::Acquire) {
                std::thread::yield_now();
            }
            let _ = tx.send(Err("cancelled".into()));
        });
        let key = Key {
            generation: 1,
            video: "fixture0001".into(),
            connection: SavedConnection {
                revision: None,
                account_index: 0,
                page_id: None,
            },
        };
        let mut r = Runtime {
            key: Some(key.clone()),
            lines: vec![line(Some(0), &"x".repeat(400)); 1000],
            worker: Some(Work {
                key: key.clone(),
                cancel: flag.clone(),
                handle,
                receiver,
            }),
            ..Default::default()
        };
        r.backdrop
            .update(slint::Image::from_rgba8(slint::SharedPixelBuffer::new(
                96, 96,
            )));
        assert!(r.backdrop.allocated_bytes() > 0);
        r.release_view();
        assert!(flag.load(Ordering::Acquire));
        assert_eq!(r.lines.capacity(), 0);
        assert_eq!(r.backdrop.allocated_bytes(), 0);
        assert!(!r.accepts(&key, false));
        // The UI thread does not wait for a helper. Teardown can join later.
        r.worker.take().unwrap().handle.join().unwrap();
    }
    #[test]
    fn stale_songs_accounts_and_cancelled_results_are_never_accepted() {
        let first = Key {
            generation: 3,
            video: "fixture0001".into(),
            connection: SavedConnection {
                revision: Some("fixture-revision".into()),
                account_index: 0,
                page_id: None,
            },
        };
        let mut r = Runtime {
            key: Some(first.clone()),
            ..Default::default()
        };
        assert!(r.accepts(&first, false));
        assert!(!r.accepts(&first, true));
        let mut next = first.clone();
        next.generation += 1;
        r.key = Some(next);
        assert!(!r.accepts(&first, false));
        let mut account = first.clone();
        account.connection.account_index = 1;
        r.key = Some(account);
        assert!(!r.accepts(&first, false));
        r.key = None;
        assert!(!r.accepts(&first, false));
    }

    #[test]
    fn follows_real_position_seeks_and_instrumental_breaks() {
        let lines = vec![
            line(Some(1000), "First"),
            line(Some(5000), ""),
            line(Some(7000), "Next"),
        ];
        assert_eq!(stage(&lines, 0.5), Stage::Gap(0, 0));
        assert_eq!(stage(&lines, 1.0), Stage::Line(0));
        assert_eq!(stage(&lines, 6.0), Stage::Gap(2, 5000));
        assert_eq!(stage(&lines, 7.0), Stage::Line(2));
        assert_eq!(stage(&lines, 2.0), Stage::Line(0));
        assert_eq!(stage(&lines, f64::NAN), Stage::Nothing);
        assert_eq!(stage(&[line(None, "Plain")], 10.0), Stage::Nothing);
        let ends = |end| LyricLine {
            end_ms: Some(end),
            ..line(Some(1000), "Finished line")
        };
        assert_eq!(stage(&[ends(1500)], 1.6), Stage::Nothing);
        // A breath keeps the line lit; a long pause is a break.
        let next = || line(Some(4000), "Next");
        assert_eq!(stage(&[ends(3500), next()], 3.7), Stage::Line(0));
        assert_eq!(stage(&[ends(1500), next()], 2.75), Stage::Gap(1, 1500));
        assert_eq!(break_before(&[ends(3500), next()], 1), None);
        // Without an end or an empty line there is no telling.
        assert_eq!(break_before(&[line(Some(0), "a"), next()], 1), None);
        assert_eq!(break_before(&[next()], 0), Some(0));
    }
    #[test]
    fn the_clock_counts_between_reports_and_follows_seeks_and_pauses() {
        let start = Instant::now();
        let at = |ms| start + Duration::from_millis(ms);
        let near = |a: f64, b: f64| assert!((a - b).abs() < 1e-6, "{a} against {b}");
        let mut clock = Clock::default();
        near(clock.read(1, 10.0, true, at(0)), 10.0);
        near(clock.read(1, 10.0, true, at(200)), 10.2);
        // A slightly old report never turns the highlight back.
        near(clock.read(1, 10.15, true, at(300)), 10.3);
        near(clock.read(1, 10.15, true, at(400)), 10.4);
        near(clock.read(1, 50.0, true, at(500)), 50.0);
        near(clock.read(1, 20.0, true, at(600)), 20.0);
        near(clock.read(1, 20.0, true, at(9000)), 21.0);
        near(clock.read(1, 20.3, false, at(9100)), 20.3);
        near(clock.read(1, 20.3, true, at(9200)), 20.4);
        near(clock.read(2, 0.0, true, at(9300)), 0.0);
    }
    fn timed(text: &str, end: u64, timing: &[(u64, usize)]) -> LyricLine {
        LyricLine {
            end_ms: Some(end),
            words: timing
                .iter()
                .map(|&(start_ms, end_byte)| tide_provider::LyricWord { start_ms, end_byte })
                .collect(),
            ..line(Some(1000), text)
        }
    }
    #[test]
    fn words_take_their_time_from_syllables_and_scripts_without_spaces() {
        let times = |line: &LyricLine| -> Vec<(f64, f64)> {
            words(line).iter().map(|w| (w.start, w.end)).collect()
        };
        // "He" and "llo " are timed apart but drawn as one word.
        let sung = timed("Hello there", 4000, &[(1000, 2), (2000, 6), (3000, 11)]);
        assert_eq!(times(&sung), [(1000.0, 3000.0), (3000.0, 4000.0)]);
        // One timing can cover two words.
        let pair = timed("ab cd", 2000, &[(1000, 5)]);
        assert_eq!(times(&pair), [(1000.0, 1500.0), (1500.0, 2000.0)]);
        let phases: Vec<_> = [0.5, 1.2, 9.0].map(|at| words(&pair)[0].phase(at)).into();
        assert_eq!(phases, [0, 1, 2]);
        // A held word glows; a quick one does not.
        let paced = words(&timed("Go home", 3000, &[(1000, 3), (1200, 7)]));
        assert_eq!((paced[0].emphasis, paced[1].emphasis), (0.0, 1.0));
        let japanese = timed("君の声", 4000, &[(1000, 3), (2000, 6), (3000, 9)]);
        assert_eq!(words(&japanese).len(), 3);
        assert!(!words(&japanese)[0].spaced);
        // Too long to fit a line by itself: light the whole line instead.
        assert!(words(&timed(&"a".repeat(40), 2000, &[(1000, 40)])).is_empty());
        assert!(words(&line(Some(0), "No word timing")).is_empty());
    }
    #[test]
    fn rejects_oversized_mixed_and_unordered_timings() {
        assert!(valid(&[line(Some(0), "Hello")], true, "Source"));
        assert!(!valid(&[line(Some(9), "a"), line(Some(3), "b")], true, ""));
        assert!(!valid(&[line(None, "a")], true, ""));
        assert!(!valid(&[line(Some(0), "a")], false, ""));
        assert!(!valid(&vec![line(None, "x"); 1001], false, ""));
        assert!(!valid(&[line(Some(0), &"x".repeat(501))], true, ""));
        assert!(!valid(&[line(Some(0), "a\u{1b}b")], true, ""));
    }
}
