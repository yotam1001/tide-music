//! Bounded, memory-only song stream extraction. Never log signed stream URLs.
use std::collections::VecDeque;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

#[cfg(any(windows, unix))]
use super::cookie_updates::{CookieUpdate, CookieUpdates, MAX_COOKIE_BYTES};
use serde_json::{json, Value};
use tokio::sync::{watch, Notify};
#[cfg(any(windows, unix))]
use zeroize::Zeroizing;

const FRESH_FOR: Duration = Duration::from_secs(10 * 60);
const EXPIRY_MARGIN: Duration = Duration::from_secs(30);
const RETRY_DELAY: Duration = Duration::from_secs(20);
/// How long a song that has already played may reuse its address when clicked.
/// The clock starts when the address is found, up to a song before it plays, so
/// ten minutes can end before going back even once. Twenty cover about the last
/// three songs, of the six hours or so that YouTube signs an address for.
const REPLAY_FOR: Duration = Duration::from_secs(20 * 60);
/// Songs mpv extracted itself are kept too, so this is twice the number that
/// was enough when only prepared songs were. An entry is about 2 KB.
const RECENT_CAPACITY: usize = 12;
#[cfg(any(windows, unix))]
const RESOLVE_TIMEOUT: Duration = Duration::from_secs(45);
/// Failing for this long points at the connection, not at the song.
#[cfg(any(windows, unix))]
const SLOW_FAILURE: Duration = Duration::from_secs(5);
/// How long quitting waits for an extraction to save its cookies.
#[cfg(any(windows, unix))]
const CLOSE_GRACE: Duration = Duration::from_secs(2);
#[cfg(any(windows, unix))]
const MAX_OUTPUT_BYTES: u64 = 2 * 1024 * 1024;

#[derive(Clone, Default)]
pub(super) struct Request {
    source: Option<String>,
    token: u64,
    /// Changes when prepared streams are discarded, so a late one is too.
    epoch: u64,
}

#[derive(Clone)]
pub struct PreparedStream {
    url: String,
    options: Value,
    prepared_at: Instant,
    fresh_for: Duration,
    /// Longest reuse after it has played once; never shorter than `fresh_for`.
    replay_for: Duration,
    safe_until: Option<SystemTime>,
    /// mpv has opened this address before.
    played: bool,
}

struct State {
    source: Option<String>,
    ready: Option<PreparedStream>,
    recent: VecDeque<(String, PreparedStream)>,
    retry_after: Option<Instant>,
    /// An extraction a load is now waiting for. While it runs, requests for
    /// another upcoming song wait in `deferred`: only one resolver ever exists.
    promoted: Option<u64>,
    promoted_source: Option<String>,
    promoted_result: Option<(u64, Option<PreparedStream>)>,
    deferred: Option<Option<String>>,
    epoch: u64,
}

impl State {
    fn stash_ready(&mut self) {
        if let (Some(source), Some(stream)) = (self.source.take(), self.ready.take()) {
            self.remember(source, stream);
        }
    }

    fn remember(&mut self, source: String, stream: PreparedStream) {
        self.recent.retain(|(k, s)| k != &source && s.is_usable());
        if stream.is_usable() {
            if self.recent.len() >= RECENT_CAPACITY {
                self.recent.pop_front();
            }
            self.recent.push_back((source, stream));
        }
    }

    /// For a song that plays next by itself. An older address waits for a
    /// click instead: if it failed here, the music would pause.
    fn take_fresh(&mut self, source: &str) -> Option<PreparedStream> {
        self.take_recent(source, PreparedStream::is_fresh)
    }

    fn take_recent(
        &mut self,
        source: &str,
        accept: fn(&PreparedStream) -> bool,
    ) -> Option<PreparedStream> {
        let pos = self
            .recent
            .iter()
            .position(|(k, s)| k == source && accept(s))?;
        self.recent.remove(pos).map(|(_, stream)| stream)
    }
}

/// What a load takes from the preparation slot.
pub(super) enum Taken {
    None,
    Ready(PreparedStream),
    /// The matching extraction is still running; wait for this token.
    InFlight(u64),
}

pub(super) struct Preparation {
    state: Mutex<State>,
    token: AtomicU64,
    closed: AtomicBool,
    requests: watch::Sender<Request>,
    promoted_notify: Notify,
    failed_slowly: AtomicBool,
    /// The one resolver is running, even if nobody waits for its song anymore.
    resolving: AtomicBool,
}

impl Preparation {
    pub(super) fn new() -> (Arc<Self>, watch::Receiver<Request>) {
        let (requests, receiver) = watch::channel(Request::default());
        (
            Arc::new(Self {
                state: Mutex::new(State {
                    source: None,
                    ready: None,
                    recent: VecDeque::with_capacity(RECENT_CAPACITY),
                    retry_after: None,
                    promoted: None,
                    promoted_source: None,
                    promoted_result: None,
                    deferred: None,
                    epoch: 0,
                }),
                token: AtomicU64::new(0),
                closed: AtomicBool::new(false),
                requests,
                promoted_notify: Notify::new(),
                failed_slowly: AtomicBool::new(false),
                resolving: AtomicBool::new(false),
            }),
            receiver,
        )
    }

    pub(super) fn promoted_notified(&self) -> tokio::sync::futures::Notified<'_> {
        self.promoted_notify.notified()
    }

    pub(super) fn set(&self, source: Option<String>) {
        self.set_at(source, Instant::now());
    }

    fn set_at(&self, source: Option<String>, now: Instant) {
        let mut state = self.state.lock().unwrap_or_else(|p| p.into_inner());
        if self.closed.load(Ordering::Acquire) {
            return;
        }
        if state.promoted.is_some() {
            state.deferred = Some(source);
            return;
        }
        Self::request(&self.token, &self.requests, &mut state, source, now);
    }

    fn request(
        token: &AtomicU64,
        requests: &watch::Sender<Request>,
        state: &mut State,
        source: Option<String>,
        now: Instant,
    ) {
        let expired = state.ready.as_ref().is_some_and(|s| !s.is_fresh());
        let retry_due =
            source.is_some() && state.retry_after.is_some_and(|deadline| now >= deadline);
        if state.source == source && !expired && !retry_due {
            return;
        }
        state.stash_ready();
        if let Some(ref target) = source {
            if let Some(cached) = state.take_fresh(target) {
                state.source = source;
                state.ready = Some(cached);
                state.retry_after = None;
                let token = token.fetch_add(1, Ordering::AcqRel).wrapping_add(1);
                requests.send_replace(Request {
                    source: None,
                    token,
                    epoch: state.epoch,
                });
                return;
            }
        }
        state.source = source.clone();
        state.ready = None;
        state.retry_after = None;
        let token = token.fetch_add(1, Ordering::AcqRel).wrapping_add(1);
        requests.send_replace(Request {
            source,
            token,
            epoch: state.epoch,
        });
    }

    pub(super) fn clear(&self) {
        let mut state = self.state.lock().unwrap_or_else(|p| p.into_inner());
        if self.closed.load(Ordering::Acquire) {
            return;
        }
        // Also stops an extraction a stopped load was waiting for.
        let waiting = state.promoted.take().is_some();
        state.promoted_source = None;
        state.promoted_result = None;
        state.deferred = None;
        state.ready = None;
        state.recent.clear();
        state.epoch = state.epoch.wrapping_add(1);
        if waiting {
            state.source = Some(String::new());
        }
        Self::request(
            &self.token,
            &self.requests,
            &mut state,
            None,
            Instant::now(),
        );
        self.promoted_notify.notify_waiters();
    }

    pub(super) fn close(&self) {
        let mut state = self.state.lock().unwrap_or_else(|p| p.into_inner());
        self.closed.store(true, Ordering::Release);
        self.token.fetch_add(1, Ordering::AcqRel);
        state.source = None;
        state.ready = None;
        state.recent.clear();
        state.retry_after = None;
        state.promoted = None;
        state.promoted_source = None;
        state.promoted_result = None;
        state.deferred = None;
        self.requests.send_replace(Request::default());
        self.promoted_notify.notify_waiters();
    }

    /// Drop a stream mpv could not open, so the next load extracts a new one.
    pub(super) fn forget(&self, source: &str) {
        let mut state = self.state.lock().unwrap_or_else(|p| p.into_inner());
        state.recent.retain(|(key, _)| key != source);
    }

    /// Keep the stream a song was just loaded with. The caller has checked
    /// that no Stop, account change or newer song came in between.
    pub(super) fn keep(&self, source: String, stream: PreparedStream) {
        let mut state = self.state.lock().unwrap_or_else(|p| p.into_inner());
        if !self.closed.load(Ordering::Acquire) {
            state.remember(source, stream);
        }
    }

    /// mpv opened this song's address, so a later click may reuse it for longer.
    pub(super) fn mark_played(&self, source: &str) {
        let mut state = self.state.lock().unwrap_or_else(|p| p.into_inner());
        for (key, stream) in &mut state.recent {
            stream.played |= key == source;
        }
    }

    /// Take over the songs another engine for the same account remembers.
    pub(super) fn inherit(&self, other: &Self) {
        let mut inherited = {
            let mut state = other.state.lock().unwrap_or_else(|p| p.into_inner());
            if state.ready.is_some() {
                state.stash_ready(); // Usually the song after the crossfaded one.
            }
            std::mem::take(&mut state.recent)
        };
        let mut state = self.state.lock().unwrap_or_else(|p| p.into_inner());
        if self.closed.load(Ordering::Acquire) {
            return;
        }
        // This engine's own songs are newer, so they go last and win.
        for (source, stream) in std::mem::take(&mut state.recent) {
            inherited.retain(|(key, _)| key != &source);
            inherited.push_back((source, stream));
        }
        for (source, stream) in inherited {
            state.remember(source, stream);
        }
    }

    /// Copy a ready stream without disturbing an unrelated in-flight extraction
    /// (used to hand a prefetched stream to a crossfade standby engine).
    pub(super) fn take_cached(&self, source: &str) -> Option<PreparedStream> {
        let mut state = self.state.lock().unwrap_or_else(|p| p.into_inner());
        if self.closed.load(Ordering::Acquire) {
            return None;
        }
        if state.source.as_deref() == Some(source) && state.ready.is_some() {
            // An expired stream must free the slot, or the song would look as
            // if it were still being extracted.
            state.stash_ready();
        }
        let stream = state.take_fresh(source)?;
        // Keep it: preparing this song again would repeat the extraction, and a
        // cancelled crossfade may still need it here.
        state.remember(source.to_owned(), stream.clone());
        Some(stream)
    }

    /// Hand a load the matching prepared stream. A matching extraction that is
    /// still running is kept and promoted instead of being cancelled, so the
    /// load never starts the same extraction a second time.
    pub(super) fn take_for(&self, source: &str) -> Taken {
        let mut state = self.state.lock().unwrap_or_else(|p| p.into_inner());
        state.promoted = None;
        state.promoted_source = None;
        state.promoted_result = None;
        state.deferred = None;
        let matching = state.source.as_deref() == Some(source);
        if matching
            && state.ready.is_none()
            && state.retry_after.is_none()
            && !self.closed.load(Ordering::Acquire)
        {
            let token = self.token.load(Ordering::Acquire);
            state.promoted_source = state.source.take();
            state.promoted = Some(token);
            return Taken::InFlight(token);
        }
        // Skipping onto a ready song while the one after it is being extracted:
        // keep that work, since a second skip will want it.
        if !matching
            && state
                .source
                .as_deref()
                .is_some_and(|source| !source.is_empty())
            && state.ready.is_none()
            && state.retry_after.is_none()
            && !self.closed.load(Ordering::Acquire)
        {
            if let Some(stream) = state.take_recent(source, PreparedStream::is_usable) {
                state.remember(source.to_owned(), stream.clone());
                return Taken::Ready(stream);
            }
        }
        let ready = if matching {
            state.ready.take().filter(PreparedStream::is_fresh)
        } else {
            state.stash_ready();
            None
        };
        let result = ready.or_else(|| state.take_recent(source, PreparedStream::is_usable));
        // Going back to a song just played should not extract it again.
        if let Some(stream) = &result {
            state.remember(source.to_owned(), stream.clone());
        }
        state.source = None;
        state.ready = None;
        state.retry_after = None;
        let token = self.token.fetch_add(1, Ordering::AcqRel).wrapping_add(1);
        self.requests.send_replace(Request {
            source: None,
            token,
            epoch: state.epoch,
        });
        self.promoted_notify.notify_waiters();
        result.map_or(Taken::None, Taken::Ready)
    }

    /// Whether an extraction asked for now would start at once.
    pub(super) fn is_idle(&self) -> bool {
        !self.resolving.load(Ordering::Acquire)
    }

    /// Extract a loading song again, as if it had been clicked while that ran.
    pub(super) fn refresh(&self, source: &str) -> Option<u64> {
        let mut state = self.state.lock().unwrap_or_else(|p| p.into_inner());
        if self.closed.load(Ordering::Acquire) {
            return None;
        }
        state.stash_ready();
        state.source = None;
        state.retry_after = None;
        let token = self.token.fetch_add(1, Ordering::AcqRel).wrapping_add(1);
        state.promoted = Some(token);
        state.promoted_source = Some(source.to_owned());
        state.promoted_result = None;
        self.requests.send_replace(Request {
            source: Some(source.to_owned()),
            token,
            epoch: state.epoch,
        });
        Some(token)
    }

    /// The promoted extraction's result once it finished: `Some(None)` means
    /// it failed and the load should use the ordinary extractor.
    pub(super) fn promoted_result(&self, token: u64) -> Option<Option<PreparedStream>> {
        let mut state = self.state.lock().unwrap_or_else(|p| p.into_inner());
        if self.closed.load(Ordering::Acquire) {
            return Some(None);
        }
        match &state.promoted_result {
            Some((done, _)) if *done == token => state
                .promoted_result
                .take()
                .map(|(_, s)| s.filter(PreparedStream::is_fresh)),
            _ if state.promoted != Some(token) => Some(None),
            _ => None,
        }
    }

    /// Whether the last extraction failed as an unreachable server makes it
    /// fail. Extracting again at once would only repeat the wait.
    pub(super) fn failed_slowly(&self) -> bool {
        self.failed_slowly.load(Ordering::Acquire)
    }

    /// The waiting load was replaced: stop its extraction and run whatever
    /// upcoming-song request arrived meanwhile.
    pub(super) fn abandon(&self, token: u64) {
        let mut state = self.state.lock().unwrap_or_else(|p| p.into_inner());
        if state.promoted != Some(token) {
            return;
        }
        state.promoted = None;
        let deferred = state.deferred.take().flatten();
        if self.closed.load(Ordering::Acquire) {
            return;
        }
        state.source = Some(String::new()); // force a fresh token
        Self::request(
            &self.token,
            &self.requests,
            &mut state,
            deferred,
            Instant::now(),
        );
        self.promoted_notify.notify_waiters();
    }

    pub(super) fn is_ready(&self, source: &str) -> bool {
        let state = self.state.lock().unwrap_or_else(|p| p.into_inner());
        (state.source.as_deref() == Some(source)
            && state.ready.as_ref().is_some_and(PreparedStream::is_fresh))
            || state
                .recent
                .iter()
                .any(|(k, s)| k == source && s.is_fresh())
    }

    /// Whether the extraction requested for `source` has yet to finish.
    pub(super) fn is_running(&self, source: &str) -> bool {
        let state = self.state.lock().unwrap_or_else(|p| p.into_inner());
        state.source.as_deref() == Some(source)
            && state.ready.is_none()
            && state.retry_after.is_none()
    }

    /// Keep a stream whose extraction outlived the request for it.
    fn keep_late(&self, request: &Request, stream: PreparedStream) {
        let mut state = self.state.lock().unwrap_or_else(|p| p.into_inner());
        if let Some(source) = &request.source {
            if state.epoch == request.epoch && !self.closed.load(Ordering::Acquire) {
                state.remember(source.clone(), stream);
            }
        }
    }

    fn current(&self, token: u64) -> bool {
        !self.closed.load(Ordering::Acquire) && self.token.load(Ordering::Acquire) == token
    }

    fn complete(&self, token: u64, stream: Option<PreparedStream>, now: Instant) {
        let mut state = self.state.lock().unwrap_or_else(|p| p.into_inner());
        if !self.current(token) {
            return;
        }
        if state.promoted == Some(token) {
            state.promoted = None;
            let source = state.promoted_source.take();
            if let (Some(source), Some(stream)) = (source, &stream) {
                state.remember(source, stream.clone());
            }
            let failed = stream.is_none();
            state.promoted_result = Some((token, stream));
            let deferred = state.deferred.take();
            // After a failure the load falls back to mpv's own extractor. Keep
            // a single resolver: the app asks again once that song has loaded.
            if let Some(deferred) = deferred.filter(|_| !failed) {
                Self::request(&self.token, &self.requests, &mut state, deferred, now);
            }
            self.promoted_notify.notify_waiters();
            return;
        }
        // The timer may retry the same candidate after a bounded delay. Until
        // then it deduplicates failures just like an extraction in progress.
        state.retry_after = stream.is_none().then(|| now + RETRY_DELAY);
        state.ready = stream;
    }
}

#[cfg(test)]
impl Taken {
    fn is_some(&self) -> bool {
        matches!(self, Taken::Ready(_))
    }
    fn is_none(&self) -> bool {
        matches!(self, Taken::None)
    }
}

#[cfg(any(windows, unix))]
pub(super) async fn run(
    runtimes: super::RuntimePaths,
    preparation: Arc<Preparation>,
    requests: watch::Receiver<Request>,
    cookie_updates: Arc<CookieUpdates>,
) {
    let resolver_preparation = Arc::clone(&preparation);
    run_with_resolver(preparation, requests, move |request| {
        let resolver_preparation = Arc::clone(&resolver_preparation);
        let runtimes = runtimes.clone();
        let cookie_updates = Arc::clone(&cookie_updates);
        async move {
            tokio::task::spawn_blocking(move || {
                resolve(&runtimes, &request, &resolver_preparation, &cookie_updates)
            })
            .await
            .ok()
            .flatten()
        }
    })
    .await;
}

#[cfg(any(windows, unix, test))]
async fn run_with_resolver<F, Fut>(
    preparation: Arc<Preparation>,
    mut requests: watch::Receiver<Request>,
    mut resolver: F,
) where
    F: FnMut(Request) -> Fut,
    Fut: std::future::Future<Output = Option<PreparedStream>>,
{
    loop {
        let request = requests.borrow_and_update().clone();
        if preparation.closed.load(Ordering::Acquire) {
            break;
        }
        if request.source.is_some() && preparation.current(request.token) {
            let token = request.token;
            // Await cleanup before starting another resolver: only one exists.
            preparation.resolving.store(true, Ordering::Release);
            let stream = resolver(request.clone()).await;
            preparation.resolving.store(false, Ordering::Release);
            if preparation.current(token) {
                preparation.complete(token, stream, Instant::now());
            } else if let Some(stream) = stream {
                preparation.keep_late(&request, stream);
            }
        }
        if requests.changed().await.is_err() {
            break;
        }
    }
}

#[cfg(any(windows, unix))]
fn resolve(
    runtimes: &super::RuntimePaths,
    request: &Request,
    preparation: &Preparation,
    cookie_updates: &CookieUpdates,
) -> Option<PreparedStream> {
    use std::io::Read;
    use std::process::{Command, Stdio};
    use std::thread;

    preparation.failed_slowly.store(false, Ordering::Release);
    let mut command = Command::new(runtimes.yt_dlp.as_ref()?);
    command
        .args([
            "--ignore-config",
            "--no-playlist",
            "--skip-download",
            "--dump-single-json",
            "--no-warnings",
            "--no-progress",
            "--no-cache-dir",
            "--format",
            "bestaudio/best",
        ])
        .stdin(Stdio::null())
        .stdout(Stdio::piped())
        .stderr(Stdio::null())
        .env("PATH", super::child_path(runtimes).ok()?);
    // yt-dlp rewrites its cookie jar. Give this resolver an exclusive copy
    // beside the caller's private lease, inheriting its protected directory ACL.
    let mut cookie_copy = match runtimes
        .cookies
        .as_ref()
        .map(|path| CookieCopy::create(path))
        .transpose()
    {
        Ok(copy) => copy,
        Err(_) => return None,
    };
    if let Some(cookies) = &cookie_copy {
        command.arg("--cookies").arg(cookies.path());
        if runtimes.account_index > 0 {
            command
                .arg("--add-header")
                .arg(format!("X-Goog-AuthUser:{}", runtimes.account_index));
        }
    }
    command
        .arg("--extractor-args")
        .arg(super::extractor_args(runtimes.account_index));
    command.arg("--").arg(request.source.as_ref()?);
    if !preparation.current(request.token) {
        return None;
    }
    let mut child = match super::OwnedProcess::spawn(&mut command) {
        Ok(child) => child,
        Err(_) => return None,
    };
    let stdout = child.take_stdout()?;
    let output = thread::spawn(move || {
        let mut bytes = Vec::with_capacity(64 * 1024);
        stdout
            .take(MAX_OUTPUT_BYTES + 1)
            .read_to_end(&mut bytes)
            .ok()?;
        if bytes.len() > MAX_OUTPUT_BYTES as usize {
            return None;
        }
        Some(bytes)
    });
    let started = Instant::now();
    let mut poll_ms = 5_u64;
    // yt-dlp writes renewed cookies only when it exits. YouTube may already
    // have retired the old ones, so stopping it early can end the sign-in: a
    // superseded extraction finishes, and its stream stays available.
    let mut closing: Option<Instant> = None;
    let completed_status = loop {
        if closing.is_none() && preparation.closed.load(Ordering::Acquire) {
            closing = Some(Instant::now());
        }
        match child.try_wait() {
            Ok(Some(status)) => break Some(status),
            Ok(None)
                if started.elapsed() < RESOLVE_TIMEOUT
                    && closing.is_none_or(|since| since.elapsed() < CLOSE_GRACE) =>
            {
                thread::sleep(Duration::from_millis(poll_ms));
                poll_ms = (poll_ms * 2).min(20);
            }
            _ => break None,
        }
    };
    // A launcher may exit before descendants release stdout. Kill the whole
    // owned job even on successful exit, then join the bounded reader.
    let stopped = child.terminate_tree().is_ok();
    if !stopped {
        drop(child);
    }
    // Cookie rotation belongs to the account even if the prepared track was
    // superseded or its stream metadata cannot be used anymore.
    if completed_status.is_some() && stopped {
        if let Some(copy) = &mut cookie_copy {
            copy.publish_update(runtimes.account_index, cookie_updates);
        }
    }
    let bytes = output.join().ok()??;
    if completed_status.is_some() {
        super::timing("resolve", started.elapsed());
    }
    if completed_status.is_none() {
        super::session_trace("extraction stopped before it could save cookies");
    }
    if !completed_status.is_some_and(|status| status.success()) {
        let slow = started.elapsed() >= SLOW_FAILURE;
        preparation.failed_slowly.store(slow, Ordering::Release);
        return None;
    }
    parse_stream(&bytes)
}

#[cfg(any(windows, unix))]
pub(super) struct CookieCopy {
    path: std::path::PathBuf,
    baseline: Zeroizing<Vec<u8>>,
}

#[cfg(any(windows, unix))]
impl CookieCopy {
    pub(super) fn create(source: &std::path::Path) -> std::io::Result<Self> {
        use std::io::Read;
        let parent = source
            .parent()
            .ok_or_else(|| std::io::Error::other("Missing cookie lease directory"))?;
        let tick = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .unwrap_or_default()
            .as_nanos() as u64;
        let seq = super::PIPE_COUNTER.fetch_add(1, Ordering::Relaxed);
        let path = parent.join(format!("playback-{}-{tick}-{seq}.txt", std::process::id()));
        let mut options = std::fs::OpenOptions::new();
        options.write(true).create_new(true);
        #[cfg(unix)]
        {
            use std::os::unix::fs::OpenOptionsExt;
            options.mode(0o600);
        }
        let mut destination = options.open(&path)?;
        let mut copy = Self {
            path,
            baseline: Zeroizing::new(Vec::new()),
        };
        let result = (|| {
            std::fs::File::open(source)?
                .take(MAX_COOKIE_BYTES as u64 + 1)
                .read_to_end(&mut copy.baseline)?;
            if copy.baseline.len() > MAX_COOKIE_BYTES {
                return Err(std::io::Error::other("Cookie lease exceeds size limit"));
            }
            use std::io::Write;
            destination.write_all(&copy.baseline)?;
            Ok(())
        })();
        drop(destination);
        result?;
        Ok(copy)
    }

    pub(super) fn path(&self) -> &std::path::Path {
        &self.path
    }

    pub(super) fn refresh_from(&mut self, source: &std::path::Path) -> std::io::Result<bool> {
        use std::io::{Read, Write};
        let mut fresh = Zeroizing::new(Vec::new());
        std::fs::File::open(source)?
            .take(MAX_COOKIE_BYTES as u64 + 1)
            .read_to_end(&mut fresh)?;
        if fresh.len() > MAX_COOKIE_BYTES {
            return Err(std::io::Error::other("Cookie lease exceeds size limit"));
        }
        if fresh.as_slice() == self.baseline.as_slice() {
            return Ok(false);
        }
        let mut destination = std::fs::OpenOptions::new()
            .write(true)
            .truncate(true)
            .open(&self.path)?;
        destination.write_all(&fresh)?;
        self.baseline = fresh;
        Ok(true)
    }

    pub(super) fn publish_update(&mut self, account_index: u32, queue: &CookieUpdates) -> bool {
        use std::io::Read;
        let mut updated = Zeroizing::new(Vec::new());
        let Ok(file) = std::fs::File::open(&self.path) else {
            return false;
        };
        if file
            .take(MAX_COOKIE_BYTES as u64 + 1)
            .read_to_end(&mut updated)
            .is_err()
            || updated.is_empty()
            || updated.len() > MAX_COOKIE_BYTES
        {
            return false;
        }
        if updated.as_slice() == self.baseline.as_slice() {
            return false;
        }
        let Some(update) =
            CookieUpdate::new(account_index, self.baseline.to_vec(), updated.to_vec())
        else {
            return false;
        };
        super::session_trace(&format!(
            "extractor renewed: {}",
            changed_cookie_names(&self.baseline, &updated)
        ));
        if !queue.push(update) {
            super::session_trace("renewal lost: too many waiting");
            return false;
        }
        self.baseline = updated;
        true
    }
}

/// Which cookies differ, by name only. Values never leave this function.
#[cfg(any(windows, unix))]
fn changed_cookie_names(before: &[u8], after: &[u8]) -> String {
    fn rows(bytes: &[u8]) -> std::collections::BTreeMap<&str, &str> {
        std::str::from_utf8(bytes)
            .unwrap_or_default()
            .lines()
            .filter_map(|line| {
                let mut fields = line.split('\t').skip(5);
                Some((fields.next()?, fields.next()?))
            })
            .collect()
    }
    let (before, after) = (rows(before), rows(after));
    after
        .iter()
        .filter(|(name, value)| before.get(*name) != Some(value))
        .map(|(name, _)| *name)
        .collect::<Vec<_>>()
        .join(" ")
}

#[cfg(any(windows, unix))]
impl Drop for CookieCopy {
    fn drop(&mut self) {
        // Windows may need a moment to release descendants' handles after the
        // owning job is cancelled. Keep cleanup bounded to the owned file.
        for attempt in 0..5 {
            match std::fs::remove_file(&self.path) {
                Ok(()) => break,
                Err(error) if error.kind() == std::io::ErrorKind::NotFound => break,
                Err(_) if attempt < 4 => std::thread::sleep(Duration::from_millis(25)),
                Err(_) => break,
            }
        }
    }
}

/// The hosts `parse_stream_at` accepts, as mpv `ytdl_hook-exclude` patterns
/// (Lua, matched after the scheme): mpv opens these itself and never hands them
/// to yt-dlp. A per-file `ytdl=no` would do that too, but it unloads the hook
/// script, and mpv does not wait for it to return before opening the next song.
pub(super) const DIRECT_MEDIA: &str = "^googlevideo%.com[:/]|^[^/]*%.googlevideo%.com[:/]";

pub(super) fn parse_stream(bytes: &[u8]) -> Option<PreparedStream> {
    parse_stream_at(bytes, Instant::now(), SystemTime::now())
}

fn parse_stream_at(bytes: &[u8], prepared_at: Instant, now: SystemTime) -> Option<PreparedStream> {
    let info: Value = serde_json::from_slice(bytes).ok()?;
    let url = info.get("url").and_then(Value::as_str)?;
    let validated = super::validate_source(url).ok()?;
    let parsed = url::Url::parse(&validated.source).ok()?;
    // Restrict pre-resolution to YouTube's media CDN. Unsupported transports
    // or formats continue through mpv's mature extractor hook instead.
    let host = parsed.host_str()?;
    #[cfg(test)]
    let plain = PLAIN_MEDIA.load(Ordering::Relaxed) && parsed.scheme() == "http";
    #[cfg(not(test))]
    let plain = false;
    if !(parsed.scheme() == "https" || plain)
        || !(host == "googlevideo.com" || host.ends_with(".googlevideo.com"))
    {
        return None;
    }
    let (fresh_for, safe_until) = stream_lifetime(&parsed, now)?;
    // Without a signed deadline there is nothing to justify a longer reuse. A
    // song may also play for a while, so stop halfway to the deadline.
    let replay_for = safe_until
        .and_then(|deadline| deadline.duration_since(now).ok())
        .map_or(fresh_for, |left| fresh_for.max(REPLAY_FOR.min(left / 2)));
    if info.get("acodec").and_then(Value::as_str)? == "none"
        || info.get("requested_formats").is_some_and(Value::is_array)
    {
        return None;
    }
    let mut options = json!({});
    if let Some(headers) = info.get("http_headers").and_then(Value::as_object) {
        for (name, value) in headers {
            let value = value.as_str()?;
            if value.len() > 8192 || value.chars().any(char::is_control) {
                return None;
            }
            if name.eq_ignore_ascii_case("user-agent") {
                options["user-agent"] = json!(value);
            } else if name.eq_ignore_ascii_case("referer") {
                options["referrer"] = json!(value);
            } else if name.eq_ignore_ascii_case("x-goog-authuser") {
                // The account selector is public numeric routing information,
                // not an auth token. Preserve only the exact value we generate.
                if value.len() != 1 || !value.as_bytes()[0].is_ascii_digit() {
                    return None;
                }
                options["http-header-fields"] = json!(format!("X-Goog-AuthUser:{value}"));
            } else if !["accept", "accept-language", "sec-fetch-mode"]
                .iter()
                .any(|allowed| name.eq_ignore_ascii_case(allowed))
            {
                // Never silently drop authentication or unrecognized headers.
                return None;
            }
        }
    }
    if let Some(title) = info
        .get("title")
        .and_then(Value::as_str)
        .filter(|title| title.len() <= 1024 && !title.chars().any(char::is_control))
    {
        options["force-media-title"] = json!(title);
    }
    Some(PreparedStream {
        url: validated.source,
        options,
        prepared_at,
        fresh_for,
        replay_for,
        safe_until,
        played: false,
    })
}

/// Bound reuse by elapsed time and the CDN's signed deadline. A monotonic
/// lifetime prevents a backwards clock correction extending the original
/// expiry window; checking wall time also catches a forward correction.
fn stream_lifetime(url: &url::Url, now: SystemTime) -> Option<(Duration, Option<SystemTime>)> {
    let mut expiration = None;
    for (name, value) in url.query_pairs() {
        if name != "expire" {
            continue;
        }
        if expiration.is_some()
            || value.is_empty()
            || !value.bytes().all(|byte| byte.is_ascii_digit())
        {
            return None;
        }
        let seconds = value.parse::<u64>().ok()?;
        expiration = Some(UNIX_EPOCH.checked_add(Duration::from_secs(seconds))?);
    }
    let Some(expiration) = expiration else {
        return Some((FRESH_FOR, None));
    };
    let safe_until = expiration.checked_sub(EXPIRY_MARGIN)?;
    let remaining = safe_until.duration_since(now).ok()?;
    if remaining.is_zero() {
        return None;
    }
    Some((FRESH_FOR.min(remaining), Some(safe_until)))
}

impl PreparedStream {
    fn is_fresh(&self) -> bool {
        self.is_fresh_at(Instant::now(), SystemTime::now())
    }

    fn is_fresh_at(&self, now: Instant, wall_time: SystemTime) -> bool {
        now.saturating_duration_since(self.prepared_at) < self.fresh_for
            && self.safe_until.is_none_or(|deadline| wall_time < deadline)
    }

    /// Whether a click may use it: fresh, or played before and not too old.
    fn is_usable(&self) -> bool {
        self.is_usable_at(Instant::now(), SystemTime::now())
    }

    fn is_usable_at(&self, now: Instant, wall_time: SystemTime) -> bool {
        self.is_fresh_at(now, wall_time)
            || self.played
                && now.saturating_duration_since(self.prepared_at) < self.replay_for
                && self.safe_until.is_none_or(|deadline| wall_time < deadline)
    }

    /// mpv has opened this address before, so it should open quickly again.
    pub(super) fn has_played(&self) -> bool {
        self.played
    }

    pub(super) fn played(mut self) -> Self {
        self.played = true;
        self
    }

    pub(super) fn load_command(&self) -> Value {
        json!(["loadfile", self.url, "replace", -1, self.options])
    }

    /// A stream accepted by the real parser, then fetched in clear text so a
    /// loopback proxy can answer for its googlevideo.com address.
    #[cfg(test)]
    pub(super) fn over_http(url: &str) -> Self {
        let headers = json!({ "User-Agent": "prepared-agent" });
        let info = json!({ "url": url, "acodec": "opus", "http_headers": headers }).to_string();
        let mut stream = parse_stream(info.as_bytes()).unwrap();
        stream.url = stream.url.replacen("https://", "http://", 1);
        stream
    }
}

/// Lets the real-mpv probe answer for media addresses over plain HTTP.
#[cfg(test)]
pub(super) static PLAIN_MEDIA: AtomicBool = AtomicBool::new(false);

#[cfg(test)]
mod tests {
    use super::*;

    fn stream() -> PreparedStream {
        parse_stream(br#"{"url":"https://r1.googlevideo.com/videoplayback?secret=hidden","acodec":"opus","title":"Song","http_headers":{"User-Agent":"agent","Referer":"https://www.youtube.com/"}}"#).unwrap()
    }

    #[tokio::test(flavor = "current_thread")]
    async fn a_superseded_extraction_finishes_and_its_stream_is_kept() {
        let (preparation, requests) = Preparation::new();
        let release = Arc::new(Notify::new());
        let gate = Arc::clone(&release);
        preparation.set(Some("first".into()));
        let worker = tokio::spawn(run_with_resolver(
            Arc::clone(&preparation),
            requests,
            move |request: Request| {
                let gate = Arc::clone(&gate);
                async move {
                    if request.source.as_deref() == Some("first") {
                        gate.notified().await;
                    }
                    Some(stream())
                }
            },
        ));
        tokio::task::yield_now().await;
        preparation.set(Some("second".into()));
        release.notify_one();
        for _ in 0..50 {
            tokio::task::yield_now().await;
        }
        assert!(
            preparation.is_ready("first"),
            "a finished stream was dropped"
        );
        assert!(preparation.is_ready("second"));
        // Discarding streams, as an account change does, drops late ones too.
        let old = Request {
            source: Some("late".into()),
            token: 0,
            epoch: preparation.state.lock().unwrap().epoch,
        };
        preparation.clear();
        preparation.keep_late(&old, stream());
        assert!(!preparation.is_ready("late"));
        preparation.close();
        worker.await.unwrap();
    }

    #[test]
    fn an_extraction_runs_until_it_succeeds_fails_or_is_replaced() {
        let (preparation, requests) = Preparation::new();
        assert!(!preparation.is_running("song"));
        preparation.set(Some("song".into()));
        assert!(preparation.is_running("song") && !preparation.is_running("other"));
        let token = requests.borrow().token;
        preparation.complete(token, None, Instant::now());
        assert!(!preparation.is_running("song"), "a failure is not running");
        // Letting go of a failed song leaves nothing for a later load to wait on.
        preparation.set(None);
        assert!(preparation.take_for("song").is_none());

        preparation.set(Some("song".into()));
        let token = requests.borrow().token;
        preparation.complete(token, Some(stream()), Instant::now());
        assert!(!preparation.is_running("song"));
        // Letting go of a finished song keeps its stream for Play.
        preparation.set(None);
        assert!(preparation.take_for("song").is_some());

        preparation.set(Some("song".into()));
        preparation.set(Some("other".into()));
        assert!(!preparation.is_running("song"));
    }

    #[test]
    fn traces_name_changed_cookies_without_their_values() {
        let before = b"# Netscape\n.youtube.com\tTRUE\t/\tTRUE\t0\tSIDCC\told-secret\n.youtube.com\tTRUE\t/\tTRUE\t0\tSID\tsame\n";
        let after = b"# Netscape\n.youtube.com\tTRUE\t/\tTRUE\t0\tSIDCC\tnew-secret\n.youtube.com\tTRUE\t/\tTRUE\t0\tSID\tsame\n";
        assert_eq!(changed_cookie_names(before, after), "SIDCC");
    }

    #[test]
    fn skipping_to_a_ready_song_keeps_preparing_the_one_after_it() {
        let (preparation, requests) = Preparation::new();
        preparation.set(Some("next".into()));
        let next = requests.borrow().token;
        preparation.complete(next, Some(stream()), Instant::now());
        preparation.set(Some("second".into()));
        assert!(preparation.is_ready("next"));
        let second = requests.borrow().token;

        assert!(matches!(preparation.take_for("next"), Taken::Ready(_)));
        assert!(preparation.current(second), "the extraction was cancelled");
        // The second skip waits for that same extraction instead of a new one.
        assert!(
            matches!(preparation.take_for("second"), Taken::InFlight(token) if token == second)
        );
        preparation.complete(second, Some(stream()), Instant::now());
        assert!(preparation.promoted_result(second).flatten().is_some());

        // A song that is not ready still takes the only resolver.
        preparation.set(Some("later".into()));
        let later = requests.borrow().token;
        assert!(preparation.take_for("elsewhere").is_none());
        assert!(!preparation.current(later));
    }

    #[tokio::test(flavor = "current_thread")]
    async fn transient_failure_retries_once_after_backoff_without_timer_hammering() {
        let (preparation, requests) = Preparation::new();
        let calls = Arc::new(AtomicU64::new(0));
        let resolver_calls = Arc::clone(&calls);
        preparation.set(Some("song".into()));
        let worker = tokio::spawn(run_with_resolver(
            Arc::clone(&preparation),
            requests,
            move |_| {
                let attempt = resolver_calls.fetch_add(1, Ordering::AcqRel);
                std::future::ready((attempt > 0).then(stream))
            },
        ));
        tokio::time::timeout(Duration::from_secs(1), async {
            while preparation.state.lock().unwrap().retry_after.is_none() {
                tokio::task::yield_now().await;
            }
        })
        .await
        .unwrap();
        let deadline = preparation.state.lock().unwrap().retry_after.unwrap();
        let failed_token = preparation.token.load(Ordering::Acquire);
        for _ in 0..100 {
            preparation.set_at(Some("song".into()), deadline - Duration::from_nanos(1));
            tokio::task::yield_now().await;
        }
        assert_eq!(calls.load(Ordering::Acquire), 1);
        assert_eq!(preparation.token.load(Ordering::Acquire), failed_token);
        assert!(!preparation.is_ready("song"));

        preparation.set_at(Some("song".into()), deadline);
        tokio::time::timeout(Duration::from_secs(1), async {
            while !preparation.is_ready("song") {
                tokio::task::yield_now().await;
            }
        })
        .await
        .unwrap();
        for _ in 0..100 {
            preparation.set(Some("song".into()));
        }
        tokio::task::yield_now().await;
        assert_eq!(calls.load(Ordering::Acquire), 2);
        assert!(preparation.take_for("song").is_some());
        preparation.close();
        worker.await.unwrap();
    }

    #[test]
    fn finished_streams_survive_a_new_candidate_and_replays_until_forgotten() {
        let (preparation, _requests) = Preparation::new();
        preparation.set(Some("next".into()));
        let token = preparation.token.load(Ordering::Acquire);
        preparation.complete(token, Some(stream()), Instant::now());
        // Guessing at another song keeps the upcoming one ready.
        preparation.set(Some("guess".into()));
        assert!(preparation.is_ready("next"));
        assert!(!preparation.is_ready("guess"));
        // Playing it and going back both skip extraction.
        assert!(preparation.take_for("next").is_some());
        assert!(preparation.take_for("next").is_some());
        // A stream mpv could not open is never handed out again.
        preparation.forget("next");
        assert!(preparation.take_for("next").is_none());
        // Changing account drops everything.
        preparation.set(Some("next".into()));
        let token = preparation.token.load(Ordering::Acquire);
        preparation.complete(token, Some(stream()), Instant::now());
        preparation.clear();
        assert!(!preparation.is_ready("next"));
    }

    fn expiring(seconds: u64) -> PreparedStream {
        let until = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .unwrap()
            .as_secs()
            + seconds;
        parse_stream(
            json!({"url": format!("https://r1.googlevideo.com/videoplayback?expire={until}"), "acodec": "opus"})
                .to_string()
                .as_bytes(),
        )
        .unwrap()
    }

    #[test]
    fn a_song_clicked_during_its_extraction_is_remembered() {
        let (preparation, _requests) = Preparation::new();
        preparation.set(Some("song".into()));
        let Taken::InFlight(token) = preparation.take_for("song") else {
            panic!("expected a promoted extraction");
        };
        preparation.complete(token, Some(stream()), Instant::now());
        assert!(preparation.promoted_result(token).flatten().is_some());
        assert!(preparation.take_for("song").is_some());
        // Not when the account changed while it ran.
        preparation.set(Some("late".into()));
        let Taken::InFlight(token) = preparation.take_for("late") else {
            panic!("expected a promoted extraction");
        };
        preparation.clear();
        preparation.complete(token, Some(stream()), Instant::now());
        assert!(preparation.take_for("late").is_none());
    }

    #[test]
    fn a_played_song_may_be_clicked_for_longer_but_is_prepared_again() {
        let six_hours = 6 * 60 * 60;
        // Whether it may be played next by itself, and whether by a click.
        let after = |stream: PreparedStream, minutes: u64| {
            let later = Duration::from_secs(minutes * 60);
            let (now, wall_time) = (stream.prepared_at + later, SystemTime::now() + later);
            (
                stream.is_fresh_at(now, wall_time),
                stream.is_usable_at(now, wall_time),
            )
        };
        assert_eq!(after(expiring(six_hours).played(), 9), (true, true));
        assert_eq!(after(expiring(six_hours).played(), 19), (false, true));
        assert_eq!(after(expiring(six_hours).played(), 21), (false, false));
        // Never opened by mpv, or without a signed deadline: ten minutes.
        assert_eq!(after(expiring(six_hours), 11), (false, false));
        assert_eq!(after(stream().played(), 11), (false, false));
        // The app and a crossfade see only the first, a click the second.
        let (preparation, _requests) = Preparation::new();
        let mut old = expiring(six_hours).played();
        old.prepared_at = Instant::now() - FRESH_FOR;
        preparation.keep("song".into(), old);
        assert!(!preparation.is_ready("song"));
        assert!(preparation.take_cached("song").is_none());
        assert!(preparation.take_for("song").is_some());
        // Half of what is left when that is shorter.
        assert_eq!(expiring(30 * 60 + 30).replay_for.as_secs() / 60, 14);
        let short = expiring(5 * 60);
        assert_eq!(short.replay_for, short.fresh_for);
        // A forward clock correction still ends it at once.
        let stream = expiring(six_hours).played();
        assert!(!stream.is_usable_at(
            Instant::now(),
            SystemTime::now() + Duration::from_secs(six_hours)
        ));
    }

    #[test]
    fn refreshing_a_loading_song_promises_its_result_and_keeps_ready_ones() {
        let (preparation, requests) = Preparation::new();
        preparation.set(Some("next".into()));
        let token = requests.borrow().token;
        preparation.complete(token, Some(stream()), Instant::now());
        let token = preparation.refresh("song").unwrap();
        assert_eq!(requests.borrow().source.as_deref(), Some("song"));
        // The queue's request waits for it.
        preparation.set(Some("next".into()));
        assert!(preparation.current(token));
        preparation.complete(token, Some(stream()), Instant::now());
        assert!(preparation.promoted_result(token).flatten().is_some());
        assert!(preparation.is_ready("song") && preparation.is_ready("next"));
        preparation.close();
        assert!(preparation.refresh("song").is_none());
    }

    #[test]
    fn asking_for_a_new_extraction_keeps_the_older_address_for_a_click() {
        let (preparation, requests) = Preparation::new();
        let mut old = expiring(6 * 60 * 60).played();
        old.prepared_at = Instant::now() - FRESH_FOR;
        preparation.keep("song".into(), old);
        preparation.set(Some("song".into()));
        let token = requests.borrow().token;
        assert_eq!(requests.borrow().source.as_deref(), Some("song"));
        preparation.complete(token, None, Instant::now());
        assert!(preparation.take_for("song").is_some());
        // Opening marks only that song.
        preparation.keep("other".into(), expiring(6 * 60 * 60));
        preparation.mark_played("other");
        let state = preparation.state.lock().unwrap();
        assert!(state.recent.iter().all(|(_, stream)| stream.played));
    }

    #[test]
    fn a_crossfade_leaves_the_next_song_prepared() {
        let (preparation, requests) = Preparation::new();
        let prepare = |song: &str, stream| {
            preparation.set(Some(song.into()));
            let token = preparation.token.load(Ordering::Acquire);
            preparation.complete(token, stream, Instant::now());
        };
        prepare("next", Some(stream()));
        assert!(preparation.take_cached("next").is_some());
        assert!(preparation.is_ready("next"));
        // The app keeps asking for the next song; it is not extracted again.
        preparation.set(Some("next".into()));
        assert!(requests.borrow().source.is_none());
        assert!(!preparation.is_running("next"));
        // The song after it, prepared meanwhile, moves to the engine taking over.
        prepare("after", Some(stream()));
        let (standby, _requests) = Preparation::new();
        standby.inherit(&preparation);
        assert!(standby.is_ready("next") && standby.is_ready("after"));
    }

    #[test]
    fn an_expired_stream_does_not_look_like_a_running_extraction() {
        let (preparation, _requests) = Preparation::new();
        preparation.set(Some("next".into()));
        let mut expired = stream();
        expired.prepared_at = Instant::now() - FRESH_FOR;
        {
            let mut state = preparation.state.lock().unwrap();
            state.ready = Some(expired);
        }
        assert!(preparation.take_cached("next").is_none());
        assert!(!preparation.is_running("next"));
        assert!(preparation.take_for("next").is_none());
        // A real one is left alone.
        preparation.set(Some("later".into()));
        assert!(preparation.take_cached("later").is_none());
        assert!(preparation.is_running("later"));
    }

    #[test]
    fn remembered_songs_are_bounded_and_move_to_a_new_engine_once() {
        let (old, _requests) = Preparation::new();
        for song in 0..200 {
            old.keep(format!("song{song}"), stream().played());
        }
        assert_eq!(old.state.lock().unwrap().recent.len(), RECENT_CAPACITY);
        assert!(!old.is_ready("song0"));
        let (new, _requests) = Preparation::new();
        new.keep("playing".into(), stream().played());
        new.keep("song199".into(), stream().played());
        new.inherit(&old);
        assert_eq!(new.state.lock().unwrap().recent.len(), RECENT_CAPACITY);
        assert!(["playing", "song199", "song198"]
            .iter()
            .all(|s| new.is_ready(s)));
        assert!(!old.is_ready("song198"));
        // A closed engine neither keeps nor inherits.
        new.close();
        new.keep("late".into(), stream());
        new.inherit(&old);
        assert!(new.state.lock().unwrap().recent.is_empty());
    }

    #[test]
    fn cancelled_attempt_never_schedules_retry_for_another_candidate() {
        let (preparation, _) = Preparation::new();
        preparation.set(Some("old-song".into()));
        let stale = preparation.token.load(Ordering::Acquire);
        preparation.set(Some("new-song".into()));
        preparation.complete(stale, None, Instant::now());
        assert!(preparation.state.lock().unwrap().retry_after.is_none());
        let current = preparation.token.load(Ordering::Acquire);
        preparation.complete(current, None, Instant::now());
        assert!(preparation.state.lock().unwrap().retry_after.is_some());
        preparation.clear();
        assert!(preparation.state.lock().unwrap().retry_after.is_none());
        let stopped = preparation.token.load(Ordering::Acquire);
        preparation.set_at(None, Instant::now() + RETRY_DELAY * 2);
        assert_eq!(preparation.token.load(Ordering::Acquire), stopped);
    }

    #[test]
    fn load_keeps_the_running_extraction_and_defers_the_next_request() {
        let (preparation, _) = Preparation::new();
        preparation.set(Some("song".into()));
        let token = preparation.token.load(Ordering::Acquire);
        let Taken::InFlight(promised) = preparation.take_for("song") else {
            panic!("A running extraction was cancelled instead of promoted");
        };
        assert_eq!(promised, token);
        assert!(preparation.current(token));
        // The queue asks for the following song: it must wait, not cancel.
        preparation.set(Some("after".into()));
        assert!(preparation.current(token));
        assert!(preparation.promoted_result(token).is_none());
        preparation.complete(token, Some(stream()), Instant::now());
        assert!(matches!(preparation.promoted_result(token), Some(Some(_))));
        assert!(!preparation.current(token));
        assert_eq!(
            preparation.state.lock().unwrap().source.as_deref(),
            Some("after")
        );
        // A failed promise falls back to the ordinary extractor.
        let failed = preparation.token.load(Ordering::Acquire);
        preparation.state.lock().unwrap().source = Some("next".into());
        assert!(matches!(preparation.take_for("next"), Taken::InFlight(t) if t == failed));
        preparation.set(Some("later".into()));
        preparation.complete(failed, None, Instant::now());
        assert!(matches!(preparation.promoted_result(failed), Some(None)));
        // mpv's extractor now runs for the failed song; no second resolver starts.
        assert!(preparation.state.lock().unwrap().source.is_none());
        assert_eq!(preparation.token.load(Ordering::Acquire), failed);
        assert!(preparation.state.lock().unwrap().retry_after.is_none());
    }

    #[test]
    fn replaced_or_stopped_load_cancels_its_promised_extraction() {
        let (preparation, _) = Preparation::new();
        preparation.set(Some("song".into()));
        let Taken::InFlight(token) = preparation.take_for("song") else {
            panic!("expected a promoted extraction");
        };
        preparation.set(Some("after".into()));
        preparation.abandon(token);
        assert!(!preparation.current(token));
        assert!(matches!(preparation.promoted_result(token), Some(None)));
        assert_eq!(
            preparation.state.lock().unwrap().source.as_deref(),
            Some("after")
        );
        let Taken::InFlight(second) = preparation.take_for("after") else {
            panic!("expected a promoted extraction");
        };
        // Another load supersedes the waiting one and cancels the extraction.
        assert!(preparation.take_for("other").is_none());
        assert!(!preparation.current(second));
        preparation.set(Some("song".into()));
        let Taken::InFlight(third) = preparation.take_for("song") else {
            panic!("expected a promoted extraction");
        };
        preparation.clear();
        assert!(!preparation.current(third));
        // A failed attempt waiting for its retry is not promoted.
        preparation.set(Some("failing".into()));
        let failing = preparation.token.load(Ordering::Acquire);
        preparation.complete(failing, None, Instant::now());
        assert!(preparation.take_for("failing").is_none());
    }

    #[test]
    fn deduplicates_requests_and_hands_out_only_matching_fresh_streams() {
        let (preparation, _) = Preparation::new();
        preparation.set(Some("song-a".into()));
        let token = preparation.token.load(Ordering::Acquire);
        preparation.set(Some("song-a".into()));
        assert_eq!(preparation.token.load(Ordering::Acquire), token);
        preparation.state.lock().unwrap().ready = Some(stream());
        assert!(preparation.take_for("song-b").is_none());
        assert!(!preparation.current(token));
        preparation.set(Some("song-a".into()));
        preparation.state.lock().unwrap().ready = Some(stream());
        assert!(preparation.take_for("song-a").is_some());
        assert!(preparation.take_for("song-c").is_none());
    }

    #[test]
    fn expiration_refresh_and_stop_discard_signed_urls() {
        let (preparation, _) = Preparation::new();
        preparation.set(Some("song".into()));
        let token = preparation.token.load(Ordering::Acquire);
        let mut expired = stream();
        expired.prepared_at = Instant::now() - FRESH_FOR;
        preparation.state.lock().unwrap().ready = Some(expired);
        assert!(!preparation.is_ready("song"));
        preparation.set(Some("song".into()));
        assert!(!preparation.current(token));
        preparation.state.lock().unwrap().ready = Some(stream());
        preparation.clear();
        assert!(!preparation.is_ready("song"));
        preparation.close();
        preparation.set(Some("song".into()));
        assert!(preparation.state.lock().unwrap().source.is_none());
    }

    #[test]
    fn early_preparation_survives_minutes_without_restarting_extraction() {
        let (preparation, _) = Preparation::new();
        preparation.set(Some("song".into()));
        let token = preparation.token.load(Ordering::Acquire);
        let mut prepared = stream();
        prepared.prepared_at = Instant::now() - Duration::from_secs(5 * 60);
        preparation.state.lock().unwrap().ready = Some(prepared);
        for _ in 0..100 {
            preparation.set(Some("song".into()));
        }
        assert_eq!(preparation.token.load(Ordering::Acquire), token);
        assert!(preparation.is_ready("song"));
        assert!(preparation.take_for("song").is_some());
    }

    #[test]
    fn signed_expiry_reserves_thirty_seconds_and_caps_reuse_at_ten_minutes() {
        let now = UNIX_EPOCH + Duration::from_secs(10_000);
        let lifetime = |query: &str| {
            stream_lifetime(
                &url::Url::parse(&format!("https://r1.googlevideo.com/a?{query}")).unwrap(),
                now,
            )
        };
        assert_eq!(lifetime("other=value"), Some((FRESH_FOR, None)));
        assert!(lifetime("expire=9999").is_none());
        assert!(lifetime("expire=10029").is_none());
        assert!(lifetime("expire=10030").is_none());
        assert_eq!(
            lifetime("expire=10031"),
            Some((Duration::from_secs(1), Some(now + Duration::from_secs(1))))
        );
        assert_eq!(
            lifetime("expire=10330"),
            Some((
                Duration::from_secs(300),
                Some(now + Duration::from_secs(300))
            ))
        );
        assert_eq!(lifetime("expire=20000").unwrap().0, FRESH_FOR);
        for query in [
            "expire=",
            "expire=NaN",
            "expire=-1",
            "expire=%2B10031",
            "expire=1e10",
            "expire=18446744073709551616",
            "expire=10031&expire=20000",
        ] {
            assert!(lifetime(query).is_none(), "Malformed expiry was accepted");
        }
    }

    #[test]
    fn freshness_checks_both_elapsed_age_and_signed_wall_clock_deadline() {
        let wall_time = UNIX_EPOCH + Duration::from_secs(10_000);
        let prepared_at = Instant::now();
        let info = br#"{"url":"https://r1.googlevideo.com/a?expire=10330","acodec":"opus"}"#;
        let prepared = parse_stream_at(info, prepared_at, wall_time).unwrap();
        assert!(prepared.is_fresh_at(
            prepared_at + Duration::from_secs(299),
            wall_time + Duration::from_secs(299)
        ));
        assert!(!prepared.is_fresh_at(
            prepared_at + Duration::from_secs(300),
            wall_time + Duration::from_secs(300)
        ));
        // A forward clock correction invalidates the URL immediately.
        assert!(!prepared.is_fresh_at(prepared_at, wall_time + Duration::from_secs(300)));
        // A backwards correction cannot extend the captured expiry window.
        assert!(!prepared.is_fresh_at(prepared_at + Duration::from_secs(300), wall_time));
        let without_expiry = parse_stream_at(
            br#"{"url":"https://r1.googlevideo.com/a","acodec":"opus"}"#,
            prepared_at,
            wall_time,
        )
        .unwrap();
        assert!(without_expiry
            .is_fresh_at(prepared_at + FRESH_FOR - Duration::from_nanos(1), wall_time));
        assert!(!without_expiry.is_fresh_at(prepared_at + FRESH_FOR, wall_time));
    }

    #[test]
    fn rejects_credentials_transports_other_hosts_and_private_headers() {
        for info in [
            json!({"url":"http://r1.googlevideo.com/a", "acodec":"opus"}),
            json!({"url":"https://user:pass@r1.googlevideo.com/a", "acodec":"opus"}),
            json!({"url":"https://googlevideo.com.example.com/a", "acodec":"opus"}),
            json!({"url":"https://r1.googlevideo.com/a", "acodec":"none"}),
            json!({"url":"https://r1.googlevideo.com/a", "acodec":"opus", "http_headers":{"Authorization":"private"}}),
            json!({"url":"https://r1.googlevideo.com/a", "acodec":"opus", "http_headers":{"User-Agent":"bad\r\nHeader: value"}}),
        ] {
            assert!(parse_stream(&serde_json::to_vec(&info).unwrap()).is_none());
        }
        let command = stream().load_command();
        // Per file, this would unload the extractor the next song needs. That
        // prepared streams never reach yt-dlp is checked against real mpv in
        // `prepared_then_cold_probe`.
        assert!(command[4].get("ytdl").is_none());
        assert_eq!(command[4]["user-agent"], "agent");
        assert_eq!(command[4]["referrer"], "https://www.youtube.com/");
        let account = json!({"url":"https://r1.googlevideo.com/a", "acodec":"opus", "http_headers":{"X-Goog-AuthUser":"1"}});
        assert_eq!(
            parse_stream(&serde_json::to_vec(&account).unwrap())
                .unwrap()
                .load_command()[4]["http-header-fields"],
            "X-Goog-AuthUser:1"
        );
        let invalid_account = json!({"url":"https://r1.googlevideo.com/a", "acodec":"opus", "http_headers":{"X-Goog-AuthUser":"10"}});
        assert!(parse_stream(&serde_json::to_vec(&invalid_account).unwrap()).is_none());
    }

    #[cfg(any(windows, unix))]
    #[test]
    fn exclusive_cookie_copy_preserves_original_and_removes_itself() {
        let directory = std::env::temp_dir().join(format!(
            "tide-prefetch-cookie-test-{}-{}",
            std::process::id(),
            super::super::PIPE_COUNTER.fetch_add(1, Ordering::Relaxed)
        ));
        std::fs::create_dir(&directory).unwrap();
        let source = directory.join("session.txt");
        std::fs::write(&source, b"fixture-only session").unwrap();
        let copy = CookieCopy::create(&source).unwrap();
        let path = copy.path().to_owned();
        assert_eq!(
            std::fs::read(&source).unwrap(),
            std::fs::read(&path).unwrap()
        );
        std::fs::write(&path, b"changed fixture").unwrap();
        drop(copy);
        assert!(!path.exists());
        assert_eq!(std::fs::read(&source).unwrap(), b"fixture-only session");
        std::fs::remove_dir_all(directory).unwrap();
    }

    #[cfg(any(windows, unix))]
    #[test]
    fn extractor_snapshot_cannot_overwrite_refreshed_canonical_lease() {
        let directory = std::env::temp_dir().join(format!(
            "tide-cookie-refresh-race-test-{}-{}",
            std::process::id(),
            super::super::PIPE_COUNTER.fetch_add(1, Ordering::Relaxed)
        ));
        std::fs::create_dir(&directory).unwrap();
        let canonical = directory.join("session.txt");
        std::fs::write(&canonical, b"old synthetic session").unwrap();
        let first = CookieCopy::create(&canonical).unwrap();
        let first_path = first.path().to_owned();
        let refreshed = directory.join("session.pending");
        std::fs::write(&refreshed, b"new canonical synthetic session").unwrap();
        std::fs::rename(&refreshed, &canonical).unwrap();
        // Simulate yt-dlp saving an earlier in-memory snapshot after API refresh.
        std::fs::write(first.path(), b"stale extractor synthetic session").unwrap();
        assert_eq!(
            std::fs::read(&canonical).unwrap(),
            b"new canonical synthetic session"
        );
        let next = CookieCopy::create(&canonical).unwrap();
        let next_path = next.path().to_owned();
        assert_eq!(
            std::fs::read(next.path()).unwrap(),
            b"new canonical synthetic session"
        );
        drop(first);
        drop(next);
        assert!(!first_path.exists());
        assert!(!next_path.exists());
        assert_eq!(
            std::fs::read(&canonical).unwrap(),
            b"new canonical synthetic session"
        );
        std::fs::write(&canonical, vec![b'x'; MAX_COOKIE_BYTES + 1]).unwrap();
        assert!(CookieCopy::create(&canonical).is_err());
        assert_eq!(std::fs::read_dir(&directory).unwrap().count(), 1);
        std::fs::remove_dir_all(directory).unwrap();
    }

    #[cfg(any(windows, unix))]
    #[test]
    fn completed_cookie_rotation_survives_superseded_stream_and_is_not_published_twice() {
        let directory = std::env::temp_dir().join(format!(
            "tide-cookie-publish-test-{}-{}",
            std::process::id(),
            super::super::PIPE_COUNTER.fetch_add(1, Ordering::Relaxed)
        ));
        std::fs::create_dir(&directory).unwrap();
        let canonical = directory.join("session.txt");
        std::fs::write(&canonical, b"synthetic baseline").unwrap();
        let mut copy = CookieCopy::create(&canonical).unwrap();
        let private_path = copy.path().to_owned();
        let queue = CookieUpdates::default();
        let (preparation, _) = Preparation::new();
        preparation.set(Some("old track".into()));
        let token = preparation.token.load(Ordering::Acquire);
        preparation.set(Some("new track".into()));
        // A completed extractor can rotate credentials even though its stream
        // is no longer the requested next track. Publish before stream filtering.
        std::fs::write(copy.path(), b"synthetic rotated").unwrap();
        assert!(copy.publish_update(2, &queue));
        preparation.complete(token, Some(stream()), Instant::now());
        assert!(preparation.state.lock().unwrap().ready.is_none());
        let updates = queue.take();
        assert_eq!(updates.len(), 1);
        assert_eq!(updates[0].account_index, 2);
        assert_eq!(updates[0].baseline(), b"synthetic baseline");
        assert_eq!(updates[0].updated(), b"synthetic rotated");
        assert!(!copy.publish_update(2, &queue));
        // Final termination observes a further change against the advanced
        // baseline, rather than repeating the file-loaded update.
        std::fs::write(copy.path(), b"synthetic second rotation").unwrap();
        assert!(copy.publish_update(2, &queue));
        let updates = queue.take();
        assert_eq!(updates[0].baseline(), b"synthetic rotated");
        assert_eq!(updates[0].updated(), b"synthetic second rotation");
        std::fs::write(copy.path(), vec![b'x'; MAX_COOKIE_BYTES + 1]).unwrap();
        assert!(!copy.publish_update(2, &queue));
        assert!(queue.take().is_empty());
        drop(copy);
        assert!(!private_path.exists());
        assert_eq!(std::fs::read(&canonical).unwrap(), b"synthetic baseline");
        std::fs::remove_dir_all(directory).unwrap();
    }
}
