//! Opt-in muted integration check; never serialize private track metadata.
use super::*;

pub(super) fn start(
    state: Rc<RefCell<State>>,
    ui: &AppWindow,
    seconds: u64,
    local_source: Option<String>,
) -> (slint::Timer, Rc<RefCell<bool>>) {
    let timer = slint::Timer::default();
    let passed = Rc::new(RefCell::new(false));
    let result = passed.clone();
    let weak = ui.as_weak();
    let started = Instant::now();
    let mut playback_started = None::<Instant>;
    let mut previous = tide_core::PlaybackSnapshot::default();
    let mut last_progress = Instant::now();
    let mut natural_transitions = 0;
    let mut recommendations_seen = false;
    let mut radio_refills = 0;
    let mut pause_at = None::<Instant>;
    let mut pause_done = false;
    let mut pause_observed = false;
    let mut skip_done = false;
    let mut skip_generation = None;
    let mut seek_done = false;
    let mut stopped_during_crossfade = false;
    let mut last_minute = 0;
    let mut last_cookie_updates = 0;
    let mut last_cookie_updates_not_applied = 0;
    let mut requested_generation = 0;
    let mut pending_audio_start = None::<(u64, Instant)>;
    let mut audio_starts = 0_u64;
    let mut longest_audio_start = Duration::ZERO;
    let local = local_source.is_some();
    timer.start(slint::TimerMode::Repeated, Duration::from_millis(250), move || {
        let Some(u) = weak.upgrade() else { return; };
        let mut s = state.borrow_mut();
        let fail = |message: &str| {
            eprintln!("Listening verification failed: {message}");
            let _ = slint::quit_event_loop();
        };
        if playback_started.is_none() {
            if local || (s.account_verified && s.library_worker.is_none()) {
                let source = local_source.clone().unwrap_or_else(|| "https://www.youtube.com/watch?v=K4DyBUG242c".into());
                if local {
                    s.settings.autoplay = false;
                    s.settings.repeat = true;
                    for index in 0..3 {
                        s.settings.queue.tracks.push(Track {
                            artists: Vec::new(),
                            title: format!("Local verification {}", index + 1),
                            artist: String::new(), album: String::new(), source: source.clone(),
                            duration_seconds: None, artwork_url: None, recommended: false,
                        });
                    }
                    s.settings.queue.current = Some(0);
                }
                let requested_at = Instant::now();
                if !(if local { play(&mut s, &u) } else { add(&mut s, &u, source) }) {
                    fail("could not start muted source"); return;
                }
                requested_generation = s.generation;
                pending_audio_start = Some((requested_generation, requested_at));
                playback_started = Some(Instant::now());
                last_progress = Instant::now();
            } else if started.elapsed() > Duration::from_secs(90) {
                fail("account verification did not finish");
            }
            return;
        }
        let Some(engine) = s.engine.as_ref() else { fail("engine unavailable"); return; };
        let p = engine.snapshot();
        if local && !stopped_during_crossfade && s.crossfade.primary_gain_db() < -1.0 {
            drop(s);
            u.invoke_media_command(5, 0.0);
            let stopped = state.borrow();
            if stopped.active_playback || stopped.crossfade.primary_gain_db() != 0.0 {
                fail("Stop left a crossfade active"); return;
            }
            drop(stopped);
            stopped_during_crossfade = true;
            u.invoke_toggle_pause();
            skip_generation = Some(state.borrow().generation);
            previous = p;
            println!("Listening check: stopped during crossfade and restarted playback");
            return;
        }
        // Measure the request-to-decoded-progress delay, including extraction
        // and loading. A generation change alone does not prove audio started.
        // Sampling introduces up to one timer interval of uncertainty.
        if s.generation != requested_generation {
            requested_generation = s.generation;
            pending_audio_start = Some((requested_generation, Instant::now()));
        }
        if let Some((generation, requested_at)) = pending_audio_start {
            if p.generation == generation && !p.loading && !p.paused && p.position > 0.05 {
                let delay = requested_at.elapsed();
                audio_starts += 1;
                longest_audio_start = longest_audio_start.max(delay);
                println!("Listening check: decoded audio start {audio_starts}, request delay {} ms (250 ms sampling)", delay.as_millis());
                pending_audio_start = None;
            }
        }
        if s.cookie_updates_applied != last_cookie_updates {
            last_cookie_updates = s.cookie_updates_applied;
            println!("Listening check: persisted native session update {last_cookie_updates}");
        }
        if s.cookie_updates_not_applied != last_cookie_updates_not_applied {
            last_cookie_updates_not_applied = s.cookie_updates_not_applied;
            // This includes stale/conflicting snapshots and changes that are
            // already stored. It is not proof of lost credentials by itself.
            println!("Listening check: native session updates not applied {last_cookie_updates_not_applied} (stale, invalid or already stored)");
        }
        if p.volume != 0.0 {
            eprintln!("Listening check: volume={}, requested={}, generation={}, loading={}",
                      p.volume, u.get_volume(), p.generation, p.loading);
            fail("probe must remain muted"); return;
        }
        if p.error.is_some() {
            eprintln!("Listening check: terminal error; generation={}, account_verified={}, account_error={}, loading={}", p.generation, s.account_verified, s.account_error, p.loading);
            fail("terminal playback error"); return;
        }
        if !local && (s.account_error || !s.account_verified) { fail("account access failed"); return; }
        if !recommendations_seen {
            recommendations_seen = s.settings.queue.tracks.iter().any(|t| t.recommended);
        }
        if !local {
            // Exercise fresh recommendation handoffs repeatedly instead of
            // letting one initial 25-track batch mask an exhausted-queue bug.
            let keep = s.settings.queue.current.map_or(0, |index| index + 3);
            if keep > 0 && s.settings.queue.tracks.len() > keep {
                s.settings.queue.tracks.truncate(keep);
                radio_refills += 1;
                println!("Listening check: recommendation refill {radio_refills}");
            }
        }
        if p.generation != previous.generation {
            if previous.generation > 0 && skip_generation != Some(p.generation)
                && previous.duration > 0.0 && previous.duration - previous.position <= 3.0 {
                natural_transitions += 1;
                println!("Listening check: natural transition {natural_transitions}");
                // A crossfade hands over a song that is already playing.
                if p.position >= 1.0 {
                    println!("Listening check: crossfade handoff, next song already at {:.1}s", p.position);
                }
            }
            last_progress = Instant::now();
        }
        if (p.position - previous.position).abs() > 0.01 || p.paused {
            last_progress = Instant::now();
        }
        if last_progress.elapsed() > Duration::from_secs(100) {
            fail("no decoded progress within recovery bound"); return;
        }
        let elapsed = playback_started.unwrap().elapsed();
        if pause_at.is_some() && p.paused {
            pause_observed = true;
        }
        if pause_done && pause_at.is_none() && elapsed > Duration::from_secs(55) && p.paused && !p.loading && !p.ended {
            fail("playback remained paused after resume"); return;
        }
        if !pause_done && elapsed > Duration::from_secs(45) && !p.loading && p.position > 2.0 {
            send(&mut s, &u, PlaybackCommand::SetPaused(true));
            pause_done = true;
            pause_at = Some(Instant::now());
        } else if pause_at.is_some_and(|at| at.elapsed() > Duration::from_secs(3)) {
            if !pause_observed { fail("pause was not acknowledged"); return; }
            send(&mut s, &u, PlaybackCommand::SetPaused(false));
            pause_at = None;
        } else if !skip_done && elapsed > Duration::from_secs(90) && !p.loading {
            skip_done = true;
            skip_generation = Some(s.generation + 1);
            previous = p;
            drop(s);
            let requested_at = Instant::now();
            u.invoke_next_track();
            requested_generation = state.borrow().generation;
            pending_audio_start = Some((requested_generation, requested_at));
            return;
        } else if !seek_done && elapsed > Duration::from_secs(120) && !p.loading && p.position > 5.0 {
            seek_done = true;
            send(&mut s, &u, PlaybackCommand::Seek(p.position - 3.0));
        }
        if !s.active_playback && !s.radio_resume_when_ready {
            fail("playback stopped without pending continuation"); return;
        }
        let minute = elapsed.as_secs() / 60;
        if minute > last_minute {
            last_minute = minute;
            println!("Listening check: {minute} minutes, {natural_transitions} natural transitions; decoded progress monitored");
        }
        if elapsed.as_secs() >= seconds {
            if natural_transitions >= (if local { 10 } else { (seconds / 240).clamp(2, 6) })
                && (local || (recommendations_seen && radio_refills >= 3))
                && pause_observed && skip_done && seek_done {
                *result.borrow_mut() = true;
                println!("Listening check: {audio_starts} decoded audio starts; longest sampled request delay {} ms", longest_audio_start.as_millis());
                println!("PASS listening check: {seconds}s, {natural_transitions} natural transitions, {}, pause/resume, skip and seek", if local { "local queue" } else { "radio" });
                let _ = slint::quit_event_loop();
            } else { fail("insufficient transition or control coverage"); }
        }
        previous = p;
    });
    (timer, passed)
}
