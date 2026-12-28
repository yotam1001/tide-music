//! Runs the main reply poll as soon as a worker has something for it, instead
//! of up to 250 ms later. The poll's own timer keeps running and remains the
//! safety net: a wake that is refused or skipped only costs that wait.
use std::{
    cell::{Cell, RefCell},
    rc::{Rc, Weak},
    sync::atomic::{AtomicBool, Ordering},
    time::{Duration, Instant},
};

/// Covers finish in bursts and every pass redraws the page they are on, so
/// they wait this long after the previous pass and share the next one.
const COVER_GAP: Duration = Duration::from_millis(100);

/// At most one wake of each kind is queued on the event loop.
static REPLY_QUEUED: AtomicBool = AtomicBool::new(false);
static COVER_QUEUED: AtomicBool = AtomicBool::new(false);

type Poll = Rc<dyn Fn()>;
thread_local! {
    // Weak: the timer owns the poll, so a late wake finds nothing to run.
    static POLL: RefCell<Option<Weak<dyn Fn()>>> = const { RefCell::new(None) };
    static LAST_PASS: Cell<Option<Instant>> = const { Cell::new(None) };
}

/// Wrap the poll for its timer and let workers wake it too. A wake never runs
/// while `state` is borrowed or the poll is already running.
pub fn install<T: 'static>(
    state: &Rc<RefCell<T>>,
    poll: impl FnMut() + 'static,
) -> impl FnMut() + 'static {
    let poll = RefCell::new(poll);
    let pass: Poll = Rc::new(move || {
        if let Ok(mut poll) = poll.try_borrow_mut() {
            LAST_PASS.set(Some(Instant::now()));
            poll();
        }
    });
    let woken: Poll = {
        let pass = pass.clone();
        let state = state.clone();
        Rc::new(move || {
            if state.try_borrow_mut().is_ok() {
                pass();
            }
        })
    };
    POLL.set(Some(Rc::downgrade(&woken)));
    move || {
        // Owned here, so it goes away with the timer.
        let _ = &woken;
        pass();
    }
}

/// A worker sent its reply. Call after sending, from any thread.
pub fn reply() {
    if !REPLY_QUEUED.swap(true, Ordering::AcqRel)
        && slint::invoke_from_event_loop(|| run(&REPLY_QUEUED)).is_err()
    {
        REPLY_QUEUED.store(false, Ordering::Release);
    }
}

/// A cover finished downloading. Call after sending, from any thread.
pub fn cover() {
    if !COVER_QUEUED.swap(true, Ordering::AcqRel)
        && slint::invoke_from_event_loop(|| {
            let waited = LAST_PASS
                .get()
                .map_or(COVER_GAP, |last| last.elapsed().min(COVER_GAP));
            if waited == COVER_GAP {
                run(&COVER_QUEUED);
            } else {
                slint::Timer::single_shot(COVER_GAP - waited, || run(&COVER_QUEUED));
            }
        })
        .is_err()
    {
        COVER_QUEUED.store(false, Ordering::Release);
    }
}

fn run(queued: &AtomicBool) {
    // Cleared first: a reply sent during the pass asks for another one.
    queued.store(false, Ordering::Release);
    if let Some(poll) = POLL.with_borrow(|poll| poll.as_ref().and_then(Weak::upgrade)) {
        poll();
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use slint::platform::{
        set_platform, update_timers_and_animations, EventLoopProxy, Platform, PlatformError,
        WindowAdapter,
    };
    use std::sync::{Arc, Mutex};

    type Event = Box<dyn FnOnce() + Send>;
    #[derive(Clone, Default)]
    struct Queue(Arc<Mutex<Vec<Event>>>);
    impl Queue {
        /// Run what is queued, as the event loop would, and count it.
        fn run(&self) -> usize {
            let events = std::mem::take(&mut *self.0.lock().unwrap());
            let count = events.len();
            events.into_iter().for_each(|event| event());
            count
        }
    }
    impl EventLoopProxy for Queue {
        fn quit_event_loop(&self) -> Result<(), slint::EventLoopError> {
            Ok(())
        }
        fn invoke_from_event_loop(&self, event: Event) -> Result<(), slint::EventLoopError> {
            self.0.lock().unwrap().push(event);
            Ok(())
        }
    }
    struct Loop(Queue, Rc<Cell<Duration>>);
    impl Platform for Loop {
        fn create_window_adapter(&self) -> Result<Rc<dyn WindowAdapter>, PlatformError> {
            Err(PlatformError::NoPlatform)
        }
        fn new_event_loop_proxy(&self) -> Option<Box<dyn EventLoopProxy>> {
            Some(Box::new(self.0.clone()))
        }
        fn duration_since_start(&self) -> Duration {
            self.1.get()
        }
    }

    // One test: the wakes are per process, so separate ones would interfere.
    #[test]
    fn wakes_are_single_bounded_and_never_overlap_a_borrow_or_another_pass() {
        // Before there is an event loop a wake is refused, and does not stick.
        reply();
        cover();
        let events = Queue::default();
        let clock = Rc::new(Cell::new(Duration::ZERO));
        set_platform(Box::new(Loop(events.clone(), clock.clone()))).unwrap();
        // Nothing to run yet.
        reply();
        assert_eq!(events.run(), 1);

        let state = Rc::new(RefCell::new(0));
        let again = Rc::new(Cell::new(false));
        let mut tick = {
            let (counted, again) = (state.clone(), again.clone());
            install(&state, move || {
                *counted.borrow_mut() += 1;
                if again.take() {
                    reply();
                }
            })
        };
        let passes = || *state.borrow();

        // Many replies from workers share one pass.
        std::thread::spawn(|| (0..50).for_each(|_| reply()))
            .join()
            .unwrap();
        assert_eq!((events.run(), passes()), (1, 1));
        // A reply that arrives during a pass gets the next one.
        again.set(true);
        reply();
        assert_eq!((events.run(), passes()), (1, 2));
        assert_eq!((events.run(), passes()), (1, 3));

        // A wake inside a borrow does nothing; the timer still runs the poll.
        reply();
        {
            let _borrowed = state.borrow_mut();
            assert_eq!(events.run(), 1);
        }
        assert_eq!(passes(), 3);
        tick();
        assert_eq!(passes(), 4);

        // A burst of covers waits for the gap, then shares one pass.
        (0..50).for_each(|_| cover());
        assert_eq!((events.run(), passes()), (1, 4));
        cover();
        assert_eq!(events.run(), 0);
        // A reply does not wait for covers.
        reply();
        assert_eq!((events.run(), passes()), (1, 5));
        clock.set(COVER_GAP * 2);
        update_timers_and_animations();
        assert_eq!(passes(), 6);

        // After the timer is gone a late wake finds nothing.
        drop(tick);
        reply();
        assert_eq!((events.run(), passes()), (1, 6));
    }
}
