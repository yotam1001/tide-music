//! On-demand lyrics. One cancellable worker, one song, no disk cache.
use super::*;
use tide_music::{
    lyrics_canvas::{Line, TimedWord, BREAK_MS},
    lyrics_view::LyricsView,
};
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
    view: Option<LyricsView>,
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
        if let Some(view) = &self.view {
            view.clear();
        }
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

/// The line being sung, or the last one until the next starts. Long breaks and
/// the time before the first line have none.
fn active_line(lines: &[LyricLine], position: f64) -> i32 {
    if !position.is_finite() || position < 0.0 || lines.first().is_none_or(|l| l.start_ms.is_none())
    {
        return -1;
    }
    let now = position * 1000.0;
    let started = lines.partition_point(|l| l.start_ms.unwrap_or(u64::MAX) as f64 <= now);
    let Some(index) = lines[..started].iter().rposition(|l| !l.text.is_empty()) else {
        return -1;
    };
    let end = sung_until(lines, index);
    let next = next_start(lines, index);
    if now < end || next.is_some_and(|next| next - end < BREAK_MS) {
        index as i32
    } else {
        -1
    }
}
fn next_start(lines: &[LyricLine], index: usize) -> Option<f64> {
    lines[index + 1..]
        .iter()
        .find(|line| !line.text.is_empty())
        .and_then(|line| line.start_ms)
        .map(|start| start as f64)
}
/// When a line stops, in milliseconds: its own end, the empty line that marks a
/// break, or the next line.
fn sung_until(lines: &[LyricLine], index: usize) -> f64 {
    let line = &lines[index];
    let marked = lines.get(index + 1).and_then(|next| next.start_ms);
    line.end_ms.or(marked).map_or_else(
        || line.start_ms.unwrap_or(0) as f64 + 5000.0,
        |ms| ms as f64,
    )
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

/// A timed piece may be a word, part of one, or several. Cut them at spaces,
/// sharing out the time by length, and note which ones belong together.
fn timed_words(line: &LyricLine) -> Vec<TimedWord> {
    // Chinese, Japanese and similar text has no spaces, and wraps anywhere.
    let wide = |c: char| c >= '\u{2e80}';
    let mut words: Vec<TimedWord> = Vec::new();
    for (piece, begins, ends) in pieces(line) {
        if let (Some(last), Some(first)) = (words.last_mut(), piece.chars().next()) {
            last.joined &= !first.is_whitespace() && !last.text.ends_with(wide) && !wide(first);
        }
        let parts: Vec<&str> = piece.split_whitespace().collect();
        let total = parts.iter().map(|part| part.chars().count()).sum::<usize>() as f64;
        let mut at = 0.0;
        for (i, part) in parts.iter().enumerate() {
            let length = part.chars().count() as f64;
            let time = |share: f64| begins + (ends - begins).max(0.0) * share / total;
            words.push(TimedWord {
                text: (*part).to_owned(),
                start: time(at),
                end: time(at + length),
                joined: i + 1 == parts.len() && !piece.ends_with(char::is_whitespace),
            });
            at += length;
        }
    }
    if let Some(last) = words.last_mut() {
        last.joined = false;
    }
    words
}
fn canvas_lines(lines: &[LyricLine], synced: bool) -> Vec<Line> {
    (0..lines.len())
        .map(|index| Line {
            text: lines[index].text.clone(),
            start: lines[index].start_ms.unwrap_or(0) as f64,
            end: if synced {
                sung_until(lines, index)
            } else {
                0.0
            },
            words: timed_words(&lines[index]),
        })
        .collect()
}

fn clear(ui: &AppWindow) {
    tide_music::lyrics_effects::release_ui(ui);
}

pub fn install(state: &Rc<RefCell<State>>, ui: &AppWindow) -> Lyrics {
    tide_music::lyrics_effects::install(ui);
    let runtime = Rc::new(RefCell::new(Runtime {
        view: Some(LyricsView::install(ui)),
        ..Runtime::default()
    }));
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
                if let Some(view) = &r.view {
                    view.clear();
                }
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
            Duration::from_millis(100),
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
                                        .map(|l| LyricRow {
                                            text: l.text.clone().into(),
                                            word_timed: !l.words.is_empty(),
                                        })
                                        .collect::<Vec<_>>(),
                                )));
                                if let Some(view) = &r.view {
                                    view.set_lines(canvas_lines(&lines, synced), synced);
                                }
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
                    let active = active_line(&r.lines, position);
                    if let Some(view) = r.view.as_ref().filter(|_| position.is_finite()) {
                        if ui.get_lyrics_presented() {
                            view.set_position(position * 1000.0, running);
                        }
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
        assert_eq!(active_line(&lines, 0.5), -1);
        assert_eq!(active_line(&lines, 1.0), 0);
        assert_eq!(active_line(&lines, 6.0), 0, "A breath is not a break");
        assert_eq!(active_line(&lines, 7.0), 2);
        assert_eq!(active_line(&lines, f64::NAN), -1);
        assert_eq!(active_line(&[line(None, "Plain")], 10.0), -1);
        let ended = LyricLine {
            end_ms: Some(1500),
            ..line(Some(1000), "Finished line")
        };
        assert_eq!(active_line(&[ended.clone()], 1.6), -1);
        assert_eq!(active_line(&[ended, line(Some(9000), "Next")], 1.6), -1);
        // The canvas gets an end for every line.
        let ends: Vec<_> = canvas_lines(&lines, true).iter().map(|l| l.end).collect();
        assert_eq!(ends, [5000.0, 7000.0, 12000.0]);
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
    fn timings_are_cut_into_words_and_joined_syllables() {
        let cut = |line: &LyricLine| -> Vec<(String, f64, f64, bool)> {
            timed_words(line)
                .into_iter()
                .map(|w| (w.text, w.start, w.end, w.joined))
                .collect()
        };
        let word = |text: &str, start, end, joined| (text.to_owned(), start, end, joined);
        // "He" and "llo " are two syllables of one word.
        assert_eq!(
            cut(&timed(
                "Hello there",
                4000,
                &[(1000, 2), (2000, 6), (3000, 11)]
            )),
            [
                word("He", 1000.0, 2000.0, true),
                word("llo", 2000.0, 3000.0, false),
                word("there", 3000.0, 4000.0, false),
            ]
        );
        // One timing can cover two words, and a space can start a piece.
        assert_eq!(
            cut(&timed("ab cd ef", 3000, &[(1000, 5), (2000, 8)])),
            [
                word("ab", 1000.0, 1500.0, false),
                word("cd", 1500.0, 2000.0, false),
                word("ef", 2000.0, 3000.0, false),
            ]
        );
        let japanese = timed("君の声", 4000, &[(1000, 3), (2000, 6), (3000, 9)]);
        assert!(timed_words(&japanese).iter().all(|word| !word.joined));
        assert!(timed_words(&line(Some(0), "No word timing")).is_empty());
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
