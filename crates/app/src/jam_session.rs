//! Optional Jam networking worker. It owns capabilities, never the local account
//! or player. One latest snapshot/event each bounds memory and avoids blocking UI.
use std::{
    cell::RefCell,
    collections::VecDeque,
    fs,
    io::Write,
    path::{Path, PathBuf},
    sync::{
        atomic::{AtomicBool, Ordering},
        Arc, Condvar, Mutex,
    },
    thread::{self, JoinHandle},
    time::{Duration, Instant},
};
use tide_jam_lab::{
    client::{Client, Error},
    endpoint::Endpoint,
    protocol::*,
};
use zeroize::Zeroizing;

pub enum Start {
    Host {
        endpoint: String,
        operator: Option<PathBuf>,
        invite: PathBuf,
        timeline: Timeline,
    },
    Guest {
        invite: PathBuf,
    },
    HostCode {
        endpoint: String,
        timeline: Timeline,
    },
    GuestCode {
        code: Zeroizing<String>,
    },
}
#[derive(Clone, Copy, PartialEq, Eq)]
pub enum Admin {
    Admission(bool),
    RotateInvite,
    Remove(u32),
    Acknowledge(u64),
}
pub enum Event {
    Hosting {
        guests: usize,
        invite_code: Zeroizing<String>,
        members: Vec<u32>,
        open: bool,
        requests: Vec<QueueRequest>,
        skip: Option<Skip>,
    },
    View {
        view: View,
        rtt_ms: u64,
        received: Instant,
        listener: Option<u32>,
    },
    Problem {
        message: &'static str,
        terminal: bool,
    },
}
/// Pause between ordinary updates.
const CYCLE: Duration = Duration::from_secs(1);
/// Quiet time after any publish. The relay refuses two within 100 ms.
const PUBLISH_GAP: Duration = Duration::from_millis(250);
/// Early publishes start at most this often, however fast the host acts.
const URGENT_GAP: Duration = Duration::from_millis(500);
/// A position this far from where playback should be is a seek, not drift.
const SEEK_MS: u64 = 700;
/// The relay forgets a silent guest after 30 s and a silent room after 120 s.
/// Retrying beyond that cannot bring either back.
const GUEST_PATIENCE: Duration = Duration::from_secs(30);
const HOST_PATIENCE: Duration = Duration::from_secs(110);

struct Frame {
    timeline: Timeline,
    sampled: Instant,
    /// Guests should hear about this before the next ordinary update. Kept
    /// when a newer frame replaces this one, so a burst sends its last state.
    urgent: bool,
}
/// What the previous frame promised, to tell host actions from playing on.
struct Seen {
    timeline: Timeline,
    at: Instant,
}
impl Seen {
    fn acted(&self, next: &Timeline, now: Instant) -> bool {
        let last = &self.timeline;
        let mut expected = last.position_ms;
        if !last.paused && !last.loading {
            expected = expected.saturating_add((now - self.at).as_millis() as u64);
        }
        last.play_id != next.play_id
            || last.paused != next.paused
            || last.loading != next.loading
            || last.index != next.index
            || expected.abs_diff(next.position_ms) > SEEK_MS
            || last.queue != next.queue
    }
}
/// Rides out lost connections for as long as the relay keeps our place.
struct Patience {
    limit: Duration,
    good: Instant,
    failing: bool,
}
impl Patience {
    fn new(limit: Duration, now: Instant) -> Self {
        Self {
            limit,
            good: now,
            failing: false,
        }
    }
    fn succeeded(&mut self, now: Instant) {
        self.good = now;
        self.failing = false;
    }
    /// How long to wait before the next attempt, or `None` to give up.
    /// `took` is how long the failed attempt lasted.
    fn failed(&mut self, error: Error, took: Duration, now: Instant) -> Option<Duration> {
        if now.saturating_duration_since(self.good) >= self.limit {
            return None;
        }
        // One refused or reset connection needs no pause. A busy relay does,
        // and so does a silent one: an attempt just before it returns would
        // spend its whole timeout.
        let first = !std::mem::replace(&mut self.failing, true);
        Some(if first && error == Error::Transport && took < CYCLE {
            Duration::ZERO
        } else {
            CYCLE
        })
    }
}
struct Shared {
    stop: AtomicBool,
    dirty: AtomicBool,
    frame: Mutex<Option<Frame>>,
    event: Mutex<Option<Event>>,
    admin: Mutex<VecDeque<Admin>>,
    enqueue: Mutex<VecDeque<VideoId>>,
    skip: Mutex<Option<Skip>>,
    notice: Mutex<Option<&'static str>>,
    wake: Condvar,
}
impl Shared {
    fn stopped(&self) -> bool {
        self.stop.load(Ordering::Acquire)
    }
    fn event(&self, event: Event) {
        if let Ok(mut slot) = self.event.lock() {
            *slot = Some(event);
        }
    }
    /// Takes the lock the worker waits on, so a wake cannot fall between its
    /// last check and its sleep. The worker never holds it during a request.
    fn wake(&self) {
        let _frame = self.frame.lock();
        self.wake.notify_all();
    }
    fn wait(&self) {
        let until = Instant::now() + CYCLE;
        self.wait_until(until, until);
    }
    /// Sleep until `until`, a command or leaving. An urgent frame ends the
    /// sleep too, but not before `urgent_from`.
    fn wait_until(&self, until: Instant, urgent_from: Instant) {
        let Ok(mut frame) = self.frame.lock() else {
            return;
        };
        while !self.stopped() && !self.dirty.swap(false, Ordering::AcqRel) {
            let end = if frame.as_ref().is_some_and(|frame| frame.urgent) {
                until.min(urgent_from)
            } else {
                until
            };
            let left = end.saturating_duration_since(Instant::now());
            if left.is_zero() {
                return;
            }
            match self.wake.wait_timeout(frame, left) {
                Ok((next, _)) => frame = next,
                Err(_) => return,
            }
        }
    }
}
pub struct Session {
    shared: Arc<Shared>,
    worker: Option<JoinHandle<()>>,
    seen: RefCell<Option<Seen>>,
}
impl Session {
    pub fn start(start: Start) -> Result<Self, &'static str> {
        let shared = Arc::new(Shared {
            stop: AtomicBool::new(false),
            dirty: AtomicBool::new(false),
            frame: Mutex::new(None),
            event: Mutex::new(None),
            admin: Mutex::new(VecDeque::new()),
            enqueue: Mutex::new(VecDeque::new()),
            skip: Mutex::new(None),
            notice: Mutex::new(None),
            wake: Condvar::new(),
        });
        let worker_state = shared.clone();
        let worker = thread::Builder::new()
            .name("tide-jam".into())
            .spawn(move || {
                let result = match start {
                    Start::Host {
                        endpoint,
                        operator,
                        invite,
                        timeline,
                    } => host(
                        &worker_state,
                        &endpoint,
                        operator.as_deref(),
                        Some(&invite),
                        timeline,
                        false,
                    ),
                    Start::Guest { invite } => guest(&worker_state, &invite),
                    Start::HostCode { endpoint, timeline } => {
                        host(&worker_state, &endpoint, None, None, timeline, true)
                    }
                    Start::GuestCode { code } => {
                        let short = Zeroizing::new(code.trim().to_ascii_uppercase());
                        if valid_short_code(&short) {
                            follow_code(&worker_state, &short)
                        } else {
                            Invite::from_code(&code)
                                .and_then(|invite| follow(&worker_state, invite))
                        }
                    }
                };
                if let Err(message) = result {
                    worker_state.event(Event::Problem {
                        message,
                        terminal: true,
                    });
                }
            })
            .map_err(|_| "Could not start Jam networking")?;
        Ok(Self {
            shared,
            worker: Some(worker),
            seen: RefCell::new(None),
        })
    }
    /// Called on every UI tick. Only a host action wakes the worker early.
    pub fn publish(&self, timeline: Timeline) {
        let sampled = Instant::now();
        let mut seen = self.seen.borrow_mut();
        let acted = seen
            .as_ref()
            .is_some_and(|seen| seen.acted(&timeline, sampled));
        match seen.as_mut() {
            // Do not copy a long queue every tick for a moved position.
            Some(seen) if !acted => {
                seen.timeline.position_ms = timeline.position_ms;
                seen.at = sampled;
            }
            _ => {
                *seen = Some(Seen {
                    timeline: timeline.clone(),
                    at: sampled,
                })
            }
        }
        if let Ok(mut frame) = self.shared.frame.lock() {
            let urgent = acted || frame.as_ref().is_some_and(|frame| frame.urgent);
            *frame = Some(Frame {
                timeline,
                sampled,
                urgent,
            });
            if acted {
                self.shared.wake.notify_all();
            }
        }
    }
    pub fn take_event(&self) -> Option<Event> {
        self.shared.event.lock().ok()?.take()
    }
    pub fn admin(&self, command: Admin) -> bool {
        if self.shared.stopped() || self.finished() {
            return false;
        }
        let Ok(mut commands) = self.shared.admin.lock() else {
            return false;
        };
        if commands.contains(&command) {
            return true;
        }
        if commands.len() >= 40 {
            return false;
        }
        commands.push_back(command);
        self.shared.dirty.store(true, Ordering::Release);
        self.shared.wake();
        true
    }
    pub fn enqueue(&self, video: VideoId) -> bool {
        if self.shared.stopped() || self.finished() {
            return false;
        }
        let Ok(mut queue) = self.shared.enqueue.lock() else {
            return false;
        };
        if queue.len() >= 5 {
            return false;
        }
        queue.push_back(video);
        self.shared.dirty.store(true, Ordering::Release);
        self.shared.wake();
        true
    }
    pub fn request_skip(&self, skip: Skip) -> bool {
        if self.shared.stopped() || self.finished() {
            return false;
        }
        let Ok(mut pending) = self.shared.skip.lock() else {
            return false;
        };
        if pending.is_some() {
            return false;
        }
        *pending = Some(skip);
        self.shared.dirty.store(true, Ordering::Release);
        self.shared.wake();
        true
    }
    pub fn take_notice(&self) -> Option<&'static str> {
        self.shared.notice.lock().ok()?.take()
    }
    pub fn cancel(&self) {
        self.shared.stop.store(true, Ordering::Release);
        self.shared.wake();
    }
    pub fn finished(&self) -> bool {
        self.worker
            .as_ref()
            .is_none_or(|worker| worker.is_finished())
    }
}
impl Drop for Session {
    fn drop(&mut self) {
        self.cancel();
        if let Some(worker) = self.worker.take() {
            let _ = worker.join();
        }
    }
}
fn read_private(path: &Path, limit: usize) -> Result<Zeroizing<Vec<u8>>, &'static str> {
    tide_jam_lab::files::read_private(path, limit)
}
fn operator(path: &Path) -> Result<Secret, &'static str> {
    if !path.to_string_lossy().ends_with(".jam-operator-key") {
        return Err("Select a .jam-operator-key file");
    }
    let bytes = read_private(path, 66)?;
    Secret::parse(
        std::str::from_utf8(&bytes)
            .map_err(|_| "Invalid operator key file")?
            .trim_end_matches(['\r', '\n']),
    )
}
fn write_invite(path: &Path, invite: &Invite) -> Result<(), &'static str> {
    tide_jam_lab::files::check_private_path(path)?;
    if !path.to_string_lossy().ends_with(".jam-invite.json") {
        return Err("Save the invite as .jam-invite.json");
    }
    let mut options = fs::OpenOptions::new();
    options.write(true).create_new(true);
    #[cfg(unix)]
    {
        use std::os::unix::fs::OpenOptionsExt;
        options.mode(0o600);
    }
    let mut file = options
        .open(path)
        .map_err(|_| "Cannot save invite; choose a new private filename")?;
    let bytes = tide_jam_lab::client::encode(invite).map_err(|_| "Cannot encode Jam invite")?;
    if file
        .write_all(&bytes)
        .and_then(|_| file.sync_all())
        .is_err()
    {
        drop(file);
        let _ = fs::remove_file(path);
        return Err("Cannot write Jam invite");
    }
    Ok(())
}
struct Hosted<'a> {
    client: &'a Client,
    room: Created,
}
impl Drop for Hosted<'_> {
    fn drop(&mut self) {
        let _ = self.client.close(&self.room.room, &self.room.host);
    }
}
struct Membership<'a> {
    client: &'a Client,
    room: String,
    token: Secret,
}
impl Drop for Membership<'_> {
    fn drop(&mut self) {
        let _ = self.client.leave(&self.room, &self.token);
    }
}
fn wake_relay(shared: &Shared, client: &Client) -> Result<bool, &'static str> {
    if !client.needs_wakeup() {
        return Ok(!shared.stopped());
    }
    let began = Instant::now();
    shared.event(Event::Problem {
        message: "Starting the free Jam server; this can take about a minute",
        terminal: false,
    });
    while !shared.stopped() && began.elapsed() < Duration::from_secs(90) {
        if client.ready().is_ok() {
            return Ok(!shared.stopped());
        }
        shared.wait();
    }
    if shared.stopped() {
        Ok(false)
    } else {
        Err("Jam server did not start in time; retry shortly")
    }
}
/// Sends the host's timeline. One worker sends every update in turn with a
/// rising revision, so guests can never move back to an older state.
struct Publisher<'a> {
    shared: &'a Shared,
    room: &'a Hosted<'a>,
    timeline: Timeline,
    sampled: Instant,
    revision: u64,
    /// Earliest time for the next publish of any kind.
    clear: Instant,
    /// Earliest time for the next early publish.
    urgent_from: Instant,
    retry: Instant,
    patience: Patience,
}
impl Publisher<'_> {
    /// Whether the relay has the latest state. `Err` ends the Jam.
    fn send(&mut self) -> Result<bool, &'static str> {
        let mut urgent = false;
        if let Some(frame) = self
            .shared
            .frame
            .lock()
            .map_err(|_| "Jam snapshot unavailable")?
            .take()
        {
            self.timeline = frame.timeline;
            self.sampled = frame.sampled;
            urgent = frame.urgent;
        }
        let mut outgoing = self.timeline.clone();
        self.revision = self
            .revision
            .checked_add(1)
            .ok_or("Jam revision limit reached")?;
        outgoing.revision = self.revision;
        let age = self.sampled.elapsed().as_millis() as u64;
        if age >= 2000 {
            outgoing.loading = true;
            outgoing.paused = true;
        } else if !outgoing.paused && !outgoing.loading {
            outgoing.position_ms = outgoing
                .position_ms
                .saturating_add(age)
                .min(MAX_POSITION_MS);
        }
        let began = Instant::now();
        let room = &self.room.room;
        let result = self.room.client.publish(&room.room, &room.host, &outgoing);
        let now = Instant::now();
        self.clear = now + PUBLISH_GAP;
        if urgent {
            self.urgent_from = began + URGENT_GAP;
        }
        match result {
            Ok(()) => {
                self.patience.succeeded(now);
                Ok(true)
            }
            Err(Error::Unavailable | Error::Invalid) => Err("Jam room closed or expired"),
            Err(error) => {
                self.retry = now
                    + self
                        .patience
                        .failed(error, now - began, now)
                        .ok_or("Jam relay unavailable after bounded retries")?;
                self.shared.event(Event::Problem {
                    message: "Jam connection interrupted; retrying",
                    terminal: false,
                });
                Ok(false)
            }
        }
    }
    fn urgent_at(&self) -> Instant {
        self.clear.max(self.urgent_from)
    }
    /// Called between the slower room reads, so a skip never queues behind
    /// all of them. `Ok(false)` means stop reading: leaving or disconnected.
    fn send_urgent(&mut self) -> Result<bool, &'static str> {
        if self.shared.stopped() {
            return Ok(false);
        }
        let waiting = self
            .shared
            .frame
            .lock()
            .map_err(|_| "Jam snapshot unavailable")?
            .as_ref()
            .is_some_and(|frame| frame.urgent);
        if waiting && Instant::now() >= self.urgent_at() {
            return self.send();
        }
        Ok(true)
    }
}
fn host(
    shared: &Shared,
    endpoint: &str,
    key: Option<&Path>,
    path: Option<&Path>,
    timeline: Timeline,
    shared_mode: bool,
) -> Result<(), &'static str> {
    timeline.validate()?;
    let endpoint = Endpoint::parse(endpoint)
        .map_err(|_| "Enter a canonical HTTPS relay or literal loopback address")?;
    let client = Client::new(endpoint.as_str()).map_err(|_| "Invalid Jam relay")?;
    let key = key.map(operator).transpose()?;
    if endpoint.is_remote() && key.is_none() && !shared_mode {
        return Err("HTTPS hosting requires the relay operator's key file");
    }
    if shared.stopped() {
        return Ok(());
    }
    if shared_mode && !wake_relay(shared, &client)? {
        return Ok(());
    }
    let created = match &key {
        Some(key) => client.create_with_key(key),
        None if shared_mode && endpoint.is_remote() => client.create_shared(),
        None => client.create(),
    }
    .map_err(|error| {
        if shared_mode && error == Error::Limited {
            "Free shared server full or rate-limited. Retry later, or use your own server under Advanced setup."
        } else if shared_mode {
            "Cannot create Jam; the server may be busy or its free allowance exhausted"
        } else {
            "Cannot create Jam; check the relay and operator key"
        }
    })?;
    drop(key);
    let room = Hosted {
        client: &client,
        room: created,
    };
    if shared.stopped() {
        return Ok(());
    }
    let mut invitation = Invite {
        endpoint: endpoint.as_str().into(),
        room: room.room.room.clone(),
        invite: room.room.invite.clone(),
    };
    if let Some(path) = path {
        write_invite(path, &invitation)?;
    }
    let mut invite_code = display_invite(&client, &room.room.host, &invitation)?;
    let now = Instant::now();
    let mut publisher = Publisher {
        shared,
        room: &room,
        timeline,
        sampled: now,
        revision: 0,
        clear: now,
        urgent_from: now,
        retry: now,
        patience: Patience::new(HOST_PATIENCE, now),
    };
    let mut read_at = now;
    let mut pending_admin: Option<(Admin, u8)> = None;
    while !shared.stopped() {
        let command = match pending_admin.take() {
            // Hold room controls until the relay answers again, instead of
            // using up their few attempts on a dead connection.
            pending if publisher.patience.failing => {
                pending_admin = pending;
                None
            }
            Some(command) => Some(command),
            None => shared
                .admin
                .lock()
                .map_err(|_| "Jam controls unavailable")?
                .pop_front()
                .map(|command| (command, 0)),
        };
        if let Some((command, attempt)) = command {
            // Show the outcome without waiting for the next ordinary update.
            read_at = Instant::now();
            let result = match command {
                Admin::Admission(open) => client
                    .set_admission(&room.room.room, &room.room.host, open)
                    .map(|_| None),
                Admin::RotateInvite => client
                    .rotate_invite(&room.room.room, &room.room.host)
                    .map(Some),
                Admin::Remove(id) => client
                    .remove_member(&room.room.room, &room.room.host, id)
                    .map(Some),
                Admin::Acknowledge(id) => client
                    .acknowledge(&room.room.room, &room.room.host, id)
                    .map(|_| None),
            };
            match result {
                Ok(Some(token)) => {
                    invitation.invite = token;
                    invite_code = display_invite(&client, &room.room.host, &invitation)?;
                }
                Ok(None) => {}
                Err(_) => {
                    if matches!(command, Admin::RotateInvite | Admin::Remove(_)) {
                        // Never restore a possibly revoked code to the clipboard UI.
                        invite_code = Zeroizing::new(String::new());
                    }
                    if attempt < 2 {
                        pending_admin = Some((command, attempt + 1));
                    }
                    shared.event(Event::Problem {
                        message: "Could not update room controls; retrying is bounded",
                        terminal: false,
                    });
                }
            }
        }
        // Right after an early publish the relay is current and would refuse
        // another one.
        let settled = !publisher.patience.failing && Instant::now() < publisher.clear;
        if !settled && !publisher.send()? {
            shared.wait_until(publisher.retry, publisher.urgent_at());
            continue;
        }
        if Instant::now() >= read_at {
            if let Some(event) = read_room(&mut publisher, &invite_code)? {
                shared.event(event);
                read_at = Instant::now() + CYCLE;
            }
        }
        let until = if publisher.patience.failing {
            publisher.retry
        } else {
            read_at
        };
        shared.wait_until(until, publisher.urgent_at());
    }
    Ok(())
}
/// The host reads guests, their skip and their songs. No authority comes from
/// them. `None` means an early publish failed or the host is leaving.
fn read_room(
    publisher: &mut Publisher<'_>,
    invite_code: &Zeroizing<String>,
) -> Result<Option<Event>, &'static str> {
    let client = publisher.room.client;
    let room = &publisher.room.room;
    if publisher.shared.stopped() {
        return Ok(None);
    }
    let Ok(view) = client.host_view(&room.room, &room.host) else {
        return Ok(Some(Event::Problem {
            message: "Jam hosted; guest count temporarily unavailable",
            terminal: false,
        }));
    };
    if !publisher.send_urgent()? {
        return Ok(None);
    }
    // Older relays do not implement collaborative queues.
    // That must not interrupt synchronized playback.
    let skip = client
        .skip_request(&room.room, &room.host)
        .unwrap_or_default();
    if !publisher.send_urgent()? {
        return Ok(None);
    }
    let requests = client.requests(&room.room, &room.host).unwrap_or_default();
    Ok(Some(Event::Hosting {
        guests: view.members.len(),
        invite_code: invite_code.clone(),
        members: view.members,
        open: view.open,
        skip,
        requests,
    }))
}
fn guest(shared: &Shared, path: &Path) -> Result<(), &'static str> {
    if !path.to_string_lossy().ends_with(".jam-invite.json") {
        return Err("Select a .jam-invite.json file");
    }
    let bytes = read_private(path, MAX_BODY)?;
    let invite: Invite = serde_json::from_slice(&bytes).map_err(|_| "Invalid Jam invite file")?;
    drop(bytes);
    follow(shared, invite)
}
fn display_invite(
    client: &Client,
    host: &Secret,
    invite: &Invite,
) -> Result<Zeroizing<String>, &'static str> {
    if invite.endpoint == SHARED_RELAY {
        if let Ok(code) = client.room_code(&invite.room, host) {
            return Ok(Zeroizing::new(code));
        }
    }
    invite.to_code()
}

fn follow_code(shared: &Shared, code: &str) -> Result<(), &'static str> {
    let client = Client::new(SHARED_RELAY).map_err(|_| "Shared Jam relay unavailable")?;
    if shared.stopped() || !wake_relay(shared, &client)? {
        return Ok(());
    }
    let joined = client.join_code(code).map_err(|error| match error {
        Error::Limited => "Too many join attempts. Wait a minute and try again.",
        _ => "Cannot join Jam. Check the code and ask the host if the room is open.",
    })?;
    follow_membership(
        shared,
        Membership {
            client: &client,
            room: joined.room,
            token: joined.member,
        },
    )
}

fn follow(shared: &Shared, invite: Invite) -> Result<(), &'static str> {
    let client = Client::new(&invite.endpoint)
        .map_err(|_| "Invite requires a canonical HTTPS relay or literal loopback address")?;
    if shared.stopped() {
        return Ok(());
    }
    if !wake_relay(shared, &client)? {
        return Ok(());
    }
    let joined = client
        .join(&invite)
        .map_err(|_| "Cannot join Jam; the invite may be expired or the room full")?;
    let membership = Membership {
        client: &client,
        room: invite.room,
        token: joined.member,
    };
    follow_membership(shared, membership)
}

fn follow_membership(shared: &Shared, membership: Membership<'_>) -> Result<(), &'static str> {
    let client = membership.client;
    let listener = client.listener_id(&membership.room, &membership.token).ok();
    let mut patience = Patience::new(GUEST_PATIENCE, Instant::now());
    while !shared.stopped() {
        let skip = shared
            .skip
            .lock()
            .map_err(|_| "Jam controls unavailable")?
            .take();
        if let Some(skip) = skip {
            let message = match client.request_skip(&membership.room, &membership.token, &skip) {
                Ok(()) => "Skip requested for everyone",
                Err(Error::Limited) => "Jam request limit reached. Wait before requesting another skip.",
                Err(_) => "Skip was not confirmed. The song may have changed, or the relay needs an update.",
            };
            if let Ok(mut notice) = shared.notice.lock() {
                *notice = Some(message);
            }
        }
        let video = shared
            .enqueue
            .lock()
            .map_err(|_| "Jam queue unavailable")?
            .pop_front();
        if let Some(video) = video {
            let message = match client.enqueue(&membership.room, &membership.token, video) {
                Ok(()) => "Song sent to the shared queue",
                Err(Error::Limited) => "Queue request limit reached. Wait before adding another song.",
                Err(_) => "Song addition was not confirmed. Check the queue before retrying; the host may need a newer build or the room may be busy.",
            };
            if let Ok(mut notice) = shared.notice.lock() {
                *notice = Some(message);
            }
        }
        let began = Instant::now();
        match client.poll(&membership.room, &membership.token) {
            Ok(view) => {
                patience.succeeded(Instant::now());
                shared.event(Event::View {
                    view,
                    rtt_ms: began.elapsed().as_millis() as u64,
                    received: Instant::now(),
                    listener,
                });
            }
            Err(Error::Unavailable | Error::Invalid) => {
                return Err("Jam closed, expired or returned invalid state")
            }
            Err(error) => {
                let pause = patience
                    .failed(error, began.elapsed(), Instant::now())
                    .ok_or("Jam disconnected after bounded retries")?;
                shared.event(Event::Problem {
                    message: "Jam connection interrupted; playback will pause",
                    terminal: false,
                });
                if pause.is_zero() {
                    continue;
                }
            }
        }
        shared.wait();
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::Read;
    use std::net::{TcpListener, TcpStream};

    struct Fixture {
        endpoint: String,
        invite: PathBuf,
        stop: Arc<AtomicBool>,
        removed: Arc<AtomicBool>,
        worker: Option<JoinHandle<()>>,
    }
    impl Fixture {
        fn start() -> Self {
            let listener = TcpListener::bind("127.0.0.1:0").unwrap();
            listener.set_nonblocking(true).unwrap();
            let endpoint = format!("http://{}", listener.local_addr().unwrap());
            let stop = Arc::new(AtomicBool::new(false));
            let removed = Arc::new(AtomicBool::new(false));
            let cancel = stop.clone();
            let observed_remove = removed.clone();
            let invite =
                std::env::temp_dir().join(format!("{}.jam-invite.json", room_id().unwrap()));
            let worker = thread::spawn(move || {
                let created = Created {
                    room: room_id().unwrap(),
                    host: Secret::random().unwrap(),
                    invite: Secret::random().unwrap(),
                };
                let member = Secret::random().unwrap();
                let mut state = None;
                let mut pending: Vec<QueueRequest> = Vec::new();
                let mut pending_skip: Option<Skip> = None;
                let mut request_id = 0;
                let deadline = Instant::now() + Duration::from_secs(8);
                while !cancel.load(Ordering::Acquire) && Instant::now() < deadline {
                    let mut socket = match listener.accept() {
                        Ok((socket, _)) => socket,
                        Err(error) if error.kind() == std::io::ErrorKind::WouldBlock => {
                            thread::sleep(Duration::from_millis(2));
                            continue;
                        }
                        Err(error) => panic!("synthetic listener failed: {error}"),
                    };
                    socket.set_nonblocking(false).unwrap();
                    socket
                        .set_read_timeout(Some(Duration::from_secs(2)))
                        .unwrap();
                    socket
                        .set_write_timeout(Some(Duration::from_secs(2)))
                        .unwrap();
                    let (head, body) = request(&mut socket);
                    assert!(head.contains("x-tide-jam-protocol: 1"));
                    let (status, body) = if head.starts_with("POST /v1/rooms HTTP") {
                        assert!(!head.to_lowercase().contains("authorization:"));
                        ("200 OK", serde_json::to_vec(&created).unwrap())
                    } else if head.starts_with("POST ") && head.contains("/join HTTP") {
                        (
                            "200 OK",
                            serde_json::to_vec(&Joined {
                                member: member.clone(),
                            })
                            .unwrap(),
                        )
                    } else if head.starts_with("POST ") && head.contains("/skip HTTP") {
                        let value: Skip = serde_json::from_slice(&body).unwrap();
                        assert!(state
                            .as_ref()
                            .is_some_and(|timeline| value.matches(timeline)));
                        pending_skip = Some(value);
                        ("204 No Content", vec![])
                    } else if head.starts_with("GET ") && head.contains("/skip HTTP") {
                        ("200 OK", serde_json::to_vec(&pending_skip).unwrap())
                    } else if head.starts_with("POST ") && head.contains("/requests HTTP") {
                        let value: Enqueue = serde_json::from_slice(&body).unwrap();
                        request_id += 1;
                        pending.push(QueueRequest {
                            id: request_id,
                            video: value.video,
                        });
                        ("204 No Content", vec![])
                    } else if head.starts_with("GET ") && head.contains("/requests HTTP") {
                        ("200 OK", serde_json::to_vec(&pending).unwrap())
                    } else if head.starts_with("DELETE ") && head.contains("/requests/") {
                        let id = head
                            .split("/requests/")
                            .nth(1)
                            .unwrap()
                            .split_whitespace()
                            .next()
                            .unwrap()
                            .parse::<u64>()
                            .unwrap();
                        pending.retain(|r| r.id != id);
                        ("204 No Content", vec![])
                    } else if head.starts_with("PUT ") {
                        let timeline: Timeline = serde_json::from_slice(&body).unwrap();
                        timeline.validate().unwrap();
                        if pending_skip
                            .as_ref()
                            .is_some_and(|skip| !skip.matches(&timeline))
                        {
                            pending_skip = None;
                        }
                        state = Some(timeline);
                        ("204 No Content", vec![])
                    } else if head.starts_with("GET ") && head.contains("/members HTTP") {
                        (
                            "200 OK",
                            serde_json::to_vec(&HostView {
                                members: vec![1],
                                open: true,
                            })
                            .unwrap(),
                        )
                    } else if head.starts_with("GET ") {
                        (
                            "200 OK",
                            serde_json::to_vec(&View {
                                timeline: state.clone(),
                                age_ms: 0,
                                members: 1,
                            })
                            .unwrap(),
                        )
                    } else if head.starts_with("DELETE ") {
                        observed_remove.store(true, Ordering::Release);
                        ("204 No Content", vec![])
                    } else {
                        panic!("unexpected synthetic request method");
                    };
                    write!(
                        socket,
                        "HTTP/1.1 {status}\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",
                        body.len()
                    )
                    .unwrap();
                    socket.write_all(&body).unwrap();
                }
            });
            Self {
                endpoint,
                invite,
                stop,
                removed,
                worker: Some(worker),
            }
        }
    }
    impl Drop for Fixture {
        fn drop(&mut self) {
            self.stop.store(true, Ordering::Release);
            self.worker.take().unwrap().join().unwrap();
            let _ = fs::remove_file(&self.invite);
        }
    }
    fn request(socket: &mut TcpStream) -> (String, Zeroizing<Vec<u8>>) {
        let mut head = Zeroizing::new(Vec::new());
        let mut byte = [0];
        while !head.ends_with(b"\r\n\r\n") {
            assert!(head.len() < 8192);
            socket.read_exact(&mut byte).unwrap();
            head.push(byte[0]);
        }
        let head = String::from_utf8(head.to_vec()).unwrap();
        let size = head
            .lines()
            .find_map(|line| {
                line.to_ascii_lowercase()
                    .strip_prefix("content-length: ")
                    .map(str::to_owned)
            })
            .map_or(0, |size| size.parse::<usize>().unwrap());
        assert!(size <= MAX_BODY);
        let mut body = Zeroizing::new(vec![0; size]);
        socket.read_exact(&mut body).unwrap();
        (head, body)
    }
    fn wait<T>(mut predicate: impl FnMut() -> Option<T>) -> T {
        let deadline = Instant::now() + Duration::from_secs(5);
        loop {
            if let Some(value) = predicate() {
                return value;
            }
            assert!(
                Instant::now() < deadline,
                "synthetic Jam worker deadline exceeded"
            );
            thread::sleep(Duration::from_millis(5));
        }
    }
    fn end(session: &Session) {
        let began = Instant::now();
        session.cancel();
        assert!(
            began.elapsed() < Duration::from_millis(100),
            "cancellation blocked the UI caller"
        );
        wait(|| session.finished().then_some(()));
    }
    #[test]
    fn guest_skip_worker_delivers_a_track_scoped_request_to_the_host() {
        let fixture = Fixture::start();
        let host = Session::start(Start::HostCode {
            endpoint: fixture.endpoint.clone(),
            timeline: Timeline {
                revision: 1,
                play_id: 1,
                queue: vec![VideoId::parse("fixture0001").unwrap()],
                index: 0,
                position_ms: 0,
                paused: true,
                loading: false,
            },
        })
        .unwrap();
        let code = wait(|| match host.take_event() {
            Some(Event::Hosting { invite_code, .. }) => Some(invite_code),
            _ => None,
        });
        let guest = Session::start(Start::GuestCode { code }).unwrap();
        let observed = wait(|| match guest.take_event() {
            Some(Event::View { view, .. }) => view.timeline,
            _ => None,
        });
        let skip = Skip {
            play_id: observed.play_id,
            video: observed.queue[observed.index].clone(),
        };
        assert!(guest.request_skip(skip.clone()));
        wait(|| match host.take_event() {
            Some(Event::Hosting {
                skip: Some(received),
                ..
            }) if received == skip => Some(()),
            _ => None,
        });
        end(&guest);
        end(&host);
    }
    #[test]
    fn guest_queue_worker_delivers_once_and_host_acknowledges_without_changing_timeline() {
        let fixture = Fixture::start();
        let host = Session::start(Start::HostCode {
            endpoint: fixture.endpoint.clone(),
            timeline: Timeline {
                revision: 1,
                play_id: 1,
                queue: vec![VideoId::parse("fixture0001").unwrap()],
                index: 0,
                position_ms: 0,
                paused: true,
                loading: false,
            },
        })
        .unwrap();
        let code = wait(|| match host.take_event() {
            Some(Event::Hosting { invite_code, .. }) => Some(invite_code),
            _ => None,
        });
        let guest = Session::start(Start::GuestCode { code }).unwrap();
        wait(|| match guest.take_event() {
            Some(Event::View { .. }) => Some(()),
            _ => None,
        });
        assert!(guest.enqueue(VideoId::parse("fixture0002").unwrap()));
        let id = wait(|| match host.take_event() {
            Some(Event::Hosting { requests, .. }) if !requests.is_empty() => {
                assert_eq!(requests.len(), 1);
                assert_eq!(requests[0].video.as_str(), "fixture0002");
                Some(requests[0].id)
            }
            _ => None,
        });
        assert!(host.admin(Admin::Acknowledge(id)));
        wait(|| match host.take_event() {
            Some(Event::Hosting { requests, .. }) if requests.is_empty() => Some(()),
            _ => None,
        });
        end(&guest);
        end(&host);
    }
    #[test]
    fn code_host_and_guest_exchange_state_without_reading_or_writing_invite_files() {
        let fixture = Fixture::start();
        let host = Session::start(Start::HostCode {
            endpoint: fixture.endpoint.clone(),
            timeline: Timeline {
                revision: 1,
                play_id: 42,
                queue: vec![VideoId::parse("fixture0001").unwrap()],
                index: 0,
                position_ms: 0,
                paused: true,
                loading: false,
            },
        })
        .unwrap();
        let code = wait(|| match host.take_event() {
            Some(Event::Hosting { invite_code, .. }) => Some(invite_code),
            Some(Event::Problem { message, .. }) => panic!("{message}"),
            _ => None,
        });
        assert!(
            !fixture.invite.exists(),
            "code hosting must not create an invite file"
        );
        let guest = Session::start(Start::GuestCode { code }).unwrap();
        wait(|| match guest.take_event() {
            Some(Event::View { view, .. }) if view.timeline.is_some() => Some(()),
            Some(Event::Problem { message, .. }) => panic!("{message}"),
            _ => None,
        });
        end(&guest);
        end(&host);
        assert!(!fixture.invite.exists());
        assert!(fixture.removed.load(Ordering::Acquire));
    }
    #[test]
    fn hosted_worker_saves_only_guest_invite_and_closes_without_blocking_cancellation() {
        let fixture = Fixture::start();
        let timeline = Timeline {
            revision: 1,
            play_id: 42,
            queue: vec![VideoId::parse("fixture0001").unwrap()],
            index: 0,
            position_ms: 0,
            paused: true,
            loading: false,
        };
        let session = Session::start(Start::Host {
            endpoint: fixture.endpoint.clone(),
            operator: None,
            invite: fixture.invite.clone(),
            timeline,
        })
        .unwrap();
        wait(|| match session.take_event() {
            Some(Event::Hosting { guests: 1, .. }) => Some(()),
            Some(Event::Problem { message, .. }) => panic!("{message}"),
            _ => None,
        });
        let bytes = read_private(&fixture.invite, MAX_BODY).unwrap();
        let invite: Invite = serde_json::from_slice(&bytes).unwrap();
        assert_eq!(invite.endpoint, fixture.endpoint);
        let keys = serde_json::from_slice::<serde_json::Value>(&bytes).unwrap();
        assert_eq!(keys.as_object().unwrap().len(), 3);
        assert!(keys.get("host").is_none() && keys.get("operator").is_none());
        end(&session);
        assert!(fixture.removed.load(Ordering::Acquire));
    }
    #[test]
    fn guest_worker_delivers_only_validated_views_and_leaves_its_membership() {
        let fixture = Fixture::start();
        write_invite(
            &fixture.invite,
            &Invite {
                endpoint: fixture.endpoint.clone(),
                room: room_id().unwrap(),
                invite: Secret::random().unwrap(),
            },
        )
        .unwrap();
        let session = Session::start(Start::Guest {
            invite: fixture.invite.clone(),
        })
        .unwrap();
        wait(|| match session.take_event() {
            Some(Event::View { view, .. }) => {
                view.validate().unwrap();
                Some(())
            }
            Some(Event::Problem { message, .. }) => panic!("{message}"),
            _ => None,
        });
        end(&session);
        assert!(fixture.removed.load(Ordering::Acquire));
    }

    /// A relay whose connection can be cut, recording every publish.
    struct Relay {
        endpoint: String,
        mode: Arc<Mutex<Mode>>,
        published: Arc<Mutex<Vec<(Instant, Timeline)>>>,
        requests: Arc<Mutex<Vec<String>>>,
        stop: Arc<AtomicBool>,
        worker: Option<JoinHandle<()>>,
    }
    #[derive(Clone, Copy, PartialEq)]
    enum Mode {
        Up,
        Cut,
        Answer(&'static str),
    }
    impl Relay {
        fn start(read_delay: Duration) -> Self {
            let listener = TcpListener::bind("127.0.0.1:0").unwrap();
            listener.set_nonblocking(true).unwrap();
            let mut relay = Self {
                endpoint: format!("http://{}", listener.local_addr().unwrap()),
                mode: Arc::new(Mutex::new(Mode::Up)),
                published: Arc::default(),
                requests: Arc::default(),
                stop: Arc::default(),
                worker: None,
            };
            let (mode, published) = (relay.mode.clone(), relay.published.clone());
            let (requests, stop) = (relay.requests.clone(), relay.stop.clone());
            relay.worker = Some(thread::spawn(move || {
                while !stop.load(Ordering::Acquire) {
                    let Ok((mut socket, _)) = listener.accept() else {
                        thread::sleep(Duration::from_millis(2));
                        continue;
                    };
                    let mode = *mode.lock().unwrap();
                    if mode == Mode::Cut {
                        continue;
                    }
                    socket.set_nonblocking(false).unwrap();
                    socket
                        .set_read_timeout(Some(Duration::from_secs(2)))
                        .unwrap();
                    let (head, body) = request(&mut socket);
                    let line = head.lines().next().unwrap().to_owned();
                    requests.lock().unwrap().push(line.clone());
                    let mut status = "200 OK";
                    let body = if line.starts_with("POST /v1/rooms HTTP") {
                        serde_json::to_vec(&Created {
                            room: room_id().unwrap(),
                            host: Secret::random().unwrap(),
                            invite: Secret::random().unwrap(),
                        })
                    } else if line.contains("/join HTTP") {
                        serde_json::to_vec(&Joined {
                            member: Secret::random().unwrap(),
                        })
                    } else if let Mode::Answer(answer) = mode {
                        status = answer;
                        Ok(vec![])
                    } else if line.starts_with("PUT ") && line.contains("/state HTTP") {
                        let timeline = serde_json::from_slice(&body).unwrap();
                        published.lock().unwrap().push((Instant::now(), timeline));
                        Ok(vec![])
                    } else if line.contains("/members HTTP") {
                        thread::sleep(read_delay);
                        serde_json::to_vec(&HostView {
                            members: vec![1],
                            open: true,
                        })
                    } else if line.contains("/skip HTTP") {
                        thread::sleep(read_delay);
                        serde_json::to_vec(&None::<Skip>)
                    } else if line.contains("/requests HTTP") {
                        thread::sleep(read_delay);
                        serde_json::to_vec::<[QueueRequest; 0]>(&[])
                    } else if line.contains("/state HTTP") {
                        serde_json::to_vec(&View {
                            timeline: published.lock().unwrap().last().map(|(_, t)| t.clone()),
                            age_ms: 0,
                            members: 1,
                        })
                    } else {
                        Ok(vec![])
                    }
                    .unwrap();
                    let _ = write!(
                        socket,
                        "HTTP/1.1 {status}\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",
                        body.len()
                    );
                    let _ = socket.write_all(&body);
                }
            }));
            relay
        }
        fn set(&self, mode: Mode) {
            *self.mode.lock().unwrap() = mode;
        }
        fn host(&self) -> (Session, Zeroizing<String>) {
            let host = Session::start(Start::HostCode {
                endpoint: self.endpoint.clone(),
                timeline: playing(1, 0),
            })
            .unwrap();
            host.publish(playing(1, 0));
            let code = wait(|| match host.take_event() {
                Some(Event::Hosting { invite_code, .. }) => Some(invite_code),
                _ => None,
            });
            (host, code)
        }
        fn published(&self) -> Vec<(Instant, Timeline)> {
            self.published.lock().unwrap().clone()
        }
        fn count(&self, path: &str) -> usize {
            let requests = self.requests.lock().unwrap();
            requests.iter().filter(|line| line.contains(path)).count()
        }
    }
    impl Drop for Relay {
        fn drop(&mut self) {
            self.stop.store(true, Ordering::Release);
            if let Some(worker) = self.worker.take() {
                let _ = worker.join();
            }
        }
    }
    fn playing(play_id: u64, position_ms: u64) -> Timeline {
        Timeline {
            revision: 1,
            play_id,
            queue: vec![VideoId::parse("fixture0001").unwrap()],
            index: 0,
            position_ms,
            paused: false,
            loading: false,
        }
    }
    #[test]
    fn a_host_skip_is_published_before_the_remaining_room_reads() {
        let relay = Relay::start(Duration::from_millis(400));
        let (host, _) = relay.host();
        let before = relay.count("/members HTTP");
        wait(|| (relay.count("/members HTTP") > before).then_some(()));
        // The relay is inside the member read and two more would follow.
        thread::sleep(Duration::from_millis(100));
        relay.requests.lock().unwrap().clear();
        host.publish(playing(2, 0));
        wait(|| (relay.published().last()?.1.play_id == 2).then_some(()));
        let requests = relay.requests.lock().unwrap().clone();
        assert!(requests[0].starts_with("PUT "), "{requests:?}");
        end(&host);
    }
    #[test]
    fn a_burst_of_host_changes_is_bounded_ordered_and_ends_on_the_last_state() {
        let relay = Relay::start(Duration::ZERO);
        let (host, _) = relay.host();
        let first = relay.published().len();
        let began = Instant::now();
        let mut play = 1;
        while began.elapsed() < Duration::from_secs(2) {
            play += 1;
            host.publish(playing(play, 0));
            thread::sleep(Duration::from_millis(10));
        }
        wait(|| (relay.published().last()?.1.play_id == play).then_some(()));
        let burst = relay.published().split_off(first);
        // Early publishes every half second plus at most the ordinary ones.
        assert!((3..=9).contains(&burst.len()), "{}", burst.len());
        for pair in burst.windows(2) {
            assert!(pair[1].1.revision > pair[0].1.revision);
            assert!(pair[1].1.play_id >= pair[0].1.play_id);
            assert!(pair[1].0 - pair[0].0 >= Duration::from_millis(150));
        }
        end(&host);
    }
    #[test]
    fn ordinary_playback_does_not_publish_early() {
        let relay = Relay::start(Duration::ZERO);
        let (host, _) = relay.host();
        let first = relay.published().len();
        let began = Instant::now();
        while began.elapsed() < Duration::from_secs(3) {
            host.publish(playing(1, began.elapsed().as_millis() as u64));
            thread::sleep(Duration::from_millis(50));
        }
        let sent = relay.published().len() - first;
        assert!((1..=3).contains(&sent), "{sent}");
        end(&host);
    }
    #[test]
    fn host_and_guest_survive_a_fast_failing_outage_and_resume() {
        let relay = Relay::start(Duration::ZERO);
        let (host, code) = relay.host();
        let guest = Session::start(Start::GuestCode { code }).unwrap();
        wait(|| matches!(guest.take_event(), Some(Event::View { .. })).then_some(()));
        relay.set(Mode::Cut);
        // Five refused attempts used to end the room after about four seconds.
        let began = Instant::now();
        while began.elapsed() < Duration::from_secs(6) {
            for session in [&host, &guest] {
                if let Some(Event::Problem { message, terminal }) = session.take_event() {
                    assert!(!terminal, "{message}");
                }
            }
            thread::sleep(Duration::from_millis(50));
        }
        // A song change and a room control made while away both arrive.
        host.publish(playing(7, 0));
        assert!(host.admin(Admin::Admission(false)));
        thread::sleep(Duration::from_millis(500));
        relay.set(Mode::Up);
        wait(|| match guest.take_event() {
            Some(Event::View { view, .. }) => (view.timeline?.play_id == 7).then_some(()),
            _ => None,
        });
        wait(|| matches!(host.take_event(), Some(Event::Hosting { .. })).then_some(()));
        wait(|| (relay.count("/admission HTTP") == 1).then_some(()));
        end(&guest);
        end(&host);
        assert_eq!(relay.count("DELETE /v1/rooms/"), 2);
        let requests = relay.requests.lock().unwrap();
        assert!(requests.last().unwrap().starts_with("DELETE /v1/rooms/"));
    }
    #[test]
    fn a_definite_answer_ends_the_jam_without_retrying() {
        for answer in ["404 Not Found", "403 Forbidden", "400 Bad Request"] {
            let relay = Relay::start(Duration::ZERO);
            let (host, code) = relay.host();
            let guest = Session::start(Start::GuestCode { code }).unwrap();
            wait(|| matches!(guest.take_event(), Some(Event::View { .. })).then_some(()));
            relay.set(Mode::Answer(answer));
            let began = Instant::now();
            while !(host.finished() && guest.finished()) {
                assert!(
                    began.elapsed() < Duration::from_secs(4),
                    "{answer}: host ended {}, guest ended {}, {:?}",
                    host.finished(),
                    guest.finished(),
                    relay.requests.lock().unwrap()
                );
                thread::sleep(Duration::from_millis(5));
            }
            for session in [&host, &guest] {
                assert!(matches!(
                    session.take_event(),
                    Some(Event::Problem { terminal: true, .. })
                ));
            }
        }
    }
    #[test]
    fn leaving_during_an_outage_does_not_wait_for_patience() {
        let relay = Relay::start(Duration::ZERO);
        let (host, _) = relay.host();
        relay.set(Mode::Cut);
        wait(|| matches!(host.take_event(), Some(Event::Problem { .. })).then_some(()));
        let began = Instant::now();
        end(&host);
        assert!(began.elapsed() < Duration::from_secs(1));
    }
    #[test]
    fn patience_retries_once_at_once_then_gives_up_when_the_relay_forgets_us() {
        let start = Instant::now();
        let limit = Duration::from_secs(30);
        let mut patience = Patience::new(limit, start);
        assert_eq!(
            patience.failed(Error::Transport, Duration::ZERO, start),
            Some(Duration::ZERO)
        );
        for _ in 0..20 {
            assert_eq!(
                patience.failed(Error::Transport, Duration::ZERO, start),
                Some(CYCLE)
            );
        }
        patience.succeeded(start);
        // A busy relay is never hurried.
        assert_eq!(
            patience.failed(Error::Limited, Duration::ZERO, start),
            Some(CYCLE)
        );
        patience.succeeded(start);
        // Neither is one that let the attempt time out.
        assert_eq!(patience.failed(Error::Transport, CYCLE, start), Some(CYCLE));
        let late = start + limit;
        assert_eq!(
            patience.failed(Error::Transport, Duration::ZERO, late),
            None
        );
    }
    #[test]
    fn only_host_actions_count_as_changes() {
        let at = Instant::now();
        let later = at + Duration::from_millis(250);
        let last = Seen {
            timeline: playing(1, 10_000),
            at,
        };
        assert!(!last.acted(&playing(1, 10_250), later));
        // A stall or a late sample is not a seek.
        assert!(!last.acted(&playing(1, 10_000), later));
        assert!(last.acted(&playing(1, 15_000), later));
        assert!(last.acted(&playing(1, 5_000), later));
        assert!(last.acted(&playing(2, 10_250), later));
        let mut next = playing(1, 10_250);
        next.queue.push(VideoId::parse("fixture0002").unwrap());
        assert!(last.acted(&next, later));
        let mut paused = playing(1, 10_000);
        paused.paused = true;
        assert!(last.acted(&paused, later));
        let last = Seen {
            timeline: paused.clone(),
            at,
        };
        assert!(!last.acted(&paused, at + Duration::from_secs(60)));
    }

    #[cfg(windows)]
    #[test]
    #[ignore = "Isolated named-pipe file-input probe; never use a real private file"]
    fn private_pipe_input_does_not_block_cancellation() {
        let path = PathBuf::from(std::env::var_os("JAM_PRIVATE_PIPE_PROBE").unwrap());
        assert!(path
            .to_string_lossy()
            .starts_with(r"\\.\pipe\tide-jam-input-probe-"));
        let session = Session::start(Start::Guest { invite: path }).unwrap();
        assert!(matches!(
            wait(|| session.take_event()),
            Event::Problem { terminal: true, .. }
        ));
        session.cancel();
        let began = Instant::now();
        drop(session);
        assert!(began.elapsed() < Duration::from_secs(1));
    }
}
