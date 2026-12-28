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

fn active_line(lines: &[LyricLine], position: f64) -> i32 {
    if !position.is_finite() || position < 0.0 || lines.first().is_none_or(|l| l.start_ms.is_none())
    {
        return -1;
    }
    let end = lines.partition_point(|l| l.start_ms.unwrap_or(u64::MAX) as f64 <= position * 1000.0);
    end.checked_sub(1)
        .filter(|&i| {
            !lines[i].text.is_empty()
                && lines[i]
                    .end_ms
                    .is_none_or(|end| position * 1000.0 < end as f64)
        })
        .map_or(-1, |i| i as i32)
}

/// The karaoke fill at `position`: text sung before the current word, text
/// through the end of the current word, and progress through that word
/// (0–1), so the highlight glides across a word instead of jumping.
fn karaoke(line: &LyricLine, position: f64) -> (&str, &str, f32) {
    let now = position * 1000.0;
    let count = line
        .words
        .partition_point(|word| word.start_ms as f64 <= now);
    let Some(index) = count.checked_sub(1) else {
        return ("", "", 0.0);
    };
    let start = if index == 0 {
        0
    } else {
        line.words[index - 1].end_byte
    };
    let (Some(before), Some(through)) = (
        line.text.get(..start),
        line.text.get(..line.words[index].end_byte),
    ) else {
        return ("", "", 0.0);
    };
    let begins = line.words[index].start_ms as f64;
    let ends = line
        .words
        .get(index + 1)
        .map(|word| word.start_ms)
        .or(line.end_ms)
        .map_or(begins + 600.0, |ms| ms as f64);
    let progress = if ends > begins {
        ((now - begins) / (ends - begins)).clamp(0.0, 1.0)
    } else {
        1.0
    };
    (before, through, progress as f32)
}

/// During an instrumental gap of synced lyrics, the line that comes next.
fn upcoming_line(lines: &[LyricLine], position: f64) -> i32 {
    if !position.is_finite() || position < 0.0 || lines.first().is_none_or(|l| l.start_ms.is_none())
    {
        return -1;
    }
    let now_ms = position * 1000.0;
    let start = lines.partition_point(|line| line.start_ms.unwrap_or(0) as f64 <= now_ms);
    lines[start..]
        .iter()
        .position(|line| !line.text.is_empty() && line.start_ms.is_some())
        .map_or(-1, |offset| (start + offset) as i32)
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
                    let position = s
                        .engine
                        .as_ref()
                        .map(|e| e.snapshot())
                        .filter(|p| p.generation == key.generation && !p.loading)
                        .map_or(f64::NAN, |p| p.position);
                    let active = active_line(&r.lines, position);
                    let (before, prefix, progress) = usize::try_from(active)
                        .ok()
                        .and_then(|index| r.lines.get(index))
                        .map_or(("", "", 1.0), |line| karaoke(line, position));
                    if ui.get_lyrics_sung_before().as_str() != before {
                        ui.set_lyrics_sung_before(before.into());
                    }
                    if ui.get_lyrics_sung_prefix().as_str() != prefix {
                        ui.set_lyrics_sung_prefix(prefix.into());
                    }
                    if (ui.get_lyrics_word_progress() - progress).abs() >= 0.01 {
                        ui.set_lyrics_word_progress(progress);
                    }
                    let gap = if active < 0 {
                        upcoming_line(&r.lines, position)
                    } else {
                        -1
                    };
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
        assert_eq!(active_line(&lines, 0.0), -1);
        assert_eq!(active_line(&lines, 1.0), 0);
        assert_eq!(active_line(&lines, 6.0), -1);
        assert_eq!(active_line(&lines, 7.0), 2);
        assert_eq!(active_line(&lines, 2.0), 0);
        let ended = LyricLine {
            text: "Finished line".into(),
            start_ms: Some(1000),
            end_ms: Some(1500),
            words: Vec::new(),
        };
        assert_eq!(active_line(&[ended], 1.6), -1);
        assert_eq!(active_line(&lines, f64::NAN), -1);
        assert_eq!(active_line(&[line(None, "Plain")], 10.0), -1);
    }
    #[test]
    fn karaoke_glides_through_each_word_and_gaps_point_at_the_next_line() {
        let sung = LyricLine {
            text: "Hello there world".into(),
            start_ms: Some(1000),
            end_ms: Some(4000),
            words: vec![
                tide_provider::LyricWord {
                    start_ms: 1000,
                    end_byte: 5,
                },
                tide_provider::LyricWord {
                    start_ms: 2000,
                    end_byte: 11,
                },
                tide_provider::LyricWord {
                    start_ms: 3000,
                    end_byte: 17,
                },
            ],
        };
        assert_eq!(karaoke(&sung, 0.5), ("", "", 0.0));
        assert_eq!(karaoke(&sung, 1.5), ("", "Hello", 0.5));
        assert_eq!(karaoke(&sung, 2.25), ("Hello", "Hello there", 0.25));
        assert_eq!(
            karaoke(&sung, 3.5),
            ("Hello there", "Hello there world", 0.5)
        );
        assert_eq!(karaoke(&sung, 9.0).2, 1.0);
        let lines = vec![
            line(Some(1000), "First"),
            line(Some(5000), ""),
            line(Some(7000), "Next"),
        ];
        assert_eq!(upcoming_line(&lines, 0.0), 0);
        assert_eq!(upcoming_line(&lines, 6.0), 2);
        assert_eq!(upcoming_line(&lines, 8.0), -1);
        assert_eq!(upcoming_line(&lines, f64::NAN), -1);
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
