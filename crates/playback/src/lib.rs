use std::collections::HashMap;
use std::env;
use std::ffi::OsString;
use std::fs;
use std::io;
use std::path::{Path, PathBuf};
#[cfg(windows)]
use std::process::Child;
use std::process::{Command, Stdio};
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Mutex, OnceLock, RwLock};
use std::thread;
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

use serde_json::{json, Value};
use tide_core::{PlaybackCommand, PlaybackSnapshot};
use tokio::io::{AsyncBufRead, AsyncBufReadExt, AsyncWrite, AsyncWriteExt, BufReader, WriteHalf};
use tokio::sync::{mpsc, watch};
use url::Url;

mod audio_options;
#[cfg(any(windows, unix))]
mod capture;
use audio_options::FADE_IN_SECONDS;
pub use audio_options::{fade_gain, AudioOptions, EQUALIZER_PRESETS, SILENT_GAIN_DB};
mod cookie_updates;
mod prefetch;
pub use cookie_updates::CookieUpdate;
use cookie_updates::CookieUpdates;
pub use prefetch::PreparedStream;
#[cfg(any(windows, unix))]
mod recovery;
use prefetch::Preparation;

#[cfg(windows)]
mod owned_process;
#[cfg(windows)]
pub use owned_process::OwnedProcess;

const COMMAND_CAPACITY: usize = 64;
const IPC_EVENT_CAPACITY: usize = 256;
const MAX_SOURCE_BYTES: usize = 8 * 1024;
const MAX_IPC_LINE_BYTES: usize = 256 * 1024;
const IPC_CONNECT_TIMEOUT: Duration = Duration::from_secs(5);
const SHUTDOWN_GRACE: Duration = Duration::from_millis(900);
const IPC_WRITE_TIMEOUT: Duration = Duration::from_millis(500);
static PIPE_COUNTER: AtomicU64 = AtomicU64::new(1);

/// A cheap, thread-safe view of playback state.
///
/// The mpv process is started on the first `Load` command and is owned by the
/// worker. Dropping this handle asks the worker to quit and joins it, so an
/// owned mpv process cannot outlive the handle.
pub struct PlaybackHandle {
    command_tx: mpsc::Sender<WorkerCommand>,
    shutdown_tx: watch::Sender<bool>,
    shutdown_requested: Arc<AtomicBool>,
    desired_generation: Arc<AtomicU64>,
    supersede_epoch: Arc<AtomicU64>,
    desired_volume: Arc<AtomicU64>,
    audio_options: Arc<Mutex<AudioOptions>>,
    intent: Arc<Mutex<PlaybackIntent>>,
    snapshot: Arc<RwLock<PlaybackSnapshot>>,
    send_gate: Arc<Mutex<()>>,
    worker: Option<thread::JoinHandle<()>>,
    yt_dlp_available: bool,
    preparation: Arc<Preparation>,
    cookie_updates: Arc<CookieUpdates>,
    precise_position: Arc<AtomicBool>,
    #[cfg(any(windows, unix))]
    runtimes: RuntimePaths,
    coalesced: Arc<CoalescedFlags>,
    wake_callback: WakeCallback,
}

type WakeCallback = Arc<Mutex<Option<Arc<dyn Fn() + Send + Sync>>>>;

#[derive(Default)]
struct CoalescedFlags {
    volume: AtomicBool,
    seek: AtomicBool,
    paused: AtomicBool,
    audio: AtomicBool,
}

/// Start the native playback worker. mpv is located at runtime but is not
/// launched until the first real track is loaded.
#[cfg(any(windows, unix))]
pub fn start() -> Result<PlaybackHandle, String> {
    start_with_cookie_file(None)
}

/// Use a caller-owned, private cookie lease for signed-in YouTube playback.
/// The caller must keep it alive until this handle and its helpers are dropped.
#[cfg(any(windows, unix))]
pub fn start_with_cookie_file(cookies: Option<PathBuf>) -> Result<PlaybackHandle, String> {
    start_with_account(cookies, 0)
}

#[cfg(any(windows, unix))]
pub fn start_with_account(
    cookies: Option<PathBuf>,
    account_index: u32,
) -> Result<PlaybackHandle, String> {
    start_with_output(cookies, account_index, false)
}

/// Explicit synthetic local benchmark sink; never used by ordinary playback.
#[cfg(any(windows, unix))]
pub fn start_local_benchmark() -> Result<PlaybackHandle, String> {
    start_with_output(None, 0, true)
}

/// Run a synthetic account handoff with the same native playback engine but no audio device.
#[cfg(any(windows, unix))]
pub fn start_connection_probe(
    cookies: Option<PathBuf>,
    account_index: u32,
) -> Result<PlaybackHandle, String> {
    start_with_output(cookies, account_index, true)
}

#[cfg(any(windows, unix))]
fn start_with_output(
    cookies: Option<PathBuf>,
    account_index: u32,
    null_output: bool,
) -> Result<PlaybackHandle, String> {
    if account_index > 9 {
        return Err("Invalid signed-in account selection".into());
    }
    if cookies.as_ref().is_some_and(|path| !path.is_file()) {
        return Err("The signed-in session file is unavailable. Reconnect your account.".into());
    }
    let mut runtimes = RuntimePaths::discover()?;
    runtimes.cookies = cookies;
    runtimes.account_index = account_index;
    runtimes.null_output = null_output;
    start_runtime(runtimes)
}

/// Run the real mpv clock/IPC against a null audio sink on headless test hosts.
/// No account input, runtime environment switch or network option can enable it.
#[cfg(all(any(windows, unix), feature = "jam-lab-null-audio"))]
pub fn start_null_audio_for_lab() -> Result<PlaybackHandle, String> {
    let mut runtimes = RuntimePaths::discover()?;
    runtimes.null_audio_for_lab = true;
    start_runtime(runtimes)
}

#[cfg(any(windows, unix))]
fn start_runtime(runtimes: RuntimePaths) -> Result<PlaybackHandle, String> {
    let yt_dlp_available = runtimes.yt_dlp.is_some();
    let runtime = tokio::runtime::Builder::new_current_thread()
        .enable_io()
        .enable_time()
        .build()
        .map_err(|error| format!("Could not initialize the playback worker: {error}"))?;

    let (command_tx, command_rx) = mpsc::channel(COMMAND_CAPACITY);
    let (shutdown_tx, shutdown_rx) = watch::channel(false);
    let snapshot = Arc::new(RwLock::new(PlaybackSnapshot {
        volume: 100.0,
        paused: true,
        ..PlaybackSnapshot::default()
    }));
    let desired_generation = Arc::new(AtomicU64::new(0));
    let supersede_epoch = Arc::new(AtomicU64::new(0));
    let audio_options = Arc::new(Mutex::new(AudioOptions::default()));
    let desired_volume = Arc::new(AtomicU64::new(100.0_f64.to_bits()));
    let intent = Arc::new(Mutex::new(PlaybackIntent::default()));
    let shutdown_requested = Arc::new(AtomicBool::new(false));
    let send_gate = Arc::new(Mutex::new(()));
    let (preparation, preparation_rx) = Preparation::new();
    let cookie_updates = Arc::new(CookieUpdates::default());
    let precise_position = Arc::new(AtomicBool::new(false));
    let coalesced = Arc::new(CoalescedFlags::default());
    let wake_callback: WakeCallback = Arc::new(Mutex::new(None));
    let handle_runtimes = runtimes.clone();

    let worker_snapshot = Arc::clone(&snapshot);
    let worker_generation = Arc::clone(&desired_generation);
    let worker_epoch = Arc::clone(&supersede_epoch);
    let worker_gate = Arc::clone(&send_gate);
    let worker_volume = Arc::clone(&desired_volume);
    let worker_audio_options = Arc::clone(&audio_options);
    let worker_intent = Arc::clone(&intent);
    let worker_preparation = Arc::clone(&preparation);
    let worker_cookie_updates = Arc::clone(&cookie_updates);
    let worker_precise_position = Arc::clone(&precise_position);
    let worker_coalesced = Arc::clone(&coalesced);
    let worker_wake = Arc::clone(&wake_callback);
    let worker = thread::Builder::new()
        .name("tide-playback".into())
        .spawn(move || {
            runtime.block_on(run_worker(
                runtimes,
                command_rx,
                shutdown_rx,
                worker_snapshot,
                WorkerControls {
                    desired_generation: worker_generation,
                    supersede_epoch: worker_epoch,
                    send_gate: worker_gate,
                    desired_volume: worker_volume,
                    audio_options: worker_audio_options,
                    intent: worker_intent,
                    preparation: worker_preparation,
                    preparation_rx,
                    cookie_updates: worker_cookie_updates,
                    precise_position: worker_precise_position,
                    coalesced: worker_coalesced,
                    wake_callback: worker_wake,
                },
            ));
        })
        .map_err(|error| format!("Could not start the playback worker: {error}"))?;

    Ok(PlaybackHandle {
        command_tx,
        shutdown_tx,
        shutdown_requested,
        desired_generation,
        supersede_epoch,
        desired_volume,
        audio_options,
        intent,
        snapshot,
        send_gate,
        worker: Some(worker),
        yt_dlp_available,
        preparation,
        cookie_updates,
        precise_position,
        runtimes: handle_runtimes,
        coalesced,
        wake_callback,
    })
}

#[cfg(not(any(windows, unix)))]
pub fn start() -> Result<PlaybackHandle, String> {
    Err("The native mpv named-pipe backend is currently supported on Windows only.".into())
}

#[cfg(not(any(windows, unix)))]
pub fn start_with_cookie_file(_: Option<PathBuf>) -> Result<PlaybackHandle, String> {
    start()
}
#[cfg(not(any(windows, unix)))]
pub fn start_with_account(_: Option<PathBuf>, _: u32) -> Result<PlaybackHandle, String> {
    start()
}
#[cfg(not(any(windows, unix)))]
pub fn start_local_benchmark() -> Result<PlaybackHandle, String> {
    start()
}

#[cfg(not(any(windows, unix)))]
pub fn start_connection_probe(_: Option<PathBuf>, _: u32) -> Result<PlaybackHandle, String> {
    start()
}

impl PlaybackHandle {
    /// Register an optional lightweight waker invoked on track loaded/ended/error
    /// transitions so the UI reacts immediately instead of waiting for a timer.
    pub fn set_wake_callback(&self, callback: Option<Arc<dyn Fn() + Send + Sync>>) {
        *self.wake_callback.lock().unwrap_or_else(|p| p.into_inner()) = callback;
    }

    /// Start a standby playback handle reusing this handle's discovered runtime
    /// paths and cache directory, avoiding synchronous PATH/filesystem scans on
    /// the UI thread during crossfades.
    #[cfg(any(windows, unix))]
    pub fn start_standby(
        &self,
        cookies: Option<PathBuf>,
        account_index: u32,
    ) -> Result<PlaybackHandle, String> {
        if account_index > 9 {
            return Err("Invalid signed-in account selection".into());
        }
        if cookies.as_ref().is_some_and(|path| !path.is_file()) {
            return Err(
                "The signed-in session file is unavailable. Reconnect your account.".into(),
            );
        }
        let mut runtimes = self.runtimes.clone();
        runtimes.cookies = cookies;
        runtimes.account_index = account_index;
        runtimes.null_output = false;
        start_runtime(runtimes)
    }

    /// A fresh prefetched stream for `source` (e.g. to hand directly to a
    /// crossfade standby engine without re-running yt-dlp). It stays prepared
    /// here too, in case the crossfade is cancelled.
    pub fn take_prepared(&self, source: &str) -> Option<PreparedStream> {
        let validated = validate_source(source).ok()?;
        self.preparation.take_cached(&validated.source)
    }

    /// Take over the songs `other` can go back to without extracting them
    /// again, when this engine replaces it after a crossfade.
    #[cfg(any(windows, unix))]
    pub fn inherit_streams(&self, other: &PlaybackHandle) {
        // Addresses belong to the account that extracted them.
        if self.runtimes.cookies == other.runtimes.cookies
            && self.runtimes.account_index == other.runtimes.account_index
        {
            self.preparation.inherit(&other.preparation);
        }
    }

    #[cfg(not(any(windows, unix)))]
    pub fn inherit_streams(&self, _: &PlaybackHandle) {}

    /// Applies locally, including for Jam guests. Options survive worker recovery.
    pub fn configure_audio(&self, options: AudioOptions) -> Result<(), String> {
        if !options.valid() {
            return Err("Choose a valid audio output.".into());
        }
        let _gate = self.send_gate.lock().unwrap_or_else(|p| p.into_inner());
        if self.shutdown_requested.load(Ordering::Acquire) {
            return Err("Playback is shutting down.".into());
        }
        *self.audio_options.lock().unwrap_or_else(|p| p.into_inner()) = options;
        self.snapshot_write().audio_settings_error = false;
        if !self.coalesced.audio.swap(true, Ordering::AcqRel) {
            if let Err(error) = self.command_tx.try_send(WorkerCommand::ConfigureAudio) {
                self.coalesced.audio.store(false, Ordering::Release);
                return Err(command_queue_error(error));
            }
        }
        Ok(())
    }

    /// Queue a track and its initial position as one playback intent.
    pub fn load_at(&self, source: String, generation: u64, position: f64) -> Result<(), String> {
        self.load_internal(source, generation, position, None)
    }

    /// Queue a track with an already-prepared stream (e.g. transferred from the
    /// primary engine to a crossfade standby engine).
    pub fn load_prepared_at(
        &self,
        source: String,
        generation: u64,
        position: f64,
        prepared: PreparedStream,
    ) -> Result<(), String> {
        self.load_internal(source, generation, position, Some(prepared))
    }

    fn load_internal(
        &self,
        source: String,
        generation: u64,
        position: f64,
        supplied_prepared: Option<PreparedStream>,
    ) -> Result<(), String> {
        if !position.is_finite() || position < 0.0 {
            return Err("Start position must be a finite, non-negative number.".into());
        }
        let validated = validate_source(&source)?;
        if validated.is_youtube && !self.yt_dlp_available {
            return Err(
                format!("YouTube playback needs {}. Place it beside mpv in .tools/runtime or the app runtime directory, or add it to PATH.", runtime_binary_name("yt-dlp")),
            );
        }

        let _gate = self
            .send_gate
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        let previous_generation = self.desired_generation.load(Ordering::Acquire);
        if generation < previous_generation {
            return Err(format!(
                "Ignoring stale playback generation {generation}; generation {previous_generation} is already active."
            ));
        }

        if self.shutdown_requested.load(Ordering::Acquire) {
            return Err("The playback engine is shutting down.".into());
        }
        let epoch = next_epoch(self.supersede_epoch.load(Ordering::Acquire));
        let (prepared, promised) = if let Some(stream) = supplied_prepared {
            self.preparation.clear();
            self.preparation
                .keep(validated.source.clone(), stream.clone());
            (Some(stream), None)
        } else {
            match self.preparation.take_for(&validated.source) {
                prefetch::Taken::Ready(stream) => (Some(stream), None),
                prefetch::Taken::InFlight(token) => (None, Some(token)),
                prefetch::Taken::None => (None, None),
            }
        };
        if let Err(error) = self.command_tx.try_send(WorkerCommand::Load(PendingLoad {
            prepared,
            promised,
            source: validated.source,
            generation,
            epoch,
        })) {
            // No load will wait for it: don't leave the extraction promoted.
            if let Some(token) = promised {
                self.preparation.abandon(token);
            }
            return Err(command_queue_error(error));
        }

        self.supersede_epoch.store(epoch, Ordering::Release);
        self.desired_generation.store(generation, Ordering::Release);
        *self.intent.lock().unwrap_or_else(|p| p.into_inner()) = PlaybackIntent {
            epoch,
            paused: false,
            seek: (position > 0.0).then_some(position),
            seek_revision: u64::from(position > 0.0),
        };
        let mut snapshot = self.snapshot_write();
        snapshot.generation = generation;
        snapshot.position = position;
        snapshot.duration = 0.0;
        snapshot.paused = false;
        snapshot.loading = true;
        snapshot.ended = false;
        snapshot.error = None;
        snapshot.output_unavailable = false;
        snapshot.source_failure = None;
        clear_audio_details(&mut snapshot);
        snapshot.retry_attempt = 0;
        snapshot.title = None;
        Ok(())
    }

    /// Queue a playback command without waiting for mpv or network I/O.
    pub fn send(&self, command: PlaybackCommand) -> Result<(), String> {
        if self.shutdown_requested.load(Ordering::Acquire) {
            return Err("The playback engine is shutting down.".into());
        }

        match command {
            PlaybackCommand::Load { source, generation } => self.load_at(source, generation, 0.0),
            PlaybackCommand::Seek(seconds) => {
                if !seconds.is_finite() || seconds < 0.0 {
                    return Err("Seek position must be a finite, non-negative number.".into());
                }
                let _gate = self
                    .send_gate
                    .lock()
                    .unwrap_or_else(|poisoned| poisoned.into_inner());
                if self.shutdown_requested.load(Ordering::Acquire) {
                    return Err("The playback engine is shutting down.".into());
                }
                {
                    let mut intent = self.intent.lock().unwrap_or_else(|p| p.into_inner());
                    intent.seek = Some(seconds);
                    intent.seek_revision = next_epoch(intent.seek_revision);
                }
                self.snapshot_write().position = seconds;
                if !self.coalesced.seek.swap(true, Ordering::AcqRel) {
                    if let Err(error) = self.try_send(ActionCommand::Seek) {
                        self.coalesced.seek.store(false, Ordering::Release);
                        return Err(error);
                    }
                }
                Ok(())
            }
            PlaybackCommand::SetVolume(volume) => {
                if !volume.is_finite() || !(0.0..=100.0).contains(&volume) {
                    return Err("Volume must be a finite number from 0 to 100.".into());
                }
                let _gate = self
                    .send_gate
                    .lock()
                    .unwrap_or_else(|poisoned| poisoned.into_inner());
                if self.shutdown_requested.load(Ordering::Acquire) {
                    return Err("The playback engine is shutting down.".into());
                }
                self.desired_volume
                    .store(volume.to_bits(), Ordering::Release);
                self.snapshot_write().volume = volume;
                if !self.coalesced.volume.swap(true, Ordering::AcqRel) {
                    if let Err(error) = self
                        .command_tx
                        .try_send(WorkerCommand::Action {
                            epoch: self.supersede_epoch.load(Ordering::Acquire),
                            command: ActionCommand::SetVolume,
                        })
                        .map_err(command_queue_error)
                    {
                        self.coalesced.volume.store(false, Ordering::Release);
                        return Err(error);
                    }
                }
                Ok(())
            }
            PlaybackCommand::Stop => {
                let _gate = self
                    .send_gate
                    .lock()
                    .unwrap_or_else(|poisoned| poisoned.into_inner());
                if self.shutdown_requested.load(Ordering::Acquire) {
                    return Err("The playback engine is shutting down.".into());
                }
                let epoch = next_epoch(self.supersede_epoch.load(Ordering::Acquire));
                self.command_tx
                    .try_send(WorkerCommand::Stop { epoch })
                    .map_err(command_queue_error)?;
                self.supersede_epoch.store(epoch, Ordering::Release);
                self.preparation.clear();
                reset_snapshot(&mut self.snapshot_write());
                Ok(())
            }
            PlaybackCommand::SetPaused(paused) => {
                let _gate = self
                    .send_gate
                    .lock()
                    .unwrap_or_else(|poisoned| poisoned.into_inner());
                if self.shutdown_requested.load(Ordering::Acquire) {
                    return Err("The playback engine is shutting down.".into());
                }
                self.intent.lock().unwrap_or_else(|p| p.into_inner()).paused = paused;
                self.snapshot_write().paused = paused;
                if !self.coalesced.paused.swap(true, Ordering::AcqRel) {
                    if let Err(error) = self.try_send(ActionCommand::SetPaused) {
                        self.coalesced.paused.store(false, Ordering::Release);
                        return Err(error);
                    }
                }
                Ok(())
            }
            PlaybackCommand::TogglePause => {
                let _gate = self
                    .send_gate
                    .lock()
                    .unwrap_or_else(|poisoned| poisoned.into_inner());
                if self.shutdown_requested.load(Ordering::Acquire) {
                    return Err("The playback engine is shutting down.".into());
                }
                let paused = {
                    let mut intent = self.intent.lock().unwrap_or_else(|p| p.into_inner());
                    intent.paused = !intent.paused;
                    intent.paused
                };
                self.snapshot_write().paused = paused;
                if !self.coalesced.paused.swap(true, Ordering::AcqRel) {
                    if let Err(error) = self.try_send(ActionCommand::SetPaused) {
                        self.coalesced.paused.store(false, Ordering::Release);
                        return Err(error);
                    }
                }
                Ok(())
            }
            PlaybackCommand::Shutdown => {
                let _gate = self
                    .send_gate
                    .lock()
                    .unwrap_or_else(|poisoned| poisoned.into_inner());
                self.shutdown_requested.store(true, Ordering::Release);
                self.preparation.close();
                self.shutdown_tx.send_replace(true);
                Ok(())
            }
        }
    }

    /// Return a copy of the most recently observed playback state.
    pub fn snapshot(&self) -> PlaybackSnapshot {
        self.snapshot_read().clone()
    }

    /// Resolve at most one upcoming YouTube track while the current track plays.
    /// Repeated calls with the same source are cheap. No media is downloaded;
    /// stream URLs stay in memory briefly and failures use ordinary loading.
    /// Pass `None` when the queue has no upcoming song or changes account.
    pub fn prepare_next(&self, source: Option<&str>) -> Result<(), String> {
        if self.shutdown_requested.load(Ordering::Acquire) {
            return Err("The playback engine is shutting down.".into());
        }
        let source = source.map(validate_source).transpose()?;
        let _gate = self.send_gate.lock().unwrap_or_else(|p| p.into_inner());
        if self.shutdown_requested.load(Ordering::Acquire) {
            return Err("The playback engine is shutting down.".into());
        }
        self.preparation.set(
            source
                .filter(|s| s.is_youtube && self.yt_dlp_available)
                .map(|s| s.source),
        );
        Ok(())
    }

    /// Whether the requested upcoming track has a fresh, prepared stream.
    pub fn next_is_prepared(&self, source: &str) -> bool {
        validate_source(source).is_ok_and(|source| self.preparation.is_ready(&source.source))
    }

    /// Whether the extraction last requested for this track is still running.
    pub fn next_is_preparing(&self, source: &str) -> bool {
        validate_source(source).is_ok_and(|source| self.preparation.is_running(&source.source))
    }

    /// Report the playing position at mpv's full rate, as Jams need to keep
    /// listeners within a few hundred milliseconds. Otherwise the position is
    /// sampled only as often as the timeline needs, which saves CPU.
    pub fn set_precise_position(&self, precise: bool) {
        self.precise_position.store(precise, Ordering::Release);
    }

    /// Stop the worker and return the cookie changes it published on the way
    /// out. Dropping the handle instead would lose them, and with them a
    /// sign-in renewed during the last song.
    pub fn finish(self) -> Vec<CookieUpdate> {
        let updates = Arc::clone(&self.cookie_updates);
        drop(self);
        updates.take()
    }

    /// Drain at most four owned updates. Credential buffers zeroize on drop.
    pub fn take_cookie_updates(&self) -> Vec<CookieUpdate> {
        self.cookie_updates.take()
    }

    fn try_send(&self, command: ActionCommand) -> Result<(), String> {
        self.command_tx
            .try_send(WorkerCommand::Action {
                epoch: self.supersede_epoch.load(Ordering::Acquire),
                command,
            })
            .map_err(command_queue_error)
    }

    fn snapshot_read(&self) -> std::sync::RwLockReadGuard<'_, PlaybackSnapshot> {
        self.snapshot
            .read()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
    }

    fn snapshot_write(&self) -> std::sync::RwLockWriteGuard<'_, PlaybackSnapshot> {
        self.snapshot
            .write()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
    }
}

impl Drop for PlaybackHandle {
    fn drop(&mut self) {
        self.shutdown_requested.store(true, Ordering::Release);
        self.preparation.close();
        self.shutdown_tx.send_replace(true);
        if let Some(worker) = self.worker.take() {
            let _ = worker.join();
        }
    }
}

fn command_queue_error<T>(error: mpsc::error::TrySendError<T>) -> String {
    match error {
        mpsc::error::TrySendError::Full(_) => {
            "The playback command queue is full; try again shortly.".into()
        }
        mpsc::error::TrySendError::Closed(_) => {
            "The playback worker is no longer accepting commands.".into()
        }
    }
}

fn next_epoch(current: u64) -> u64 {
    current.wrapping_add(1).max(1)
}

enum WorkerCommand {
    ConfigureAudio,
    Load(PendingLoad),
    Stop {
        epoch: u64,
    },
    Action {
        epoch: u64,
        command: ActionCommand,
    },
    #[cfg(test)]
    ProbeTerminate(std::sync::mpsc::Sender<()>),
}

enum ActionCommand {
    SetPaused,
    Seek,
    SetVolume,
}

#[derive(Clone, Default)]
struct PlaybackIntent {
    epoch: u64,
    paused: bool,
    seek: Option<f64>,
    seek_revision: u64,
}

#[cfg(any(windows, unix))]
struct WorkerControls {
    desired_generation: Arc<AtomicU64>,
    supersede_epoch: Arc<AtomicU64>,
    desired_volume: Arc<AtomicU64>,
    audio_options: Arc<Mutex<AudioOptions>>,
    intent: Arc<Mutex<PlaybackIntent>>,
    send_gate: Arc<Mutex<()>>,
    preparation: Arc<Preparation>,
    preparation_rx: watch::Receiver<prefetch::Request>,
    cookie_updates: Arc<CookieUpdates>,
    precise_position: Arc<AtomicBool>,
    coalesced: Arc<CoalescedFlags>,
    wake_callback: WakeCallback,
}

#[derive(Clone, Debug)]
struct RuntimePaths {
    null_output: bool,
    cookies: Option<PathBuf>,
    account_index: u32,
    mpv: PathBuf,
    yt_dlp: Option<PathBuf>,
    child_path_cache: Arc<OnceLock<OsString>>,
    #[cfg(feature = "jam-lab-null-audio")]
    null_audio_for_lab: bool,
}

impl RuntimePaths {
    fn discover() -> Result<Self, String> {
        static DISCOVERED: OnceLock<(PathBuf, Option<PathBuf>)> = OnceLock::new();
        let (mpv, yt_dlp) = if let Some((mpv, yt_dlp)) = DISCOVERED.get() {
            if mpv.is_file() {
                (mpv.clone(), yt_dlp.clone())
            } else {
                let mpv = find_runtime_binary(runtime_binary_name("mpv")).ok_or_else(|| {
                    format!("{} was not found. Place it in the app runtime directory, .tools/runtime, or add it to PATH.", runtime_binary_name("mpv"))
                })?;
                (mpv, Self::discover_yt_dlp())
            }
        } else {
            let mpv = find_runtime_binary(runtime_binary_name("mpv")).ok_or_else(|| {
                format!("{} was not found. Place it in the app runtime directory, .tools/runtime, or add it to PATH.", runtime_binary_name("mpv"))
            })?;
            let yt_dlp = Self::discover_yt_dlp();
            let _ = DISCOVERED.set((mpv.clone(), yt_dlp.clone()));
            (mpv, yt_dlp)
        };
        Ok(Self {
            null_output: false,
            cookies: None,
            account_index: 0,
            mpv,
            yt_dlp,
            child_path_cache: Arc::new(OnceLock::new()),
            #[cfg(feature = "jam-lab-null-audio")]
            null_audio_for_lab: false,
        })
    }

    fn discover_yt_dlp() -> Option<PathBuf> {
        find_runtime_binary(runtime_binary_name("yt-dlp"))
    }
}

fn find_runtime_binary(name: &str) -> Option<PathBuf> {
    let directories = runtime_directories(
        env::var_os("TIDE_RUNTIME_DIR").map(PathBuf::from),
        env::current_exe().ok(),
        env::current_dir().ok(),
    );
    let path = env::var_os("PATH").unwrap_or_default();
    find_binary_in(name, directories.into_iter().chain(env::split_paths(&path)))
}
fn find_binary_in(name: &str, directories: impl IntoIterator<Item = PathBuf>) -> Option<PathBuf> {
    directories
        .into_iter()
        .map(|dir| dir.join(name))
        .find(|path| path.is_file())
        .map(|path| fs::canonicalize(&path).unwrap_or(path))
}
fn runtime_directories(
    runtime_dir: Option<PathBuf>,
    executable: Option<PathBuf>,
    current_dir: Option<PathBuf>,
) -> Vec<PathBuf> {
    let mut directories = Vec::new();
    if let Some(dir) = runtime_dir {
        directories.push(dir);
    }
    if let Some(executable) = executable {
        if let Some(exe_dir) = executable.parent() {
            #[cfg(windows)]
            {
                directories.push(exe_dir.join("tools"));
                directories.push(exe_dir.join(".tools/runtime"));
            }
            #[cfg(unix)]
            directories.push(exe_dir.join("../Resources/bin"));
            directories.push(exe_dir.to_path_buf());
            // Linux AppImage: usr/bin/tide-music -> usr/lib/tide-music/bin.
            #[cfg(target_os = "linux")]
            directories.push(exe_dir.join("../lib/tide-music/bin"));
            add_runtime_ancestors(exe_dir, &mut directories);
        }
    }
    if let Some(dir) = current_dir {
        add_runtime_ancestors(&dir, &mut directories);
    }
    #[cfg(unix)]
    directories.extend([
        PathBuf::from("/opt/homebrew/bin"),
        PathBuf::from("/usr/local/bin"),
    ]);
    directories
}

fn add_runtime_ancestors(start: &Path, directories: &mut Vec<PathBuf>) {
    for ancestor in start.ancestors().take(8) {
        directories.push(ancestor.join(".tools").join("runtime"));
    }
}

#[derive(Clone, Debug, PartialEq, Eq)]
struct ValidatedSource {
    source: String,
    is_youtube: bool,
}

/// Validate before adding a source to a persistent queue. This shares the
/// backend's scheme, credentials, control-character, and local-file checks.
pub fn validate_playback_source(source: &str) -> Result<String, String> {
    validate_source(source).map(|validated| validated.source)
}

fn validate_source(source: &str) -> Result<ValidatedSource, String> {
    let source = source.trim();
    if source.is_empty() {
        return Err("Choose a local file or an http/https URL.".into());
    }
    if source.len() > MAX_SOURCE_BYTES {
        return Err("The playback source is too long.".into());
    }
    if source.chars().any(char::is_control) {
        return Err("The playback source contains unsupported control characters.".into());
    }

    if source.contains("://") || source.starts_with("http:") || source.starts_with("https:") {
        let url = Url::parse(source).map_err(|_| "Enter a valid http/https URL.".to_owned())?;
        if url.scheme() != "http" && url.scheme() != "https" {
            return Err("Only http and https playback URLs are supported.".into());
        }
        if url.host_str().is_none() || !url.username().is_empty() || url.password().is_some() {
            return Err(
                "The URL must have a host and must not contain embedded credentials.".into(),
            );
        }
        let is_youtube = url.host_str().is_some_and(is_youtube_host);
        return Ok(ValidatedSource {
            source: url.to_string(),
            is_youtube,
        });
    }

    #[cfg(any(windows, unix))]
    if source.starts_with("\\\\") || source.starts_with("//") {
        return Err("Network shares are not accepted as local playback files.".into());
    }

    let path = PathBuf::from(source);
    if !path.is_file() {
        return Err("The local playback file does not exist or is not a regular file.".into());
    }
    let absolute_path = if path.is_absolute() {
        path
    } else {
        env::current_dir()
            .map_err(|error| format!("Could not resolve the local file path: {error}"))?
            .join(path)
    };
    Ok(ValidatedSource {
        source: absolute_path.to_string_lossy().into_owned(),
        is_youtube: false,
    })
}

fn is_youtube_host(host: &str) -> bool {
    host == "youtube.com"
        || host.ends_with(".youtube.com")
        || host == "youtu.be"
        || host.ends_with(".youtu.be")
}

#[cfg(windows)]
type IpcStream = tokio::net::windows::named_pipe::NamedPipeClient;
#[cfg(unix)]
type IpcStream = tokio::net::UnixStream;
#[cfg(any(windows, unix))]
type PipeWriter = WriteHalf<IpcStream>;
#[cfg(unix)]
mod unix;
#[cfg(unix)]
pub use unix::OwnedProcess;
#[cfg(unix)]
use unix::OwnedProcess as OwnedChild;

#[cfg(any(windows, unix))]
struct RunningPlayer {
    // Rust drops fields in declaration order: terminate/reap the owned process
    // and close its descendant job before deleting its private cookie snapshot.
    child: OwnedChild,
    _cookie_copy: Option<prefetch::CookieCopy>,
    cookie_updates: Arc<CookieUpdates>,
    account_index: u32,
    writer: PipeWriter,
    reader_task: tokio::task::JoinHandle<()>,
    session_id: u64,
    audio: PlayerAudio,
    last_sent_volume: f64,
}

#[cfg(any(windows, unix))]
struct PlayerAudio {
    options: Option<AudioOptions>,
    /// Level last sent to the fade filter.
    fade_gain: f64,
    /// Fade steps in a row that mpv could not take.
    fade_misses: u8,
    /// Exclusive mode last sent to mpv.
    exclusive: Option<bool>,
    /// Whether the listener wants playback paused. A new player starts
    /// paused until its first song is ready.
    paused: bool,
}

#[cfg(any(windows, unix))]
impl Default for PlayerAudio {
    fn default() -> Self {
        Self {
            options: None,
            fade_gain: 1.0,
            fade_misses: 0,
            exclusive: None,
            paused: true,
        }
    }
}

#[cfg(any(windows, unix))]
struct PlayerLaunch {
    session_id: u64,
    epoch: u64,
    cookie_updates: Arc<CookieUpdates>,
}

/// std::process::Child does not kill the child when dropped. This guard makes
/// even worker unwinding terminate and reap the owned mpv process.
#[cfg(windows)]
struct OwnedChild {
    process: Child,
    // Close after the child has been reaped; this also kills helper descendants.
    _job: OwnedJob,
}

#[cfg(windows)]
impl OwnedChild {
    fn try_wait(&mut self) -> io::Result<Option<std::process::ExitStatus>> {
        self.process.try_wait()
    }

    fn kill(&mut self) -> io::Result<()> {
        self.process.kill()
    }

    fn wait(&mut self) -> io::Result<std::process::ExitStatus> {
        self.process.wait()
    }

    fn terminate_tree(&mut self) -> io::Result<()> {
        self._job.terminate_and_wait()?;
        self.process.wait()?;
        Ok(())
    }
}

#[cfg(windows)]
impl Drop for OwnedChild {
    fn drop(&mut self) {
        if self.process.try_wait().ok().flatten().is_none() {
            let _ = self.process.kill();
            let _ = self.process.wait();
        }
    }
}

#[cfg(windows)]
struct OwnedJob(windows_sys::Win32::Foundation::HANDLE);

// SAFETY: A Win32 Job Object HANDLE is a process-wide kernel object handle
// with unique ownership in `OwnedJob`; transferring it across threads to
// terminate/close on a blocking pool thread is safe.
#[cfg(windows)]
unsafe impl Send for OwnedJob {}

#[cfg(windows)]
impl OwnedJob {
    fn terminate_and_wait(&self) -> io::Result<()> {
        use windows_sys::Win32::System::JobObjects::{
            JobObjectBasicAccountingInformation, QueryInformationJobObject, TerminateJobObject,
            JOBOBJECT_BASIC_ACCOUNTING_INFORMATION,
        };
        // SAFETY: live uniquely owned job handle and correctly sized writable
        // accounting structure. Only descendants of our owned task are killed.
        unsafe {
            if TerminateJobObject(self.0, 1) == 0 {
                return Err(io::Error::last_os_error());
            }
            let deadline = Instant::now() + SHUTDOWN_GRACE;
            loop {
                let mut info = JOBOBJECT_BASIC_ACCOUNTING_INFORMATION::default();
                if QueryInformationJobObject(
                    self.0,
                    JobObjectBasicAccountingInformation,
                    (&mut info as *mut JOBOBJECT_BASIC_ACCOUNTING_INFORMATION).cast(),
                    std::mem::size_of_val(&info) as u32,
                    std::ptr::null_mut(),
                ) == 0
                {
                    return Err(io::Error::last_os_error());
                }
                if info.ActiveProcesses == 0 {
                    return Ok(());
                }
                if Instant::now() >= deadline {
                    return Err(io::Error::new(
                        io::ErrorKind::TimedOut,
                        "Owned helper tree did not exit",
                    ));
                }
                std::thread::sleep(Duration::from_millis(10));
            }
        }
    }

    fn attach(process: &Child) -> io::Result<Self> {
        use std::os::windows::io::AsRawHandle;
        use windows_sys::Win32::System::JobObjects::{
            AssignProcessToJobObject, CreateJobObjectW, JobObjectExtendedLimitInformation,
            SetInformationJobObject, JOBOBJECT_EXTENDED_LIMIT_INFORMATION,
            JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE,
        };

        // SAFETY: Null security attributes create a non-inheritable, unnamed
        // job. All handles and structure pointers below remain valid for each
        // synchronous Win32 call. OwnedJob closes its unique handle once.
        unsafe {
            let handle = CreateJobObjectW(std::ptr::null(), std::ptr::null());
            if handle.is_null() {
                return Err(io::Error::last_os_error());
            }
            let job = Self(handle);
            let mut limits = JOBOBJECT_EXTENDED_LIMIT_INFORMATION::default();
            limits.BasicLimitInformation.LimitFlags = JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE;
            if SetInformationJobObject(
                job.0,
                JobObjectExtendedLimitInformation,
                (&limits as *const JOBOBJECT_EXTENDED_LIMIT_INFORMATION).cast(),
                std::mem::size_of_val(&limits) as u32,
            ) == 0
                || AssignProcessToJobObject(job.0, process.as_raw_handle()) == 0
            {
                return Err(io::Error::last_os_error());
            }
            Ok(job)
        }
    }
}

#[cfg(windows)]
impl Drop for OwnedJob {
    fn drop(&mut self) {
        // SAFETY: This is the unique handle returned by CreateJobObjectW.
        unsafe { windows_sys::Win32::Foundation::CloseHandle(self.0) };
    }
}

#[derive(Clone)]
struct PendingLoad {
    source: String,
    generation: u64,
    epoch: u64,
    prepared: Option<PreparedStream>,
    /// Token of the upcoming-song extraction already running for this source.
    promised: Option<u64>,
}

#[cfg(any(windows, unix))]
#[derive(Default)]
struct PlayerState {
    active_generation: Option<u64>,
    active_epoch: Option<u64>,
    active_entry_id: Option<u64>,
    awaiting_start: Option<u64>,
    next_request_id: i64,
    requests: HashMap<i64, RequestPurpose>,
    prepared_fallback: Option<PendingLoad>,
    last_load_used_ytdl: bool,
    /// The address mpv's extractor found, being read back.
    capture: Option<capture::Capture>,
    /// When mpv was given an address that has played before.
    replay_since: Option<Instant>,
    /// A new address was asked for because that one had not opened.
    replay_refreshed: bool,
}

#[cfg(any(windows, unix))]
enum RequestPurpose {
    Load { generation: u64, epoch: u64 },
}

#[cfg(any(windows, unix))]
enum IpcEvent {
    Line { session_id: u64, line: String },
    Closed { session_id: u64 },
}

#[cfg(any(windows, unix))]
fn notify_wake(wake: &Mutex<Option<Arc<dyn Fn() + Send + Sync>>>) {
    let cb = wake.lock().unwrap_or_else(|p| p.into_inner()).clone();
    if let Some(cb) = cb {
        cb();
    }
}

#[cfg(any(windows, unix))]
async fn retire_player(mut running: RunningPlayer, retired: &mut Vec<tokio::task::JoinHandle<()>>) {
    retired.retain(|h| !h.is_finished());
    let _ = tokio::time::timeout(
        Duration::from_millis(50),
        send_ipc_command(&mut running.writer, json!(["quit"]), None),
    )
    .await;
    running.reader_task.abort();
    let _ = (&mut running.reader_task).await;
    let RunningPlayer {
        mut child,
        mut _cookie_copy,
        cookie_updates,
        account_index,
        writer,
        ..
    } = running;
    drop(writer);
    retired.push(tokio::task::spawn_blocking(move || {
        let deadline = Instant::now() + SHUTDOWN_GRACE;
        let mut poll_ms = 5_u64;
        loop {
            match child.try_wait() {
                Ok(Some(_)) => break,
                Ok(None) if Instant::now() < deadline => {
                    thread::sleep(Duration::from_millis(poll_ms));
                    poll_ms = (poll_ms * 2).min(25);
                }
                _ => {
                    let _ = child.kill();
                    let _ = child.wait();
                    break;
                }
            }
        }
        if child.terminate_tree().is_ok() {
            if let Some(copy) = &mut _cookie_copy {
                copy.publish_update(account_index, &cookie_updates);
            }
        }
    }));
}

#[cfg(any(windows, unix))]
async fn run_worker(
    runtimes: RuntimePaths,
    mut command_rx: mpsc::Receiver<WorkerCommand>,
    mut shutdown_rx: watch::Receiver<bool>,
    snapshot: Arc<RwLock<PlaybackSnapshot>>,
    controls: WorkerControls,
) {
    let WorkerControls {
        desired_generation,
        supersede_epoch,
        desired_volume,
        audio_options,
        intent,
        send_gate,
        preparation,
        preparation_rx,
        cookie_updates,
        precise_position,
        coalesced,
        wake_callback,
    } = controls;
    let (ipc_event_tx, mut ipc_event_rx) = mpsc::channel(IPC_EVENT_CAPACITY);
    let mut player: Option<RunningPlayer> = None;
    let mut retired_players: Vec<tokio::task::JoinHandle<()>> = Vec::new();
    let mut state = PlayerState::default();
    let mut capture_requests = capture::Requests::default();
    let mut track: Option<recovery::Track> = None;
    let mut next_session_id = 1_u64;
    let mut watchdog = tokio::time::interval(Duration::from_millis(250));
    watchdog.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Skip);
    // A launched player waiting for the extraction already running for its
    // song. Woken immediately by `preparation.promoted_notified()`.
    let mut pending_promise: Option<(u64, Instant)> = None;
    // mpv reports time-pos ~17 times a second when observed. Ask for it at the
    // rate playback actually needs instead (see `position_poll_interval`).
    let mut position_due = tokio::time::Instant::now();
    let mut position_once = false;
    let mut position_polls = 0_u32;
    let preparation_task = tokio::spawn(prefetch::run(
        runtimes.clone(),
        Arc::clone(&preparation),
        preparation_rx,
        Arc::clone(&cookie_updates),
    ));

    loop {
        let mut fault = false;
        let promise_deadline =
            pending_promise.map(|(_, since)| tokio::time::Instant::from_std(since + PROMOTED_WAIT));
        let promise_notified = preparation.promoted_notified();
        tokio::pin!(promise_notified);
        tokio::select! {
            biased;
            changed = shutdown_rx.changed() => {
                if changed.is_err() || *shutdown_rx.borrow() { break; }
            }
            command = command_rx.recv() => {
                let Some(command) = command else { break; };
                match command {
                    WorkerCommand::Load(load) => {
                        let accepted = {
                            let _gate = send_gate.lock().unwrap_or_else(|p| p.into_inner());
                            if load.epoch != supersede_epoch.load(Ordering::Acquire) {
                                None
                            } else {
                                Some(intent.lock().unwrap_or_else(|p| p.into_inner()).clone())
                            }
                        };
                        let Some(accepted) = accepted else { continue; };
                        if let Some((token, _)) = pending_promise.take() { preparation.abandon(token); }

                        let mut can_reuse = player.as_mut().is_some_and(|running| {
                            let alive = running.child.try_wait().ok().flatten().is_none();
                            // A song still loading may yet report its own
                            // start-file, which would be taken for the new one's.
                            let prev_safe = state.awaiting_start.is_none()
                                && track.as_ref().is_none_or(|t| t.loaded);
                            alive && prev_safe
                        });
                        if can_reuse && load.prepared.is_none() {
                            if let (Some(running), Some(canonical)) = (player.as_mut(), runtimes.cookies.as_deref()) {
                                if let Some(copy) = running._cookie_copy.as_mut() {
                                    if copy.refresh_from(canonical).is_err() {
                                        can_reuse = false;
                                    }
                                }
                            }
                        }

                        if can_reuse {
                            let now = Instant::now();
                            state = PlayerState::default();
                            let mut current = recovery::Track::new(load, now);
                            current.apply_seek(&accepted, now);
                            current.session_started(now);
                            let options = audio_options.lock().unwrap_or_else(|p| p.into_inner()).clone();
                            let volume = f64::from_bits(desired_volume.load(Ordering::Acquire));
                            if let Some(running) = player.as_mut() {
                                if running.audio.configure(&mut running.writer, &options).await.is_err() {
                                    fault = true;
                                } else if (volume - running.last_sent_volume).abs() > f64::EPSILON {
                                    if send_ipc_command(&mut running.writer, json!(["set_property", "volume", volume]), None).await.is_err() {
                                        fault = true;
                                    } else {
                                        running.last_sent_volume = volume;
                                    }
                                }
                                if !fault {
                                    if let Some(token) = current.load.promised.take() {
                                        if let Some(stream) = preparation.promoted_result(token) {
                                            if stream.is_none() { preparation.abandon(token); }
                                            let mut next_load = current.load.clone();
                                            next_load.prepared = stream;
                                            fault = begin_load_at(running, &mut state, &mut next_load, current.position).await.is_err();
                                        } else {
                                            // The previous song is still playing in this mpv.
                                            fault = send_ipc_command(&mut running.writer, json!(["set_property", "pause", true]), None).await.is_err();
                                            pending_promise = Some((token, Instant::now()));
                                        }
                                    } else {
                                        let mut next_load = current.load.clone();
                                        fault = begin_load_at(running, &mut state, &mut next_load, current.position).await.is_err();
                                    }
                                }
                            }
                            track = Some(current);
                            watchdog.reset();
                        } else {
                            if let Some(old) = player.take() {
                                retire_player(old, &mut retired_players).await;
                            }
                            state = PlayerState::default();
                            track = Some(recovery::Track::new(load, Instant::now()));
                            // User loads are due now. Keep periodic ticks for recovery,
                            // but don't make a new track wait for the next one.
                            watchdog.reset_immediately();
                        }
                    }
                    WorkerCommand::Stop { epoch } => {
                        let current = {
                            let _gate = send_gate.lock().unwrap_or_else(|p| p.into_inner());
                            epoch == supersede_epoch.load(Ordering::Acquire)
                        };
                        if !current { continue; }
                        if let Some((token, _)) = pending_promise.take() { preparation.abandon(token); }
                        track = None;
                        state = PlayerState::default();
                        if let Some(running) = player.take() {
                            retire_player(running, &mut retired_players).await;
                        }
                    }
                    WorkerCommand::ConfigureAudio => {
                        coalesced.audio.store(false, Ordering::Release);
                        let options = {
                            let _gate = send_gate.lock().unwrap_or_else(|p| p.into_inner());
                            audio_options.lock().unwrap_or_else(|p| p.into_inner()).clone()
                        };
                        if let Some(running) = player.as_mut() {
                            fault = running.audio.configure(&mut running.writer, &options).await.is_err();
                        }
                    }
                    WorkerCommand::Action { epoch, command } => {
                        match command {
                            ActionCommand::SetPaused => coalesced.paused.store(false, Ordering::Release),
                            ActionCommand::Seek => coalesced.seek.store(false, Ordering::Release),
                            ActionCommand::SetVolume => coalesced.volume.store(false, Ordering::Release),
                        }
                        // Accepted targets are authoritative, including controls queued
                        // while reconnecting. Pause/seek wait until the file is ready.
                        let accepted = {
                            let _gate = send_gate.lock().unwrap_or_else(|p| p.into_inner());
                            if epoch != supersede_epoch.load(Ordering::Acquire)
                                && !matches!(command, ActionCommand::SetVolume) { continue; }
                            intent.lock().unwrap_or_else(|p| p.into_inner()).clone()
                        };
                        let ready = accepted.epoch == epoch && track.as_ref().is_some_and(|track| track.loaded);
                        if matches!(command, ActionCommand::SetPaused) {
                            if let (true, Some(running)) = (ready, player.as_mut()) {
                                fault = running.audio.set_paused(&mut running.writer, accepted.paused).await.is_err();
                            }
                        }
                        let mut volume_update = None;
                        let command = match command {
                            ActionCommand::Seek if ready => track.as_mut().and_then(|track|
                                track.apply_seek(&accepted, Instant::now()))
                                .map(|seconds| json!(["seek", seconds, "absolute+exact"])),
                            ActionCommand::SetVolume => {
                                let volume = f64::from_bits(desired_volume.load(Ordering::Acquire));
                                if player.as_ref().is_some_and(|r| (volume - r.last_sent_volume).abs() <= f64::EPSILON) {
                                    None
                                } else {
                                    volume_update = Some(volume);
                                    Some(json!(["set_property", "volume", volume]))
                                }
                            }
                            _ => None,
                        };
                        if let (Some(command), Some(running)) = (command, player.as_mut()) {
                            fault = send_ipc_command(&mut running.writer, command, None).await.is_err();
                            if !fault {
                                if let Some(volume) = volume_update {
                                    running.last_sent_volume = volume;
                                }
                            }
                        }
                        // Report where a seek or pause landed, even while paused.
                        position_once = true;
                        position_due = tokio::time::Instant::now();
                    }
                    #[cfg(test)]
                    WorkerCommand::ProbeTerminate(done) => {
                        if let Some(running) = player.as_mut() {
                            let _ = running.child.kill();
                        }
                        let _ = done.send(());
                    }
                }
            }
            event = ipc_event_rx.recv() => {
                match event {
                    Some(IpcEvent::Line { session_id, line })
                        if player.as_ref().is_some_and(|running| running.session_id == session_id) => {
                        if let Ok(message) = serde_json::from_str::<Value>(&line) {
                            let Some(message) = polled_property(message) else { continue; };
                            if message.get("request_id").and_then(Value::as_i64) == Some(-103) {
                                let accepted = message.get("error").and_then(Value::as_str) == Some("success");
                                if player.as_mut().is_some_and(|running| running.audio.fade_step_done(accepted)) {
                                    continue;
                                }
                            }
                            if matches!(message.get("request_id").and_then(Value::as_i64), Some(-103..=-101))
                                && message.get("error").and_then(Value::as_str).is_some_and(|e| e != "success") {
                                if let Some(running) = player.as_mut() { running.audio.options = None; }
                            }
                            let audio_message = matches!(message.get("request_id").and_then(Value::as_i64), Some(-103..=-101))
                                || (message.get("event").and_then(Value::as_str) == Some("property-change")
                                    && matches!(message.get("name").and_then(Value::as_str), Some("audio-device-list" | "af")));
                            // These properties belong to the player, not a track. Keep
                            // output discovery current even after EOF or a canceled load.
                            if audio_message {
                                let mut view = snapshot_write(&snapshot);
                                apply_ipc_message(&mut state, &mut view, &message,
                                    desired_generation.load(Ordering::Acquire), supersede_epoch.load(Ordering::Acquire));
                                continue;
                            }
                            let loaded;
                            let mut ended_now = false;
                            let mut fade_level = None;
                            let mut inline_fallback = None;
                            {
                                let _gate = send_gate.lock().unwrap_or_else(|p| p.into_inner());
                                let generation = desired_generation.load(Ordering::Acquire);
                                let epoch = supersede_epoch.load(Ordering::Acquire);
                                let current = track.as_ref().is_some_and(|track|
                                    track.load.generation == generation && track.load.epoch == epoch);
                                if !current { continue; }
                                if state.capture.as_mut().is_some_and(|capture| capture.accept(&message)) {
                                    if let Some(capture) = state.capture.take_if(|capture| capture.complete()) {
                                        if let Some((source, stream)) = capture.finish() {
                                            preparation.keep(source, stream.played());
                                        }
                                    }
                                    continue;
                                }
                                let active = active_is_current(&state, generation, epoch);
                                let event = message.get("event").and_then(Value::as_str);
                                if event == Some("log-message") {
                                    // Opt-in diagnostics: TIDE_DEBUG_MPV_LOG prints raw
                                    // warning/error lines with stream URLs redacted.
                                    if debug_mpv_log() {
                                        let text = message.get("text").and_then(Value::as_str).unwrap_or_default();
                                        let redacted: Vec<&str> = text.split_whitespace()
                                            .map(|w| if w.contains("://") { "<url>" } else { w }).collect();
                                        eprintln!("MPV[{}] {}", message.get("prefix").and_then(Value::as_str).unwrap_or_default(), redacted.join(" "));
                                    }
                                    if let Some(failure) = recovery::source_failure(&message) {
                                        snapshot_write(&snapshot).source_failure = Some(failure);
                                    }
                                    continue;
                                }
                                let matching_end = active && event == Some("end-file")
                                    && message.get("playlist_entry_id").and_then(Value::as_u64) == state.active_entry_id;
                                if let Some(fallback) = take_prepared_fallback(&mut state, &message, generation, epoch) {
                                    // Prepared CDN stream failed before playback started;
                                    // immediately fall back to the original source on the
                                    // live mpv process without sleeping or burning a retry.
                                    preparation.forget(&fallback.source);
                                    inline_fallback = Some(fallback);
                                    loaded = false;
                                } else {
                                    if active && event == Some("file-loaded") {
                                        // It opened after all; the new address is kept for later.
                                        if let Some((token, _)) = pending_promise.take() { preparation.abandon(token); }
                                    }
                                    fault = track.as_ref().is_some_and(|track|
                                        recovery::message_failed(&state, track, &message, generation, epoch));
                                    loaded = active && event == Some("file-loaded");
                                    let mut view = snapshot_write(&snapshot);
                                    if matching_end && fault {
                                        view.output_unavailable = recovery::output_failure(&message);
                                    }
                                    if loaded { view.output_unavailable = false; }
                                    // Do not publish an intermediate ended/error state: the app
                                    // may otherwise advance the queue before recovery is scheduled.
                                    if !fault {
                                        apply_ipc_message(&mut state, &mut view, &message, generation, epoch);
                                        if let Some(current) = track.as_mut() {
                                            if loaded { current.file_loaded(Instant::now()); }
                                            if active && event == Some("property-change") {
                                                match message.get("name").and_then(Value::as_str) {
                                                    Some("time-pos") => {
                                                        if let Some(position) = message.get("data").and_then(finite_non_negative) {
                                                            current.observe_position(position, Instant::now());
                                                            view.position = current.position;
                                                            fade_level = Some(fade_gain(current.position, current.duration));
                                                        }
                                                    }
                                                    Some("duration") => {
                                                        if let Some(duration) = message.get("data").and_then(finite_non_negative) {
                                                            // Some demuxers shorten duration to the
                                                            // bytes received immediately before EOF.
                                                            // Keep the known full duration for recovery.
                                                            current.duration = current.duration.max(duration);
                                                            view.duration = current.duration;
                                                        }
                                                    }
                                                    _ => {}
                                                }
                                            }
                                        }
                                        if matching_end && view.ended {
                                            track = None;
                                            ended_now = true;
                                        }
                                    }
                                    view.volume = f64::from_bits(desired_volume.load(Ordering::Acquire));
                                    view.paused = intent.lock().unwrap_or_else(|p| p.into_inner()).paused || view.ended;
                                }
                            }
                            if let Some(mut fallback) = inline_fallback {
                                if let (Some(current), Some(running)) = (track.as_mut(), player.as_mut()) {
                                    current.load.prepared = None;
                                    if pending_promise.is_some() {
                                        state.replay_since = None; // A new address is already on its way.
                                    } else {
                                        fault = begin_original_at(&runtimes, running, &mut state, &mut fallback, current.position).await.is_err();
                                    }
                                } else {
                                    fault = true;
                                }
                            }
                            // Commands can't be sent while the snapshot lock is held.
                            if let (Some(level), Some(running)) = (fade_level, player.as_mut()) {
                                running.audio.update_fade(&mut running.writer, level).await;
                            }
                            if loaded && !fault {
                                let accepted = intent.lock().unwrap_or_else(|p| p.into_inner()).clone();
                                if let (Some(current), Some(running)) = (track.as_mut(), player.as_mut()) {
                                    if let Some(seconds) = current.apply_seek(&accepted, Instant::now()) {
                                        fault = send_ipc_command(&mut running.writer, json!(["seek", seconds, "absolute+exact"]), None).await.is_err();
                                    }
                                    if !fault {
                                        fault = running.audio.set_paused(&mut running.writer, accepted.paused).await.is_err();
                                    }
                                }
                                position_once = true;
                                position_due = tokio::time::Instant::now();
                                if !fault && state.last_load_used_ytdl {
                                    if let Some(running) = player.as_mut() {
                                        if let Some(copy) = &mut running._cookie_copy {
                                            copy.publish_update(running.account_index, &running.cookie_updates);
                                        }
                                        // Going back to this song should not extract it again.
                                        if let Some(source) = track.as_ref().map(|track| track.load.source.as_str())
                                            .filter(|source| validate_source(source).is_ok_and(|s| s.is_youtube)) {
                                            let capture = capture_requests.capture(source);
                                            for (command, id) in capture.commands() {
                                                if send_ipc_command(&mut running.writer, command, Some(id)).await.is_err() {
                                                    fault = true;
                                                    break;
                                                }
                                            }
                                            state.capture = Some(capture);
                                        }
                                    }
                                } else if let Some(track) = track.as_ref().filter(|_| !fault) {
                                    preparation.mark_played(&track.load.source);
                                }
                                notify_wake(&wake_callback);
                            } else if ended_now {
                                notify_wake(&wake_callback);
                            }
                        }
                    }
                    Some(IpcEvent::Closed { session_id })
                        if player.as_ref().is_some_and(|running| running.session_id == session_id) => {
                        fault = track.is_some();
                        if !fault {
                            if let Some(failed) = player.take() {
                                retire_player(failed, &mut retired_players).await;
                            }
                        }
                    }
                    _ => {}
                }
            }
            _ = async {
                if let Some(deadline) = promise_deadline {
                    tokio::select! {
                        () = &mut promise_notified => {}
                        () = tokio::time::sleep_until(deadline) => {}
                    }
                }
            }, if pending_promise.is_some() => {
                let Some((token, since)) = pending_promise else { continue; };
                let live = !*shutdown_rx.borrow() && track.as_ref().is_some_and(|current|
                    current.load.epoch == supersede_epoch.load(Ordering::Acquire));
                let outcome = if !live {
                    None
                } else if let Some(result) = preparation.promoted_result(token) {
                    timing("promoted_wait", since.elapsed());
                    Some(result)
                } else if since.elapsed() >= PROMOTED_WAIT {
                    Some(None)
                } else {
                    continue;
                };
                pending_promise = None;
                if matches!(outcome, Some(None)) && state.replay_since.is_some() {
                    // No new address either: the old one gets its full time.
                    preparation.abandon(token);
                    continue;
                }
                match outcome {
                    // Stopped, replaced or shutting down: never send this load.
                    None => preparation.abandon(token),
                    // This load has just waited out a failed attempt: count it as
                    // one, as if mpv's own extractor had made it.
                    Some(None) if preparation.failed_slowly() => fault = true,
                    Some(stream) => {
                        // A failure or timeout falls back to mpv's own extractor.
                        if stream.is_none() { preparation.abandon(token); }
                        if let (Some(current), Some(running)) = (track.as_mut(), player.as_mut()) {
                            if state.replay_since.is_some() {
                                current.session_started(Instant::now());
                            }
                            let mut load = current.load.clone();
                            load.prepared = stream;
                            fault = begin_load_at(running, &mut state, &mut load, current.position).await.is_err();
                        }
                    }
                }
            }
            _ = tokio::time::sleep_until(position_due), if position_polling(player.as_ref(), track.as_ref(), position_once) => {
                position_once = false;
                position_due = tokio::time::Instant::now()
                    + position_poll_interval(track.as_ref().map_or((0.0, 0.0), |t| (t.position, t.duration)),
                        precise_position.load(Ordering::Acquire));
                if let Some(running) = player.as_mut() {
                    fault = send_ipc_command(&mut running.writer,
                        json!(["get_property", "time-pos"]), Some(POSITION_REQUEST)).await.is_err();
                    // The bitrate label only needs an occasional refresh.
                    if !fault && position_polls.is_multiple_of(BITRATE_POLL_EVERY) {
                        fault = send_ipc_command(&mut running.writer,
                            json!(["get_property", "audio-bitrate"]), Some(BITRATE_REQUEST)).await.is_err();
                    }
                    position_polls = position_polls.wrapping_add(1);
                }
            }
            _ = watchdog.tick(), if track.is_some() => {
                let accepted = {
                    let _gate = send_gate.lock().unwrap_or_else(|p| p.into_inner());
                    intent.lock().unwrap_or_else(|p| p.into_inner()).clone()
                };
                if let Some(current) = track.as_mut() {
                    if current.load.epoch != supersede_epoch.load(Ordering::Acquire) { continue; }
                    let now = Instant::now();
                    if current.retry_at.is_some_and(|retry_at| now >= retry_at) {
                        if let Some((token, _)) = pending_promise.take() { preparation.abandon(token); }
                        if let Some(old) = player.take() {
                            retire_player(old, &mut retired_players).await;
                        }
                        state = PlayerState::default();
                        current.apply_seek(&accepted, now);
                        current.session_started(now);
                        let volume = f64::from_bits(desired_volume.load(Ordering::Acquire));
                        let launch_started = Instant::now();
                        match launch_player(&runtimes, volume, &mut shutdown_rx, &ipc_event_tx,
                            &supersede_epoch, PlayerLaunch { session_id: next_session_id,
                                epoch: current.load.epoch, cookie_updates: Arc::clone(&cookie_updates) }).await {
                            Ok(Some(mut running)) => {
                                timing("mpv_launch", launch_started.elapsed());
                                next_session_id = next_session_id.wrapping_add(1).max(1);
                                let options = audio_options.lock().unwrap_or_else(|p| p.into_inner()).clone();
                                if observe_properties(&mut running).await.is_err()
                                    || running.audio.configure(&mut running.writer, &options).await.is_err() {
                                    fault = true;
                                } else if let Some(token) = current.load.promised.take() {
                                    // Check synchronously first in case extraction finished during launch.
                                    if let Some(stream) = preparation.promoted_result(token) {
                                        if stream.is_none() { preparation.abandon(token); }
                                        let mut load = current.load.clone();
                                        load.prepared = stream;
                                        fault = begin_load_at(&mut running, &mut state, &mut load, current.position).await.is_err();
                                    } else {
                                        pending_promise = Some((token, Instant::now()));
                                    }
                                } else {
                                    let mut load = current.load.clone();
                                    // Resume via mpv's per-file start option before audio starts.
                                    // Starting paused prevents any accepted pause racing loading.
                                    fault = begin_load_at(&mut running, &mut state, &mut load, current.position).await.is_err();
                                }
                                player = Some(running);
                            }
                            Ok(None) => {
                                if *shutdown_rx.borrow() { break; }
                                if let Some(token) = current.load.promised.take() { preparation.abandon(token); }
                                track = None;
                            }
                            Err(_) => { fault = true; }
                        }
                    } else if pending_promise.is_none() && !state.replay_refreshed
                        && preparation.is_idle() && replay_stalled(&state, now, REPLAY_HEAD_START) {
                        state.replay_refreshed = true;
                        pending_promise = preparation.refresh(&current.load.source).map(|token| (token, now));
                    } else if let Some(mut fallback) = (pending_promise.is_none()
                        && replay_stalled(&state, now,
                            if state.replay_refreshed { REPLAY_OPEN_TIMEOUT } else { REPLAY_HEAD_START }))
                        .then(|| state.prepared_fallback.take()).flatten() {
                        preparation.forget(&fallback.source);
                        current.load.prepared = None;
                        // The extraction gets the full loading time.
                        current.session_started(now);
                        fault = match player.as_mut() {
                            Some(running) => begin_original_at(&runtimes, running, &mut state,
                                &mut fallback, current.position).await.is_err(),
                            None => true,
                        };
                    } else {
                        fault = current.timed_out(accepted.paused, now);
                    }
                }
            }
        }
        if fault {
            let retry = {
                let _gate = send_gate.lock().unwrap_or_else(|p| p.into_inner());
                if let Some(current) = track.as_mut() {
                    if current.load.generation != desired_generation.load(Ordering::Acquire)
                        || current.load.epoch != supersede_epoch.load(Ordering::Acquire)
                    {
                        continue;
                    }
                    let mut view = snapshot_write(&snapshot);
                    let keep_prepared = view.output_unavailable;
                    let retry = current.schedule_retry_with(Instant::now(), keep_prepared);
                    view.loading = retry;
                    view.retry_attempt = current.retry_attempt();
                    clear_audio_details(&mut view);
                    view.ended = false;
                    view.paused = intent.lock().unwrap_or_else(|p| p.into_inner()).paused;
                    view.position = current.position;
                    view.error = (!retry).then(|| if view.output_unavailable {
                        "Audio output is unavailable. Tide will retry when a default output returns.".into()
                    } else {
                        "Playback could not recover after two reconnect attempts. Try this track again or check your connection.".into()
                    });
                    retry
                } else {
                    false
                }
            };
            if let Some((token, _)) = pending_promise.take() {
                preparation.abandon(token);
            }
            if let Some(failed) = player.take() {
                retire_player(failed, &mut retired_players).await;
            }
            state = PlayerState::default();
            if !retry {
                if let Some(token) = track.as_mut().and_then(|t| t.load.promised.take()) {
                    preparation.abandon(token);
                }
                track = None;
                notify_wake(&wake_callback);
            }
        }
    }
    if let Some(mut running) = player.take() {
        terminate_player(&mut running).await;
    }
    for handle in retired_players {
        let _ = handle.await;
    }
    preparation.close();
    let _ = preparation_task.await;
    let _gate = send_gate.lock().unwrap_or_else(|p| p.into_inner());
    reset_snapshot(&mut snapshot_write(&snapshot));
}

/// How long a launched player waits for its promised extraction; longer than
/// the resolver's own timeout, which normally completes the promise first.
#[cfg(any(windows, unix))]
const PROMOTED_WAIT: Duration = Duration::from_secs(50);

#[cfg(any(windows, unix))]
async fn launch_player(
    runtimes: &RuntimePaths,
    volume: f64,
    shutdown_rx: &mut watch::Receiver<bool>,
    ipc_event_tx: &mpsc::Sender<IpcEvent>,
    desired_epoch: &AtomicU64,
    launch: PlayerLaunch,
) -> Result<Option<RunningPlayer>, String> {
    #[cfg(windows)]
    use std::os::windows::process::CommandExt;
    let PlayerLaunch {
        session_id,
        epoch,
        cookie_updates,
    } = launch;

    // Each load/recovery launches a new player. Its extractor may rewrite only
    // this snapshot; API refreshes retain ownership of the caller's lease.
    let cookie_copy = runtimes
        .cookies
        .as_ref()
        .map(|path| prefetch::CookieCopy::create(path))
        .transpose()
        .map_err(|_| "Could not prepare signed-in playback")?;
    #[cfg(windows)]
    let pipe_path = unique_pipe_path();
    #[cfg(unix)]
    let socket = unix::SocketPath::new()
        .map_err(|e| format!("Could not create private IPC directory: {e}"))?;
    #[cfg(unix)]
    let pipe_path = socket.path().to_string_lossy().into_owned();
    let mut command = Command::new(&runtimes.mpv);
    command
        .arg("--no-config")
        .arg("--idle=yes")
        .arg("--terminal=no")
        .arg("--input-terminal=no")
        // Tide owns the Windows media session; its helper must not process the
        // same hardware key independently and cause double pause/skip actions.
        .arg("--input-media-keys=no");
    // mpv 0.39+ also registers its own system media session, separate
    // from --input-media-keys. The OS then routes earbud buttons, media keys
    // and touchpad swipes to mpv, which cannot skip, whenever Tide is not in
    // front. Tide's own session must be the only one. On macOS the same
    // applies to Now Playing; CI checks every bundled mpv accepts the option.
    #[cfg(any(windows, target_os = "macos"))]
    command.arg("--media-controls=no");
    command
        .arg("--force-window=no")
        .arg("--vid=no")
        .arg("--vo=null")
        .arg("--audio-display=no")
        // WASAPI follows default-device/unplug/format changes. Shared mode lets
        // games use the same output without exclusive-device ownership.
        .arg(if runtimes.null_output {
            "--ao=null"
        } else {
            default_audio_output()
        })
        .arg("--audio-device=auto")
        .arg("--audio-exclusive=no");
    // mpv's CoreAudio output rejects planar float (what the Opus decoder
    // produces) on current macOS: "unable to set the input channel layout",
    // so no song plays. Interleaved float carries the same samples, so this
    // is lossless and keeps bit-perfect output intact.
    #[cfg(target_os = "macos")]
    command.arg("--audio-format=float");
    command
        .arg("--osc=no")
        .arg("--osd-level=0")
        .arg("--ytdl=yes")
        .arg("--ytdl-format=bestaudio/best")
        .arg("--cache=yes")
        .arg("--cache-secs=60")
        .arg("--demuxer-readahead-secs=60")
        .arg("--demuxer-max-bytes=16MiB")
        .arg("--demuxer-max-back-bytes=4MiB")
        .arg(format!("--volume={volume}"))
        .arg(format!("--input-ipc-server={pipe_path}"))
        .stdin(Stdio::null())
        .stdout(Stdio::null())
        .stderr(Stdio::null());
    #[cfg(windows)]
    command.creation_flags(0x08000000);
    #[cfg(feature = "jam-lab-null-audio")]
    if runtimes.null_audio_for_lab {
        command.arg("--ao=null");
    }
    // One option string: a later --ytdl-raw-options replaces an earlier one.
    let args = extractor_args(runtimes.account_index);
    let mut raw = format!("ignore-config=,extractor-args=%{}%{}", args.len(), args);
    if let Some(cookies) = &cookie_copy {
        let path = cookies.path().to_string_lossy();
        raw.push_str(&format!(",cookies=%{}%{}", path.len(), path));
        if runtimes.account_index > 0 {
            raw.push_str(&format!(
                ",add-headers=X-Goog-AuthUser:{}",
                runtimes.account_index
            ));
        }
    }
    command.arg(format!("--ytdl-raw-options={raw}"));

    // One option string here too, for the same reason.
    let mut script_opts = format!(
        "ytdl_hook-exclude=%{}%{}",
        prefetch::DIRECT_MEDIA.len(),
        prefetch::DIRECT_MEDIA
    );
    if let Some(path) = &runtimes.yt_dlp {
        #[cfg(windows)]
        let path = {
            let _ = path;
            "yt-dlp.exe"
        };
        #[cfg(unix)]
        let path = path.to_string_lossy();
        script_opts.push_str(&format!(",ytdl_hook-ytdl_path=%{}%{}", path.len(), path));
    }
    command.arg(format!("--script-opts={script_opts}"));
    command.env("PATH", child_path(runtimes)?);

    #[cfg(windows)]
    let mut child = {
        let mut child = command
            .spawn()
            .map_err(|error| format!("Could not start mpv.exe: {error}"))?;
        // mpv is idle here and cannot launch a source extractor until loadfile.
        // Refuse playback if process-tree containment could not be installed.
        let job = match OwnedJob::attach(&child) {
            Ok(job) => job,
            Err(error) => {
                let _ = child.kill();
                let _ = child.wait();
                return Err(format!("Could not contain the mpv process tree: {error}"));
            }
        };
        OwnedChild {
            process: child,
            _job: job,
        }
    };
    #[cfg(unix)]
    let mut child = unix::OwnedProcess::spawn_mpv(&mut command, socket)
        .map_err(|e| format!("Could not start mpv: {e}"))?;
    let started = Instant::now();

    let mut connect_backoff_ms = 2_u64;
    let client = loop {
        if *shutdown_rx.borrow() || desired_epoch.load(Ordering::Acquire) != epoch {
            return Ok(None);
        }
        if let Some(status) = child
            .try_wait()
            .map_err(|error| format!("Could not check the mpv process: {error}"))?
        {
            return Err(format!(
                "mpv exited before its IPC transport was ready (status {status}). Check that this is a recent mpv build."
            ));
        }
        match connect_ipc(&pipe_path).await {
            Ok(client) => break client,
            Err(_) if started.elapsed() < IPC_CONNECT_TIMEOUT => {
                let wait = Duration::from_millis(connect_backoff_ms);
                connect_backoff_ms = (connect_backoff_ms * 2).min(25);
                tokio::select! {
                    changed = shutdown_rx.changed() => {
                        if changed.is_err() || *shutdown_rx.borrow() {
                            return Ok(None);
                        }
                    }
                    _ = tokio::time::sleep(wait) => {}
                }
            }
            Err(error) => {
                return Err(format!(
                    "mpv started, but its IPC transport did not become ready within {} seconds: {error}",
                    IPC_CONNECT_TIMEOUT.as_secs()
                ));
            }
        }
    };

    let (reader, writer) = tokio::io::split(client);
    let mut reader = BufReader::new(reader);
    let event_tx = ipc_event_tx.clone();
    let reader_task = tokio::spawn(async move {
        loop {
            match read_ipc_line(&mut reader).await {
                Ok(Some(line)) => {
                    if event_tx
                        .send(IpcEvent::Line { session_id, line })
                        .await
                        .is_err()
                    {
                        break;
                    }
                }
                Ok(None) => {
                    let _ = event_tx.send(IpcEvent::Closed { session_id }).await;
                    break;
                }
                Err(_) => {
                    let _ = event_tx.send(IpcEvent::Closed { session_id }).await;
                    break;
                }
            }
        }
    });

    // Initial audio options (--audio-device=auto, --audio-exclusive=no,
    // --volume={volume}, volume-gain=0.0, af="") are already set on the CLI.
    let running = RunningPlayer {
        child,
        _cookie_copy: cookie_copy,
        cookie_updates,
        account_index: runtimes.account_index,
        writer,
        reader_task,
        session_id,
        audio: PlayerAudio::default(),
        last_sent_volume: volume,
    };
    Ok(Some(running))
}

#[cfg(any(windows, unix))]
async fn read_ipc_line(reader: &mut (impl AsyncBufRead + Unpin)) -> io::Result<Option<String>> {
    let mut line = Vec::with_capacity(256);
    loop {
        let available = reader.fill_buf().await?;
        if available.is_empty() {
            if line.is_empty() {
                return Ok(None);
            }
            return Err(io::Error::new(
                io::ErrorKind::UnexpectedEof,
                "mpv IPC line was incomplete",
            ));
        }
        let newline = available.iter().position(|byte| *byte == b'\n');
        let take = newline.map_or(available.len(), |index| index + 1);
        if line.len() + take > MAX_IPC_LINE_BYTES {
            return Err(io::Error::new(
                io::ErrorKind::InvalidData,
                "mpv IPC line exceeded its size limit",
            ));
        }
        line.extend_from_slice(&available[..take]);
        reader.consume(take);
        if newline.is_some() {
            return String::from_utf8(line)
                .map(Some)
                .map_err(|error| io::Error::new(io::ErrorKind::InvalidData, error));
        }
    }
}

#[cfg(windows)]
fn unique_pipe_path() -> String {
    let counter = PIPE_COUNTER.fetch_add(1, Ordering::Relaxed);
    let tick = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap_or_default()
        .as_nanos();
    format!(
        r"\\.\pipe\tide-playback-{}-{tick}-{counter}",
        std::process::id()
    )
}

/// YouTube clients yt-dlp resolves streams with. Its default now prefers
/// formats whose URLs refuse mpv's ffmpeg requests (HTTP 403, while yt-dlp's
/// own chunked downloader still works), so every song fails after its retries
/// with no extractor error to classify. These clients give URLs mpv can open.
pub(crate) const PLAYER_CLIENTS: &str = "web_music,visionos";

#[cfg(any(windows, unix))]
fn debug_mpv_log() -> bool {
    static ENABLED: OnceLock<bool> = OnceLock::new();
    *ENABLED.get_or_init(|| env::var_os("TIDE_DEBUG_MPV_LOG").is_some())
}

/// Opt-in diagnostics: with `TIDE_TIMINGS_LOG` set to a file path, append one
/// `event milliseconds` line per measured span. Names and numbers only; never
/// sources, URLs or account details.
/// Opt-in sign-in diagnostics (`TIDE_SESSION_TRACE=<file>`): what happened and
/// which cookies changed, by name. Never values, songs or account details.
pub fn session_trace(event: &str) {
    use std::io::Write;
    static PATH: OnceLock<Option<OsString>> = OnceLock::new();
    let Some(path) = PATH
        .get_or_init(|| env::var_os("TIDE_SESSION_TRACE"))
        .as_ref()
    else {
        return;
    };
    if let Ok(mut file) = fs::OpenOptions::new().create(true).append(true).open(path) {
        let at = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .unwrap_or_default()
            .as_secs();
        let _ = writeln!(file, "{at} {event}");
    }
}

pub(crate) fn timing(event: &'static str, elapsed: Duration) {
    use std::io::Write;
    static PATH: OnceLock<Option<OsString>> = OnceLock::new();
    let Some(path) = PATH
        .get_or_init(|| env::var_os("TIDE_TIMINGS_LOG"))
        .as_ref()
    else {
        return;
    };
    if let Ok(mut file) = fs::OpenOptions::new().create(true).append(true).open(path) {
        let at = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .unwrap_or_default()
            .as_millis();
        let _ = writeln!(file, "{at} {event} {}", elapsed.as_millis());
    }
}

/// The `--extractor-args` value shared by playback and preparation.
pub(crate) fn extractor_args(account_index: u32) -> String {
    static CLIENTS: OnceLock<String> = OnceLock::new();
    let clients = CLIENTS.get_or_init(|| {
        env::var("TIDE_YTDL_PLAYER_CLIENT").unwrap_or_else(|_| PLAYER_CLIENTS.to_owned())
    });
    let mut args = format!("youtube:player_client={clients}");
    if account_index > 0 {
        args.push_str(";player_skip=webpage,configs");
    }
    args
}

#[cfg(any(windows, unix))]
fn child_path(runtimes: &RuntimePaths) -> Result<OsString, String> {
    if let Some(cached) = runtimes.child_path_cache.get() {
        return Ok(cached.clone());
    }
    let mut paths = Vec::new();
    if let Some(directory) = runtimes.mpv.parent() {
        paths.push(directory.to_path_buf());
    }
    if let Some(directory) = runtimes.yt_dlp.as_ref().and_then(|path| path.parent()) {
        if !paths.iter().any(|existing| existing == directory) {
            paths.push(directory.to_path_buf());
        }
    }
    if let Some(inherited) = env::var_os("PATH") {
        paths.extend(env::split_paths(&inherited));
    }
    let joined = env::join_paths(paths)
        .map_err(|error| format!("Could not prepare the mpv runtime PATH: {error}"))?;
    let _ = runtimes.child_path_cache.set(joined.clone());
    Ok(joined)
}

/// Request ids for polled properties; see [`polled_property`].
const POSITION_REQUEST: i64 = -104;
const BITRATE_REQUEST: i64 = -105;
/// Refresh the bitrate on every Nth position poll (about every 2 s).
const BITRATE_POLL_EVERY: u32 = 8;

/// Turns a reply to a polled `get_property` into the property-change event
/// mpv would have sent had the property been observed, so every consumer
/// keeps a single code path. Failed polls (nothing loaded yet) are dropped.
fn polled_property(message: Value) -> Option<Value> {
    let name = match message.get("request_id").and_then(Value::as_i64) {
        Some(POSITION_REQUEST) => "time-pos",
        Some(BITRATE_REQUEST) => "audio-bitrate",
        _ => return Some(message),
    };
    if message.get("error").and_then(Value::as_str) != Some("success") {
        return None;
    }
    let data = message.get("data")?.clone();
    Some(json!({"event": "property-change", "name": name, "data": data}))
}

/// Poll a loaded song while it plays, plus once after a seek or pause.
#[cfg(any(windows, unix))]
fn position_polling(
    player: Option<&RunningPlayer>,
    track: Option<&recovery::Track>,
    once: bool,
) -> bool {
    player.is_some_and(|running| once || !running.audio.paused)
        && track.is_some_and(|track| track.loaded)
}

/// How often to ask mpv for the position. Four times a second keeps the
/// timeline, stall detection and crossfade scheduling (which the app samples
/// every 250 ms) current. Song edges poll faster so fades step smoothly and
/// the crossfade hand-off near the end stays precise.
fn position_poll_interval((position, duration): (f64, f64), precise: bool) -> Duration {
    let near_start = position < FADE_IN_SECONDS + 0.5;
    let near_end = duration > 0.0 && duration - position < 15.0;
    Duration::from_millis(if precise {
        50
    } else if near_start || near_end {
        100
    } else {
        250
    })
}

#[cfg(any(windows, unix))]
async fn observe_properties(player: &mut RunningPlayer) -> io::Result<()> {
    for (id, property) in [
        (2, "duration"),
        (3, "pause"),
        (4, "volume"),
        (5, "media-title"),
        (6, "paused-for-cache"),
        (7, "audio-codec-name"),
        (9, "audio-params/samplerate"),
        (10, "audio-device-list"),
        (11, "af"),
    ] {
        send_ipc_command(
            &mut player.writer,
            json!(["observe_property", id, property]),
            None,
        )
        .await?;
    }
    // The extractor reports why YouTube refused a song only in mpv's log.
    // Tide classifies those lines into a fixed category and keeps no text.
    send_ipc_command(
        &mut player.writer,
        json!(["request_log_messages", "warn"]),
        None,
    )
    .await?;
    Ok(())
}

#[cfg(any(windows, unix))]
impl PlayerAudio {
    async fn configure(
        &mut self,
        writer: &mut (impl AsyncWrite + Unpin),
        options: &AudioOptions,
    ) -> io::Result<()> {
        if self
            .options
            .as_ref()
            .is_none_or(|old| old.device != options.device)
        {
            send_ipc_command(
                writer,
                json!(["set_property", "audio-device", options.device]),
                Some(-101),
            )
            .await?;
        }
        self.sync_exclusive(writer, options.bit_perfect).await?;
        let gain_db = if options.bit_perfect {
            0.0
        } else {
            options.gain_db
        };
        if self
            .options
            .as_ref()
            .is_none_or(|old| (if old.bit_perfect { 0.0 } else { old.gain_db }) != gain_db)
        {
            send_ipc_command(
                writer,
                json!(["set_property", "volume-gain", gain_db]),
                Some(-101),
            )
            .await?;
        }
        if self
            .options
            .as_ref()
            .is_none_or(|old| options.filters_differ(old))
        {
            // A rebuilt chain starts its fade filter at full level.
            self.fade_gain = 1.0;
            send_ipc_command(writer, json!(["af", "set", options.filter()]), Some(-102)).await?;
        }
        self.options = Some(options.clone());
        Ok(())
    }

    /// Exclusive mode bypasses the Windows mixer and its resampling, but it
    /// also locks every other app out of the device. Hold it only while a
    /// song is actually playing, so a paused or idle Tide never silences a
    /// browser or game.
    async fn sync_exclusive(
        &mut self,
        writer: &mut (impl AsyncWrite + Unpin),
        bit_perfect: bool,
    ) -> io::Result<()> {
        let exclusive = bit_perfect && !self.paused;
        if self.exclusive != Some(exclusive) {
            send_ipc_command(
                writer,
                json!(["set_property", "audio-exclusive", exclusive]),
                Some(-101),
            )
            .await?;
            self.exclusive = Some(exclusive);
        }
        Ok(())
    }

    /// Applies the listener's pause state. Resuming claims the device before
    /// audio starts; pausing releases it once audio has stopped.
    async fn set_paused(
        &mut self,
        writer: &mut (impl AsyncWrite + Unpin),
        paused: bool,
    ) -> io::Result<()> {
        self.paused = paused;
        let bit_perfect = self.options.as_ref().is_some_and(|o| o.bit_perfect);
        if !paused {
            self.sync_exclusive(writer, bit_perfect).await?;
        }
        send_ipc_command(writer, json!(["set_property", "pause", paused]), None).await?;
        if paused {
            self.sync_exclusive(writer, bit_perfect).await?;
        }
        Ok(())
    }

    /// Note mpv's answer to a fade step; false once fading itself is broken.
    /// While mpv rebuilds its filters it cannot take a step, which the next
    /// one corrects, so only a run of failures means the filter is rejected.
    fn fade_step_done(&mut self, accepted: bool) -> bool {
        const MAX_MISSES: u8 = 12;
        if accepted {
            self.fade_misses = 0;
            return true;
        }
        self.fade_gain = f64::NAN; // differs from every level: send it again
        self.fade_misses = self.fade_misses.saturating_add(1);
        self.fade_misses < MAX_MISSES
    }

    async fn update_fade(&mut self, writer: &mut (impl AsyncWrite + Unpin), level: f64) {
        if self.options.as_ref().is_some_and(AudioOptions::fade_active) && level != self.fade_gain {
            self.fade_gain = level;
            // Best effort: a missed step is corrected by the next one.
            // mpv requires the last argument to target the graph's volume filter.
            let _ = send_ipc_command(
                writer,
                json!([
                    "af-command",
                    "tide-fade",
                    "volume",
                    format!("{level:.2}"),
                    "volume"
                ]),
                Some(-103),
            )
            .await;
        }
    }
}

#[cfg(any(windows, unix))]
async fn begin_load_at(
    player: &mut RunningPlayer,
    state: &mut PlayerState,
    load: &mut PendingLoad,
    position: f64,
) -> io::Result<()> {
    send_ipc_command(
        &mut player.writer,
        json!(["set_property", "pause", true]),
        None,
    )
    .await?;
    state.capture = None;
    state.replay_refreshed = false;
    state.replay_since = load
        .prepared
        .as_ref()
        .is_some_and(PreparedStream::has_played)
        .then(Instant::now);
    let mut command = if let Some(prepared) = &load.prepared {
        state.last_load_used_ytdl = false;
        state.prepared_fallback = Some(PendingLoad {
            source: load.source.clone(),
            generation: load.generation,
            epoch: load.epoch,
            prepared: None,
            promised: None,
        });
        prepared.load_command()
    } else {
        state.last_load_used_ytdl =
            load.source.starts_with("http://") || load.source.starts_with("https://");
        state.prepared_fallback = None;
        json!(["loadfile", load.source, "replace", -1, {}])
    };
    command[4]["start"] = json!(position.to_string());
    state.active_generation = Some(load.generation);
    state.active_epoch = Some(load.epoch);
    state.active_entry_id = None;
    state.awaiting_start = Some(load.generation);
    let request_id = next_request_id(state);
    state.requests.insert(
        request_id,
        RequestPurpose::Load {
            generation: load.generation,
            epoch: load.epoch,
        },
    );
    if let Err(error) = send_ipc_command(&mut player.writer, command, Some(request_id)).await {
        state.requests.remove(&request_id);
        state.awaiting_start = None;
        state.active_generation = None;
        state.active_epoch = None;
        return Err(error);
    }
    Ok(())
}

/// Load a song's own page after its prepared address failed.
#[cfg(any(windows, unix))]
async fn begin_original_at(
    runtimes: &RuntimePaths,
    player: &mut RunningPlayer,
    state: &mut PlayerState,
    load: &mut PendingLoad,
    position: f64,
) -> io::Result<()> {
    if let (Some(canonical), Some(copy)) =
        (runtimes.cookies.as_deref(), player._cookie_copy.as_mut())
    {
        let _ = copy.refresh_from(canonical);
    }
    begin_load_at(player, state, load, position).await
}

#[cfg(any(windows, unix))]
fn next_request_id(state: &mut PlayerState) -> i64 {
    state.next_request_id = state.next_request_id.wrapping_add(1).max(1);
    state.next_request_id
}

#[cfg(any(windows, unix))]
async fn send_ipc_command(
    writer: &mut (impl AsyncWrite + Unpin),
    command: Value,
    request_id: Option<i64>,
) -> io::Result<()> {
    let mut message = json!({ "command": command });
    if let Some(request_id) = request_id {
        message["request_id"] = json!(request_id);
    }
    #[cfg(test)]
    tests::record_command(&message["command"]);
    let mut encoded = serde_json::to_vec(&message)
        .map_err(|error| io::Error::new(io::ErrorKind::InvalidData, error))?;
    encoded.push(b'\n');
    tokio::time::timeout(IPC_WRITE_TIMEOUT, async {
        writer.write_all(&encoded).await?;
        writer.flush().await
    })
    .await
    .map_err(|_| io::Error::new(io::ErrorKind::TimedOut, "mpv IPC write timed out"))?
}

#[cfg(any(windows, unix))]
fn apply_ipc_message(
    state: &mut PlayerState,
    snapshot: &mut PlaybackSnapshot,
    message: &Value,
    desired_generation: u64,
    desired_epoch: u64,
) {
    if message.get("event").and_then(Value::as_str) == Some("property-change")
        && message.get("name").and_then(Value::as_str) == Some("audio-device-list")
    {
        snapshot.audio_devices = Arc::from(audio_options::devices(&message["data"]));
        return;
    }
    if message.get("event").and_then(Value::as_str) == Some("property-change")
        && message.get("name").and_then(Value::as_str) == Some("af")
    {
        snapshot.normalization_active = message["data"].as_array().is_some_and(|filters| {
            filters.iter().take(16).any(|f| {
                f["label"].as_str() == Some("tide-normalize")
                    && f["enabled"].as_bool() != Some(false)
            })
        });
        return;
    }
    if matches!(
        message.get("request_id").and_then(Value::as_i64),
        Some(-103..=-101)
    ) {
        if message
            .get("error")
            .and_then(Value::as_str)
            .is_some_and(|error| error != "success")
        {
            snapshot.audio_settings_error = true;
        }
        return;
    }
    if let Some(request_id) = message.get("request_id").and_then(Value::as_i64) {
        if let Some(RequestPurpose::Load { generation, epoch }) = state.requests.remove(&request_id)
        {
            let error = message.get("error").and_then(Value::as_str);
            if error.is_some_and(|error| error != "success")
                && generation == desired_generation
                && epoch == desired_epoch
            {
                snapshot.loading = false;
                snapshot.error = Some(
                    "mpv rejected this source. Check that the file or URL is supported and try again."
                        .into(),
                );
                if state.awaiting_start == Some(generation) {
                    state.awaiting_start = None;
                    state.active_generation = None;
                    state.active_epoch = None;
                    state.active_entry_id = None;
                }
            }
        }
    }

    match message.get("event").and_then(Value::as_str) {
        Some("start-file") => {
            if let Some(generation) = state.awaiting_start.take() {
                state.active_generation = Some(generation);
                state.active_entry_id = message.get("playlist_entry_id").and_then(Value::as_u64);
            }
        }
        Some("file-loaded") => {
            if active_is_current(state, desired_generation, desired_epoch) {
                state.prepared_fallback = None;
                snapshot.loading = false;
                snapshot.ended = false;
                snapshot.error = None;
            }
        }
        Some("end-file") => {
            let event_entry = message.get("playlist_entry_id").and_then(Value::as_u64);
            if event_entry.is_some()
                && event_entry == state.active_entry_id
                && active_is_current(state, desired_generation, desired_epoch)
            {
                let reason = message
                    .get("reason")
                    .and_then(Value::as_str)
                    .unwrap_or("unknown");
                snapshot.loading = false;
                match reason {
                    "eof" => {
                        snapshot.ended = true;
                        snapshot.paused = true;
                    }
                    "error" => {
                        snapshot.ended = true;
                        snapshot.paused = true;
                        snapshot.error = Some(
                            "Playback failed while reading this source. Check the file or URL and connection.".into(),
                        );
                    }
                    _ => {}
                }
                state.active_entry_id = None;
                state.active_generation = None;
                state.active_epoch = None;
            }
        }
        Some("property-change") if active_is_current(state, desired_generation, desired_epoch) => {
            if let (Some(name), Some(data)) = (
                message.get("name").and_then(Value::as_str),
                message.get("data"),
            ) {
                apply_property(snapshot, name, data);
            }
        }
        _ => {}
    }
}

/// Retry a rejected prepared URL once via the normal extractor. Compare both
/// the request/entry and current epoch so superseded tracks never restart.
#[cfg(any(windows, unix))]
fn take_prepared_fallback(
    state: &mut PlayerState,
    message: &Value,
    generation: u64,
    epoch: u64,
) -> Option<PendingLoad> {
    let fallback = state.prepared_fallback.as_ref()?;
    if fallback.generation != generation || fallback.epoch != epoch {
        return None;
    }
    let rejected_request = message
        .get("request_id")
        .and_then(Value::as_i64)
        .is_some_and(|id| state.requests.contains_key(&id))
        && message
            .get("error")
            .and_then(Value::as_str)
            .is_some_and(|error| error != "success");
    let failed_entry = message.get("event").and_then(Value::as_str) == Some("end-file")
        && message.get("reason").and_then(Value::as_str) == Some("error")
        && state.active_entry_id.is_some()
        && message.get("playlist_entry_id").and_then(Value::as_u64) == state.active_entry_id;
    (rejected_request || failed_entry)
        .then(|| state.prepared_fallback.take())
        .flatten()
}

/// When an address that has played before has not opened after this long, Tide
/// extracts a new one alongside and uses whichever is ready first. A silent
/// server then costs this much more than an extraction, and so does a slow but
/// working one at worst.
#[cfg(any(windows, unix))]
const REPLAY_HEAD_START: Duration = Duration::from_millis(1500);
/// Give up on it after this long if that extraction failed.
#[cfg(any(windows, unix))]
const REPLAY_OPEN_TIMEOUT: Duration = Duration::from_secs(8);

/// Only once mpv has reported this file's start, so that report cannot be
/// taken for the next load's.
#[cfg(any(windows, unix))]
fn replay_stalled(state: &PlayerState, now: Instant, limit: Duration) -> bool {
    state
        .replay_since
        .is_some_and(|since| now.duration_since(since) >= limit)
        && state.prepared_fallback.is_some()
        && state.awaiting_start.is_none()
        && state.active_entry_id.is_some()
}

#[cfg(any(windows, unix))]
fn active_is_current(state: &PlayerState, desired_generation: u64, desired_epoch: u64) -> bool {
    state.awaiting_start.is_none()
        && state.active_entry_id.is_some()
        && state.active_generation == Some(desired_generation)
        && state.active_epoch == Some(desired_epoch)
}

fn apply_property(snapshot: &mut PlaybackSnapshot, name: &str, value: &Value) {
    match name {
        "paused-for-cache" => snapshot.buffering = value.as_bool().unwrap_or(false),
        "audio-codec-name" => {
            snapshot.audio_codec = value
                .as_str()
                .filter(|s| {
                    !s.is_empty()
                        && s.len() <= 48
                        && s.bytes()
                            .all(|c| c.is_ascii_alphanumeric() || b" _-./()".contains(&c))
                })
                .map(str::to_owned);
        }
        "audio-bitrate" => {
            snapshot.audio_bitrate_bps = finite_non_negative(value)
                .filter(|b| *b > 0.0 && *b <= 100_000_000.0)
                .map(|b| b.round() as u64)
        }
        "audio-params/samplerate" => {
            snapshot.audio_sample_rate = value
                .as_u64()
                .filter(|rate| (1..=1_536_000).contains(rate))
                .map(|rate| rate as u32)
        }
        "time-pos" => {
            if let Some(position) = finite_non_negative(value) {
                snapshot.position = position;
            }
        }
        "duration" => {
            if let Some(duration) = finite_non_negative(value) {
                snapshot.duration = duration;
            }
        }
        "pause" => {
            if let Some(paused) = value.as_bool() {
                snapshot.paused = paused;
            }
        }
        "volume" => {
            if let Some(volume) = finite_non_negative(value) {
                snapshot.volume = volume.clamp(0.0, 100.0);
            }
        }
        "media-title" => {
            snapshot.title = value
                .as_str()
                .map(str::trim)
                .filter(|title| !title.is_empty())
                .map(str::to_owned);
        }
        _ => {}
    }
}

fn finite_non_negative(value: &Value) -> Option<f64> {
    value
        .as_f64()
        .filter(|number| number.is_finite() && *number >= 0.0)
}

#[cfg(any(windows, unix))]
async fn terminate_player(player: &mut RunningPlayer) {
    let _ = tokio::time::timeout(
        Duration::from_millis(200),
        send_ipc_command(&mut player.writer, json!(["quit"]), None),
    )
    .await;

    let deadline = Instant::now() + SHUTDOWN_GRACE;
    loop {
        match player.child.try_wait() {
            Ok(Some(_)) => break,
            Ok(None) if Instant::now() < deadline => {
                tokio::time::sleep(Duration::from_millis(25)).await;
            }
            _ => {
                let _ = player.child.kill();
                let _ = player.child.wait();
                break;
            }
        }
    }
    player.reader_task.abort();
    let _ = (&mut player.reader_task).await;
    if player.child.terminate_tree().is_ok() {
        if let Some(copy) = &mut player._cookie_copy {
            copy.publish_update(player.account_index, &player.cookie_updates);
        }
    }
}

fn clear_audio_details(snapshot: &mut PlaybackSnapshot) {
    snapshot.buffering = false;
    snapshot.audio_codec = None;
    snapshot.audio_bitrate_bps = None;
    snapshot.audio_sample_rate = None;
}

fn reset_snapshot(snapshot: &mut PlaybackSnapshot) {
    clear_audio_details(snapshot);
    snapshot.retry_attempt = 0;
    snapshot.output_unavailable = false;
    snapshot.source_failure = None;
    snapshot.position = 0.0;
    snapshot.duration = 0.0;
    snapshot.paused = true;
    snapshot.loading = false;
    snapshot.ended = false;
    snapshot.error = None;
    snapshot.title = None;
}

fn snapshot_write(
    snapshot: &RwLock<PlaybackSnapshot>,
) -> std::sync::RwLockWriteGuard<'_, PlaybackSnapshot> {
    snapshot
        .write()
        .unwrap_or_else(|poisoned| poisoned.into_inner())
}

fn runtime_binary_name(name: &str) -> &str {
    if cfg!(windows) {
        match name {
            "mpv" => "mpv.exe",
            "yt-dlp" => "yt-dlp.exe",
            _ => name,
        }
    } else {
        name
    }
}
fn default_audio_output() -> &'static str {
    if cfg!(windows) {
        "--ao=wasapi"
    } else if cfg!(target_os = "macos") {
        "--ao=coreaudio"
    } else {
        // An explicit list, not `auto`: the bundled mpv's automatic choice
        // stops at PipeWire on PulseAudio-only systems (Ubuntu 22.04, WSLg)
        // and fails the file with "audio output initialization failed",
        // while the list falls back to PulseAudio and then ALSA.
        "--ao=pipewire,pulse,alsa"
    }
}
#[cfg(any(windows, unix))]
async fn connect_ipc(path: &str) -> io::Result<IpcStream> {
    #[cfg(windows)]
    {
        tokio::net::windows::named_pipe::ClientOptions::new().open(path)
    }
    #[cfg(unix)]
    {
        tokio::net::UnixStream::connect(path).await
    }
}
#[cfg(test)]
mod tests {
    use super::*;

    /// When mpv was first told to pause, and then to load, since the last reset.
    static PAUSED_THEN_LOADED: Mutex<(Option<Instant>, Option<Instant>)> = Mutex::new((None, None));

    pub(super) fn record_command(command: &Value) {
        let mut seen = PAUSED_THEN_LOADED.lock().unwrap();
        if *command == json!(["set_property", "pause", true]) {
            seen.0.get_or_insert_with(Instant::now);
        } else if command[0] == "loadfile" {
            seen.1.get_or_insert_with(Instant::now);
        }
    }

    #[test]
    fn observed_quality_is_bounded_and_cleared_on_stop() {
        let mut p = PlaybackSnapshot::default();
        apply_property(&mut p, "audio-codec-name", &json!("opus"));
        apply_property(&mut p, "audio-bitrate", &json!(159500.0));
        apply_property(&mut p, "audio-params/samplerate", &json!(48000));
        apply_property(&mut p, "paused-for-cache", &json!(true));
        assert_eq!(p.audio_codec.as_deref(), Some("opus"));
        assert_eq!(p.audio_bitrate_bps, Some(159500));
        assert_eq!(p.audio_sample_rate, Some(48000));
        assert!(p.buffering);
        assert!(p.paused, "cache state must not change user pause intent");
        p.retry_attempt = 2;
        reset_snapshot(&mut p);
        assert!(p.audio_codec.is_none());
        assert!(p.audio_bitrate_bps.is_none());
        assert!(p.audio_sample_rate.is_none());
        assert!(!p.buffering);
        assert_eq!(p.retry_attempt, 0);
        for value in [
            Value::Null,
            json!("https://private.invalid/?secret"),
            json!("opus\ninjected"),
            json!("x".repeat(49)),
        ] {
            apply_property(&mut p, "audio-codec-name", &value);
            assert!(p.audio_codec.is_none());
        }
        for value in [Value::Null, json!(-1), json!(100_000_001), json!("160000")] {
            apply_property(&mut p, "audio-bitrate", &value);
            assert!(p.audio_bitrate_bps.is_none());
        }
        for value in [
            Value::Null,
            json!(-1),
            json!(0),
            json!(2_000_000),
            json!("48000"),
        ] {
            apply_property(&mut p, "audio-params/samplerate", &value);
            assert!(p.audio_sample_rate.is_none());
        }
    }

    #[cfg(any(windows, unix))]
    #[tokio::test]
    async fn bit_perfect_holds_the_device_only_while_playing() {
        let (mut writer, reader) = tokio::io::duplex(4096);
        let mut audio = PlayerAudio::default();
        let options = AudioOptions {
            bit_perfect: true,
            ..Default::default()
        };
        // A new player waits paused for its song: other apps keep the device.
        audio.configure(&mut writer, &options).await.unwrap();
        audio.set_paused(&mut writer, false).await.unwrap();
        audio.set_paused(&mut writer, false).await.unwrap();
        audio.set_paused(&mut writer, true).await.unwrap();
        drop(writer);

        let mut reader = BufReader::new(reader);
        let mut messages = Vec::new();
        while let Some(line) = read_ipc_line(&mut reader).await.unwrap() {
            let message = serde_json::from_str::<Value>(&line).unwrap();
            if message["command"][1] == "audio-exclusive" || message["command"][1] == "pause" {
                messages.push(message["command"].clone());
            }
        }
        assert_eq!(
            messages,
            [
                json!(["set_property", "audio-exclusive", false]),
                // Claim the device before audio starts...
                json!(["set_property", "audio-exclusive", true]),
                json!(["set_property", "pause", false]),
                json!(["set_property", "pause", false]),
                // ...and give it back once audio has stopped.
                json!(["set_property", "pause", true]),
                json!(["set_property", "audio-exclusive", false]),
            ]
        );
    }

    #[cfg(any(windows, unix))]
    #[tokio::test]
    async fn worker_suppresses_fade_commands_during_bit_perfect_and_resumes_afterward() {
        // Capture the worker's real IPC writes without launching mpv.
        let (mut writer, reader) = tokio::io::duplex(4096);
        let mut audio = PlayerAudio {
            paused: false,
            ..Default::default()
        };
        let mut options = AudioOptions {
            fade: true,
            ..Default::default()
        };

        audio.configure(&mut writer, &options).await.unwrap();
        audio.update_fade(&mut writer, 0.5).await;

        options.bit_perfect = true;
        audio.configure(&mut writer, &options).await.unwrap();
        audio.update_fade(&mut writer, 0.25).await;
        audio.update_fade(&mut writer, 0.75).await;

        options.bit_perfect = false;
        audio.configure(&mut writer, &options).await.unwrap();
        audio.update_fade(&mut writer, 0.25).await;
        drop(writer);

        let mut reader = BufReader::new(reader);
        let mut messages = Vec::new();
        while let Some(line) = read_ipc_line(&mut reader).await.unwrap() {
            messages.push(serde_json::from_str::<Value>(&line).unwrap());
        }
        let fade_filter = "@tide-fade:lavfi=[volume=volume=1]";
        assert_eq!(
            messages,
            [
                json!({"command": ["set_property", "audio-device", "auto"], "request_id": -101}),
                json!({"command": ["set_property", "audio-exclusive", false], "request_id": -101}),
                json!({"command": ["set_property", "volume-gain", 0.0], "request_id": -101}),
                json!({"command": ["af", "set", fade_filter], "request_id": -102}),
                json!({"command": ["af-command", "tide-fade", "volume", "0.50", "volume"], "request_id": -103}),
                json!({"command": ["set_property", "audio-exclusive", true], "request_id": -101}),
                json!({"command": ["af", "set", ""], "request_id": -102}),
                json!({"command": ["set_property", "audio-exclusive", false], "request_id": -101}),
                json!({"command": ["af", "set", fade_filter], "request_id": -102}),
                json!({"command": ["af-command", "tide-fade", "volume", "0.25", "volume"], "request_id": -103}),
            ]
        );
    }

    #[cfg(any(windows, unix))]
    #[tokio::test(flavor = "current_thread")]
    async fn a_missed_fade_step_is_sent_again_and_only_a_run_of_them_is_an_error() {
        let mut audio = PlayerAudio {
            options: Some(AudioOptions {
                fade: true,
                ..Default::default()
            }),
            ..Default::default()
        };
        let mut sent = Vec::new();
        audio.update_fade(&mut sent, 0.5).await;
        let once = sent.len();
        audio.update_fade(&mut sent, 0.5).await;
        assert_eq!(sent.len(), once, "an unchanged level was sent again");
        assert!(audio.fade_step_done(false));
        audio.update_fade(&mut sent, 0.5).await;
        assert_eq!(sent.len(), once * 2, "a missed level was not sent again");
        assert!((0..10).all(|_| audio.fade_step_done(false)));
        assert!(
            !audio.fade_step_done(false),
            "a broken filter went unnoticed"
        );
        assert!(audio.fade_step_done(true));
        assert!(audio.fade_step_done(false), "success must reset the count");
    }

    #[cfg(any(windows, unix))]
    #[test]
    #[ignore = "requires bundled mpv; hosted CI uses null audio"]
    fn native_audio_preferences_probe() {
        let path = env::temp_dir().join(format!("tide-audio-options-{}.wav", std::process::id()));
        // Long enough to be faded, so fade level changes reach mpv too.
        let sample_bytes = 8000_u32 * 2 * 24;
        let mut wav = Vec::new();
        wav.extend(b"RIFF");
        wav.extend((sample_bytes + 36).to_le_bytes());
        wav.extend(b"WAVEfmt ");
        wav.extend(16_u32.to_le_bytes());
        wav.extend(1_u16.to_le_bytes());
        wav.extend(1_u16.to_le_bytes());
        wav.extend(8000_u32.to_le_bytes());
        wav.extend(16000_u32.to_le_bytes());
        wav.extend(2_u16.to_le_bytes());
        wav.extend(16_u16.to_le_bytes());
        wav.extend(b"data");
        wav.extend(sample_bytes.to_le_bytes());
        wav.resize(sample_bytes as usize + 44, 0);
        fs::write(&path, wav).unwrap();
        let handle = start_local_benchmark().unwrap();
        handle.send(PlaybackCommand::SetVolume(0.0)).unwrap();
        handle
            .configure_audio(AudioOptions {
                normalize: true,
                ..Default::default()
            })
            .unwrap();
        handle
            .send(PlaybackCommand::Load {
                source: path.to_string_lossy().into_owned(),
                generation: 1,
            })
            .unwrap();
        // Every equalizer preset, alone and before normalization, must be
        // accepted by the bundled mpv.
        let steps = (0..EQUALIZER_PRESETS.len() as u8)
            .flat_map(|equalizer| [(true, equalizer), (false, equalizer)])
            .chain([(true, 0)]);
        for (step, (enabled, equalizer)) in steps.enumerate() {
            handle
                .configure_audio(AudioOptions {
                    normalize: enabled,
                    equalizer,
                    fade: step % 2 == 0,
                    ..Default::default()
                })
                .unwrap();
            let deadline = Instant::now() + Duration::from_secs(8);
            loop {
                let p = handle.snapshot();
                assert!(
                    !p.audio_settings_error,
                    "Bundled mpv rejected audio configuration"
                );
                assert!(p.error.is_none(), "Local audio failed");
                assert_eq!(p.volume, 0.0);
                if !p.loading && p.position > 0.1 && p.normalization_active == enabled {
                    thread::sleep(Duration::from_millis(300));
                    assert!(
                        !handle.snapshot().audio_settings_error,
                        "Bundled mpv rejected equalizer preset {equalizer}"
                    );
                    break;
                }
                assert!(
                    Instant::now() < deadline,
                    "Audio configuration was not observed"
                );
                thread::sleep(Duration::from_millis(25));
            }
        }
        drop(handle);
        fs::remove_file(path).unwrap();
    }

    // Opt-in: own muted local silence and only the mpv owned by this test.
    // No process enumeration, account session, network, or persisted queue.
    #[cfg(any(windows, unix))]
    #[test]
    #[ignore = "opt-in muted native recovery fault probe requiring mpv"]
    fn native_recovery_fault_probe() {
        fn wait(handle: &PlaybackHandle, condition: impl Fn(&PlaybackSnapshot) -> bool) {
            let deadline = Instant::now() + Duration::from_secs(15);
            loop {
                let view = handle.snapshot();
                assert_eq!(view.volume, 0.0, "Probe must remain muted");
                if condition(&view) {
                    return;
                }
                assert!(
                    Instant::now() < deadline,
                    "Probe state timed out: loading={} paused={} position={} ended={} error={:?}",
                    view.loading,
                    view.paused,
                    view.position,
                    view.ended,
                    view.error
                );
                thread::sleep(Duration::from_millis(20));
            }
        }
        fn kill_owned(handle: &PlaybackHandle) {
            let (tx, rx) = std::sync::mpsc::channel();
            handle
                .command_tx
                .blocking_send(WorkerCommand::ProbeTerminate(tx))
                .unwrap();
            rx.recv_timeout(Duration::from_secs(3)).unwrap();
        }
        let path = env::temp_dir().join(format!(
            "tide-recovery-{}-{}.wav",
            std::process::id(),
            PIPE_COUNTER.fetch_add(1, Ordering::Relaxed)
        ));
        let sample_bytes = 8_000_u32 * 2 * 60;
        let mut wav = Vec::with_capacity(sample_bytes as usize + 44);
        wav.extend(b"RIFF");
        wav.extend((sample_bytes + 36).to_le_bytes());
        wav.extend(b"WAVEfmt ");
        wav.extend(16_u32.to_le_bytes());
        wav.extend(1_u16.to_le_bytes());
        wav.extend(1_u16.to_le_bytes());
        wav.extend(8_000_u32.to_le_bytes());
        wav.extend(16_000_u32.to_le_bytes());
        wav.extend(2_u16.to_le_bytes());
        wav.extend(16_u16.to_le_bytes());
        wav.extend(b"data");
        wav.extend(sample_bytes.to_le_bytes());
        wav.resize(sample_bytes as usize + 44, 0);
        fs::write(&path, &wav).unwrap();
        let handle = start().unwrap();
        handle.send(PlaybackCommand::SetVolume(0.0)).unwrap();
        handle
            .load_at(path.to_string_lossy().into_owned(), 1, 5.0)
            .unwrap();
        wait(&handle, |s| !s.loading);
        assert!(handle.snapshot().position >= 5.0);
        handle.send(PlaybackCommand::Seek(12.0)).unwrap();
        wait(&handle, |s| s.position >= 12.0);
        kill_owned(&handle);
        wait(&handle, |s| s.loading && s.error.is_none());
        handle.send(PlaybackCommand::SetPaused(true)).unwrap();
        handle.send(PlaybackCommand::Seek(7.0)).unwrap();
        wait(&handle, |s| {
            !s.loading && s.paused && (s.position - 7.0).abs() < 0.2
        });
        thread::sleep(Duration::from_millis(350));
        assert!((handle.snapshot().position - 7.0).abs() < 0.2);
        kill_owned(&handle);
        wait(&handle, |s| s.loading);
        wait(&handle, |s| {
            !s.loading && s.paused && (s.position - 7.0).abs() < 0.2
        });
        kill_owned(&handle);
        wait(&handle, |s| !s.loading && s.error.is_some() && !s.ended);
        handle
            .send(PlaybackCommand::Load {
                source: path.to_string_lossy().into_owned(),
                generation: 2,
            })
            .unwrap();
        wait(&handle, |s| {
            s.generation == 2 && !s.loading && s.position > 0.1
        });
        kill_owned(&handle);
        wait(&handle, |s| s.loading);
        handle
            .send(PlaybackCommand::Load {
                source: path.to_string_lossy().into_owned(),
                generation: 3,
            })
            .unwrap();
        wait(&handle, |s| {
            s.generation == 3 && !s.loading && s.position > 0.1
        });
        kill_owned(&handle);
        wait(&handle, |s| s.loading);
        handle.send(PlaybackCommand::Stop).unwrap();
        thread::sleep(Duration::from_millis(1500));
        let view = handle.snapshot();
        assert!(!view.loading && !view.ended && view.error.is_none());
        assert_eq!(view.position, 0.0);
        println!("PASS owned mpv faults: resume, pause/seek, two reconnects, exhaustion, replacement and Stop");

        // The deliberately truncated WAV fixture below depends on the bundled
        // Windows FFmpeg demuxer's probe behavior. Homebrew mpv rejects it
        // before file-loaded, so Unix runs the complete local fault sequence
        // above; HTTP interruption integration remains Windows-only.
        #[cfg(windows)]
        {
            // A loopback server deliberately returns only four seconds of a WAV
            // whose header declares sixty. Internal Range refill fails until Tide
            // enters recovery, then requests return the whole source. This exercises
            // real source interruption and demuxer early EOF,
            // original-source reconnect, and resume without terminating mpv.
            use std::io::{Read, Write};
            use std::net::TcpListener;
            let listener = TcpListener::bind("127.0.0.1:0").unwrap();
            let address = listener.local_addr().unwrap();
            listener.set_nonblocking(true).unwrap();
            let server_stop = Arc::new(AtomicBool::new(false));
            let server_done = Arc::clone(&server_stop);
            let requests = Arc::new(AtomicU64::new(0));
            let server_requests = Arc::clone(&requests);
            let allow_reconnect = Arc::new(AtomicBool::new(false));
            let server_allow = Arc::clone(&allow_reconnect);
            let server = thread::spawn(move || {
                while !server_done.load(Ordering::Acquire) {
                    let (mut client, _) = match listener.accept() {
                        Ok(client) => client,
                        Err(error) if error.kind() == io::ErrorKind::WouldBlock => {
                            thread::sleep(Duration::from_millis(10));
                            continue;
                        }
                        Err(_) => break,
                    };
                    client
                        .set_read_timeout(Some(Duration::from_secs(2)))
                        .unwrap();
                    client
                        .set_write_timeout(Some(Duration::from_secs(2)))
                        .unwrap();
                    let mut request = Vec::new();
                    let mut byte = [0_u8];
                    while request.len() < 8 * 1024 {
                        if client.read(&mut byte).ok() != Some(1) {
                            break;
                        }
                        request.push(byte[0]);
                        if request.ends_with(b"\r\n\r\n") {
                            break;
                        }
                    }
                    let request = String::from_utf8_lossy(&request);
                    let offset = request
                        .lines()
                        .find_map(|line| {
                            line.to_ascii_lowercase()
                                .strip_prefix("range: bytes=")
                                .and_then(|value| value.split('-').next()?.parse::<usize>().ok())
                        })
                        .unwrap_or(0);
                    let first = server_requests.fetch_add(1, Ordering::AcqRel) == 0;
                    if !first && !server_allow.load(Ordering::Acquire) {
                        let _ = client.write_all(b"HTTP/1.1 503 Service Unavailable\r\nContent-Length: 0\r\nConnection: close\r\n\r\n");
                        continue;
                    }
                    let end = if first { 44 + 16_000 * 4 } else { wav.len() };
                    let offset = offset.min(end);
                    let status = if offset > 0 {
                        "206 Partial Content"
                    } else {
                        "200 OK"
                    };
                    let mut header = format!("HTTP/1.1 {status}\r\nContent-Type: audio/wav\r\nContent-Length: {}\r\nAccept-Ranges: bytes\r\nConnection: close\r\n", wav.len() - offset);
                    if offset > 0 {
                        header.push_str(&format!(
                            "Content-Range: bytes {offset}-{}/{}\r\n",
                            end - 1,
                            wav.len()
                        ));
                    }
                    header.push_str("\r\n");
                    let _ = client.write_all(header.as_bytes());
                    let _ = client.write_all(&wav[offset..end]);
                    // Allow real playback to begin, then close before the promised
                    // Content-Length is satisfied to produce a stream read failure.
                    if first {
                        thread::sleep(Duration::from_secs(3));
                    }
                }
            });
            handle
                .send(PlaybackCommand::Load {
                    source: format!("http://{address}/fixture.wav"),
                    generation: 4,
                })
                .unwrap();
            println!("HTTP phase: waiting for initial playback");
            wait(&handle, |s| {
                !s.loading && s.position > 0.1 && s.duration > 59.0
            });
            println!(
                "HTTP initial playback at {:.3}s",
                handle.snapshot().position
            );
            wait(&handle, |s| {
                s.loading && s.position > 2.0 && s.error.is_none() && !s.ended
            });
            let resume_position = handle.snapshot().position;
            allow_reconnect.store(true, Ordering::Release);
            wait(&handle, |s| {
                !s.loading && s.position >= resume_position && s.error.is_none()
            });
            assert!(requests.load(Ordering::Acquire) >= 2);
            println!(
                "PASS HTTP read interruption resumed from {:.3}s; duration {:.3}s",
                resume_position,
                handle.snapshot().duration
            );
            handle.send(PlaybackCommand::Stop).unwrap();
            server_stop.store(true, Ordering::Release);
            server.join().unwrap();
        }
        drop(handle);
        fs::remove_file(path).unwrap();
    }

    // Opt-in: real mpv with null audio, a stub extractor and a loopback server.
    // The server is also mpv's proxy for every address and refuses HTTPS tunnels,
    // so mpv sees real googlevideo.com addresses and nothing leaves this machine.
    #[cfg(any(windows, unix))]
    #[test]
    #[ignore = "requires bundled mpv; hosted CI uses null audio"]
    fn prepared_then_cold_probe() {
        use std::io::{Read, Write};
        let directory = env::temp_dir().join(format!(
            "tide-cold-after-prepared-{}-{}",
            std::process::id(),
            PIPE_COUNTER.fetch_add(1, Ordering::Relaxed)
        ));
        fs::create_dir(&directory).unwrap();
        let sample_bytes = 8_000_u32 * 2 * 60;
        let mut wav = Vec::with_capacity(sample_bytes as usize + 44);
        wav.extend(b"RIFF");
        wav.extend((sample_bytes + 36).to_le_bytes());
        wav.extend(b"WAVEfmt ");
        wav.extend(16_u32.to_le_bytes());
        wav.extend(1_u16.to_le_bytes());
        wav.extend(1_u16.to_le_bytes());
        wav.extend(8_000_u32.to_le_bytes());
        wav.extend(16_000_u32.to_le_bytes());
        wav.extend(2_u16.to_le_bytes());
        wav.extend(16_u16.to_le_bytes());
        wav.extend(b"data");
        wav.extend(sample_bytes.to_le_bytes());
        wav.resize(sample_bytes as usize + 44, 0);
        let local = directory.join("local.wav");
        fs::write(&local, &wav).unwrap();

        let listener = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
        let address = listener.local_addr().unwrap();
        let requests = Arc::new(Mutex::new(Vec::<String>::new()));
        let slow = Arc::new(AtomicBool::new(false));
        let (seen_requests, slow_media) = (Arc::clone(&requests), Arc::clone(&slow));
        // Media addresses containing this behave as `/expired` or `/stall`.
        let dead = Arc::new(Mutex::new(("none".to_owned(), "")));
        let dead_media = Arc::clone(&dead);
        thread::spawn(move || {
            for client in listener.incoming() {
                let Ok(mut client) = client else { break };
                let wav = wav.clone();
                let requests = Arc::clone(&seen_requests);
                let slow = Arc::clone(&slow_media);
                let dead = Arc::clone(&dead_media);
                thread::spawn(move || {
                    let mut request = Vec::new();
                    let mut byte = [0_u8];
                    while !request.ends_with(b"\r\n\r\n") && client.read(&mut byte).ok() == Some(1)
                    {
                        request.push(byte[0]);
                    }
                    let mut request = String::from_utf8_lossy(&request).into_owned();
                    requests.lock().unwrap().push(request.clone());
                    let (address, fault) = dead.lock().unwrap().clone();
                    if request.lines().next().unwrap_or("").contains(&address) {
                        request.insert_str(0, fault);
                    }
                    if request.lines().next().unwrap_or("").contains("/stall") {
                        // Accept, stay silent, then drop the connection.
                        thread::sleep(Duration::from_secs(3));
                        return;
                    }
                    if slow.load(Ordering::Acquire) {
                        thread::sleep(Duration::from_millis(1500));
                    }
                    if request.lines().next().unwrap_or("").contains("/expired")
                        || request.starts_with("CONNECT")
                    {
                        let _ = client.write_all(b"HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\nConnection: close\r\n\r\n");
                        return;
                    }
                    let _ = client.write_all(format!("HTTP/1.1 200 OK\r\nContent-Type: audio/wav\r\nContent-Length: {}\r\nConnection: close\r\n\r\n", wav.len()).as_bytes());
                    let _ = client.write_all(&wav);
                });
            }
        });
        fs::write(
            directory.join("answer.json"),
            json!({
                "id": "cold", "title": "Cold", "extractor": "youtube",
                "extractor_key": "Youtube", "webpage_url": "https://music.youtube.com/watch?v=cold",
                "acodec": "pcm_s16le", "vcodec": "none", "ext": "wav", "protocol": "http",
                "format_id": "1", "duration": 60, "url": format!("http://{address}/cold.wav"),
            })
            .to_string(),
        )
        .unwrap();

        let mut runtimes = RuntimePaths::discover().unwrap();
        runtimes.null_output = true;
        let stub = directory.join(runtime_binary_name("yt-dlp"));
        // How deep cargo puts this test binary depends on the cargo version.
        let example = format!("examples/yt_dlp_stub{}", env::consts::EXE_SUFFIX);
        let built = env::current_exe()
            .unwrap()
            .ancestors()
            .map(|directory| directory.join(&example))
            .find(|path| path.is_file())
            .expect("cargo test builds the stub extractor example");
        fs::copy(built, &stub).unwrap();
        // Windows looks beside mpv.exe before PATH, where the real extractor may be.
        #[cfg(windows)]
        {
            for entry in fs::read_dir(runtimes.mpv.parent().unwrap()).unwrap() {
                let path = entry.unwrap().path();
                if path == runtimes.mpv || path.extension().is_some_and(|e| e == "dll") {
                    fs::copy(&path, directory.join(path.file_name().unwrap())).unwrap();
                }
            }
            runtimes.mpv = directory.join("mpv.exe");
        }
        runtimes.yt_dlp = Some(stub.clone());
        runtimes.child_path_cache = Arc::default();
        // Inherited by mpv only; this probe runs alone in its process.
        env::set_var("http_proxy", format!("http://{address}"));
        env::remove_var("no_proxy");

        // As `start_standby` does for a signed-in crossfade, but without sound.
        let session =
            "# Netscape HTTP Cookie File\n.youtube.com\tTRUE\t/\tTRUE\t0\tSID\tfake-session\n";
        let mut standby_runtimes = runtimes.clone();
        standby_runtimes.cookies = Some(directory.join("session.txt"));
        standby_runtimes.account_index = 3;
        fs::write(directory.join("session.txt"), session).unwrap();

        // What mpv is launched with, recorded by the stub in mpv's place.
        let recorder = directory.join("recorder");
        fs::create_dir(&recorder).unwrap();
        let mut recorded = standby_runtimes.clone();
        recorded.mpv = recorder.join(runtime_binary_name("mpv"));
        fs::copy(&stub, &recorded.mpv).unwrap();
        fs::write(recorder.join("answer.json"), "").unwrap();
        let handle = start_runtime(recorded).unwrap();
        handle
            .load_at("https://music.youtube.com/watch?v=x".into(), 1, 0.0)
            .unwrap();
        let deadline = Instant::now() + Duration::from_secs(10);
        let launch = loop {
            let text = fs::read_to_string(recorder.join("args.txt")).unwrap_or_default();
            if let Some((launch, _)) = text.split_once("\n\n") {
                break launch.lines().map(str::to_owned).collect::<Vec<_>>();
            }
            assert!(Instant::now() < deadline, "mpv was not launched");
            thread::sleep(Duration::from_millis(10));
        };
        drop(handle);
        let count = |prefix: &str| launch.iter().filter(|a| a.starts_with(prefix)).count();
        for option in ["--audio-exclusive=no", "--audio-device=auto", "--ytdl=yes"] {
            assert!(launch.iter().any(|a| a == option), "{option}: {launch:?}");
        }
        // mpv keeps only the last of a repeated list option.
        assert_eq!(count("--script-opts"), 1);
        assert_eq!(count("--ytdl-raw-options"), 1);

        let go_back_runtimes = runtimes.clone();
        let primary = start_runtime(runtimes).unwrap();
        let standby = start_runtime(standby_runtimes).unwrap();
        for handle in [&primary, &standby] {
            handle.send(PlaybackCommand::SetVolume(0.0)).unwrap();
        }
        standby
            .configure_audio(AudioOptions {
                bit_perfect: true,
                ..Default::default()
            })
            .unwrap();

        let calls = || -> Vec<String> {
            fs::read_to_string(directory.join("calls.txt"))
                .unwrap_or_default()
                .lines()
                .map(str::to_owned)
                .collect()
        };
        let mut generation = 0;
        let mut seen = 0;
        let mut failures = Vec::new();
        // (step, engine, prepared media address, extractions of the song's own page)
        let mut steps = Vec::new();
        for host in [
            "r1---sn-test.googlevideo.com",
            "googlevideo.com",
            "r1.googlevideo.com:8443",
        ] {
            let media = |path: &str| Some(format!("https://{host}/{path}"));
            steps.push(("prepared", &primary, media("ok"), 0));
            steps.push(("cold after prepared", &primary, None, 1));
            steps.push(("cold after cold", &primary, None, 1));
            // Falls back to the original page; never extracts the media address.
            steps.push(("expired prepared", &primary, media("expired"), 1));
            steps.push(("prepared", &primary, media("ok"), 0));
            steps.push(("local file after prepared", &primary, None, 0));
        }
        let media = |path: &str| Some(format!("https://r1.googlevideo.com/{path}"));
        steps.push(("prepared", &primary, media("ok"), 0));
        steps.push(("slow cold after prepared", &primary, None, 1));
        steps.push(("abandoned stalled prepared", &primary, media("stall"), 0));
        steps.push(("cold after stalled prepared", &primary, None, 1));
        steps.push(("dropped prepared", &primary, media("stall"), 1));
        // Crossfade: the standby loads paused while the primary still plays.
        steps.push(("crossfade to prepared", &standby, media("ok"), 0));
        steps.push(("cold after crossfade", &standby, None, 1));
        steps.push(("back to prepared", &standby, media("ok"), 0));
        steps.push(("cold after going back", &standby, None, 1));
        for (step, handle, prepared, extractions) in steps {
            generation += 1;
            let page = format!("https://music.youtube.com/watch?v=song{generation}");
            slow.store(step.starts_with("slow"), Ordering::Release);
            let started = Instant::now();
            if let Some(url) = prepared {
                let stream = PreparedStream::over_http(&url);
                handle
                    .load_prepared_at(page.clone(), generation, 0.0, stream)
                    .unwrap();
            } else if extractions == 0 {
                handle
                    .load_at(local.to_string_lossy().into_owned(), generation, 0.0)
                    .unwrap();
            } else {
                handle.load_at(page.clone(), generation, 0.0).unwrap();
            }
            if step.starts_with("abandoned") {
                thread::sleep(Duration::from_millis(500));
                assert!(handle.snapshot().loading, "{step}: server did not stall");
                continue;
            }
            if step.starts_with("crossfade") {
                handle.send(PlaybackCommand::SetPaused(true)).unwrap();
                while handle.snapshot().loading {
                    assert!(started.elapsed() < Duration::from_secs(20), "{step}");
                    thread::sleep(Duration::from_millis(2));
                }
                let before = primary.snapshot().position;
                thread::sleep(Duration::from_millis(600));
                assert_eq!(handle.snapshot().position, 0.0, "standby must wait");
                assert!(primary.snapshot().position > before, "primary must play");
                handle.send(PlaybackCommand::SetPaused(false)).unwrap();
            }
            let mut retries = 0;
            loop {
                let view = handle.snapshot();
                retries = retries.max(view.retry_attempt);
                assert!(view.error.is_none(), "{step}: {:?}", view.error);
                assert!(!view.audio_settings_error, "{step}: audio options");
                if !view.loading && view.position > 0.0 {
                    break;
                }
                assert!(
                    started.elapsed() < Duration::from_secs(20),
                    "{step} timed out"
                );
                thread::sleep(Duration::from_millis(2));
            }
            let elapsed = started.elapsed().as_millis();
            let extracted = calls().split_off(seen);
            seen += extracted.len();
            println!("{step}: {elapsed} ms, {retries} retries, extracted {extracted:?}");
            if retries != 0 || extracted != vec![page; extractions] {
                failures.push(format!(
                    "{step}: {retries} retries, extracted {extracted:?}"
                ));
            }
        }
        drop(primary);
        drop(standby);

        // The session and account reach yt-dlp for the signed-in engine's two
        // unprepared songs only, and never the media server.
        let log = fs::read_to_string(directory.join("args.txt")).unwrap();
        let signed_in: Vec<Vec<&str>> = log
            .split("\n\n")
            .map(|call| call.lines().collect())
            .filter(|call: &Vec<&str>| call.contains(&"--cookies"))
            .collect();
        assert_eq!(signed_in.len(), 2);
        let extractor = extractor_args(3);
        for call in &signed_in {
            assert!(call.contains(&"--ignore-config"), "{call:?}");
            for pair in [
                ["--add-headers", "X-Goog-AuthUser:3"],
                ["--extractor-args", extractor.as_str()],
            ] {
                assert!(call.windows(2).any(|w| w == pair), "{pair:?}: {call:?}");
            }
        }
        assert_eq!(log.matches("X-Goog-AuthUser").count(), 2);
        assert_eq!(
            fs::read_to_string(directory.join("cookies.txt")).unwrap(),
            session.repeat(2)
        );
        for request in requests.lock().unwrap().iter() {
            assert!(!request.contains("fake-session") && !request.contains("AuthUser"));
            // A prepared song's own headers apply to that song alone.
            assert_eq!(
                request.contains("prepared-agent"),
                request
                    .lines()
                    .next()
                    .is_some_and(|line| line.contains("googlevideo.com")),
                "{request}"
            );
        }
        requests.lock().unwrap().clear();
        go_back(&directory, go_back_runtimes, &requests, &dead);
        // Windows may hold the just-closed mpv.exe for a moment.
        for _ in 0..20 {
            if fs::remove_dir_all(&directory).is_ok() {
                break;
            }
            thread::sleep(Duration::from_millis(100));
        }
        assert!(failures.is_empty(), "{failures:#?}");
    }

    /// Second half of the probe: songs that were played before. The extractor
    /// now answers as YouTube does, with a media host and song details, which
    /// mpv's script wraps in one `edl://` address.
    #[cfg(any(windows, unix))]
    fn go_back(
        directory: &Path,
        runtimes: RuntimePaths,
        requests: &Mutex<Vec<String>>,
        dead: &Mutex<(String, &'static str)>,
    ) {
        prefetch::PLAIN_MEDIA.store(true, Ordering::Relaxed);
        let read = |name: &str| fs::read_to_string(directory.join(name)).unwrap_or_default();
        let sign_in = |session: &str, value: &str| {
            let cookies = format!(
                "# Netscape HTTP Cookie File\n.youtube.com\tTRUE\t/\tTRUE\t0\tSID\tfake-{value}\n"
            );
            fs::write(directory.join(session), cookies).unwrap();
        };
        let engine = |session: Option<&str>, account_index| {
            let mut runtimes = runtimes.clone();
            runtimes.cookies = session.map(|session| directory.join(session));
            runtimes.account_index = account_index;
            let handle = start_runtime(runtimes).unwrap();
            handle.send(PlaybackCommand::SetVolume(0.0)).unwrap();
            handle
        };
        let mut generation = 1000;
        let mut answers = 0;
        let mut failures = Vec::new();
        // Play a song and check how many times its page is extracted.
        let mut play = |step: &str, handle: &PlaybackHandle, song: &str, extractions: usize| {
            answers += 1;
            generation += 1;
            let url = format!(
                "http://r1---sn-test.googlevideo.com/videoplayback?id={song}{answers}&sig=fake-signature"
            );
            let download = json!({
                "format_id": "251", "acodec": "opus", "vcodec": "none", "ext": "webm",
                "protocol": "https", "url": url, "http_headers": {"User-Agent": "probe"},
            });
            let answer = json!({
                "id": song, "title": "Song", "artist": "Zoë; !new_stream",
                "description": "a\nb=c,d", "extractor": "youtube", "extractor_key": "Youtube",
                "webpage_url": "https://music.youtube.com/watch", "duration": 60, "url": url,
                "acodec": "opus", "vcodec": "none", "http_headers": {"User-Agent": "probe"},
                "requested_downloads": [download],
            });
            fs::write(directory.join("answer.json"), answer.to_string()).unwrap();
            let page = format!("https://music.youtube.com/watch?v={song}");
            let seen = read("calls.txt").lines().count();
            if step.starts_with("clicked while") {
                handle.prepare_next(Some(&page)).unwrap();
                thread::sleep(Duration::from_millis(100));
            }
            let started = Instant::now();
            *PAUSED_THEN_LOADED.lock().unwrap() = (None, None);
            handle.load_at(page.clone(), generation, 0.0).unwrap();
            let mut retries = 0;
            loop {
                let view = handle.snapshot();
                retries = retries.max(view.retry_attempt);
                assert!(view.error.is_none(), "{step}: {:?}", view.error);
                let text = format!("{view:?}");
                assert!(!text.contains("googlevideo") && !text.contains("fake-"));
                if !view.loading && view.position > 0.0 {
                    assert_eq!(view.title.as_deref(), Some("Song"), "{step}");
                    break;
                }
                assert!(started.elapsed() < Duration::from_secs(20), "{step}");
                thread::sleep(Duration::from_millis(2));
            }
            let elapsed = started.elapsed();
            if step.starts_with("clicked while") {
                // The old song goes quiet at the click, not when the new one is ready.
                let (paused, loaded) = *PAUSED_THEN_LOADED.lock().unwrap();
                let quiet = loaded.unwrap() - paused.unwrap();
                println!("{step}: old song paused {quiet:?} before the load");
                if quiet < Duration::from_millis(50) {
                    failures.push(format!("{step}: the old song kept playing"));
                }
            }
            // mpv's answers about a song follow its first sound.
            thread::sleep(Duration::from_millis(200));
            let calls = read("calls.txt");
            let extracted: Vec<&str> = calls.lines().skip(seen).collect();
            let ms = elapsed.as_millis();
            println!("{step}: {ms} ms, {retries} retries, extracted {extracted:?}");
            if retries != 0 || extracted != vec![page.as_str(); extractions] {
                failures.push(format!(
                    "{step}: {retries} retries, extracted {extracted:?}"
                ));
            }
            elapsed
        };
        let kill = |media: &str, fault| *dead.lock().unwrap() = (format!("?id={media}&"), fault);

        sign_in("one.txt", "one");
        sign_in("two.txt", "two");
        let first = engine(Some("one.txt"), 1);
        play("first song", &first, "a", 1);
        play("second song", &first, "b", 1);
        play("back to the first", &first, "a", 0);
        play("first again", &first, "a", 0);
        play("clicked while being prepared", &first, "c", 1);
        play("back past it", &first, "b", 0);
        play("forward to it", &first, "c", 0);
        // As after a network change: the address belongs to the old one.
        kill("a1", "/expired");
        play("first, now refused", &first, "a", 1);
        play("first, once more", &first, "a", 0);
        // The server goes silent for 3 s; a new address is found meanwhile.
        kill("b2", "/stall");
        let silent = play("second, now silent", &first, "b", 1);
        assert!(silent < Duration::from_secs(3), "waited for the old server");
        play("second, once more", &first, "b", 0);
        // The same account's sign-in is renewed between the two plays.
        sign_in("one.txt", "one-renewed");
        play("back after a renewed sign-in", &first, "a", 0);
        play("new song after it", &first, "d", 1);
        assert!(read("cookies.txt").ends_with("fake-one-renewed\n"));

        // Another account, or none, extracts for itself, even if told to take
        // these songs over.
        for (step, session, account, cookies) in [
            ("other account", Some("one.txt"), 2, "fake-one-renewed\n"),
            ("other sign-in", Some("two.txt"), 1, "fake-two\n"),
            ("signed out", None, 0, "fake-two\n"),
        ] {
            let other = engine(session, account);
            other.inherit_streams(&first);
            play(step, &other, "a", 1);
            assert!(read("cookies.txt").ends_with(cookies), "{step}");
        }

        // Crossfade: a second player for the same account takes over.
        let standby = engine(Some("one.txt"), 1);
        let next = "https://music.youtube.com/watch?v=e";
        first.prepare_next(Some(next)).unwrap();
        let waited = Instant::now();
        while !first.next_is_prepared(next) {
            assert!(waited.elapsed() < Duration::from_secs(10));
            thread::sleep(Duration::from_millis(5));
        }
        let stream = first.take_prepared(next).unwrap();
        standby
            .load_prepared_at(next.into(), 1, 0.0, stream)
            .unwrap();
        while standby.snapshot().loading || standby.snapshot().position == 0.0 {
            assert!(waited.elapsed() < Duration::from_secs(10));
            thread::sleep(Duration::from_millis(5));
        }
        standby.inherit_streams(&first);
        drop(first);
        play("back after a crossfade", &standby, "d", 0);
        play("forward to the crossfaded song", &standby, "e", 0);
        standby.send(PlaybackCommand::Stop).unwrap();
        play("after Stop", &standby, "d", 1);
        drop(standby);
        for request in requests.lock().unwrap().iter() {
            assert!(!request.contains("fake-one") && !request.contains("fake-two"));
            assert!(!request.contains("AuthUser"));
        }
        assert!(failures.is_empty(), "{failures:#?}");
    }

    #[cfg(any(windows, unix))]
    #[test]
    fn prepared_startup_failure_retries_once_and_never_restarts_stale_track() {
        let mut state = PlayerState {
            active_entry_id: Some(7),
            prepared_fallback: Some(PendingLoad {
                source: "https://www.youtube.com/watch?v=public".into(),
                generation: 3,
                epoch: 9,
                prepared: None,
                promised: None,
            }),
            ..PlayerState::default()
        };
        let message = json!({"event":"end-file", "reason":"error", "playlist_entry_id":7});
        assert!(take_prepared_fallback(&mut state, &message, 4, 10).is_none());
        assert!(take_prepared_fallback(&mut state, &message, 3, 9).is_some());
        assert!(take_prepared_fallback(&mut state, &message, 3, 9).is_none());
        // An address that played before counts as stalled only after a while,
        // before it has opened, and once mpv has started on it.
        let now = Instant::now();
        let later = now + REPLAY_HEAD_START;
        state.prepared_fallback = Some(PendingLoad {
            source: "replayed".into(),
            generation: 3,
            epoch: 9,
            prepared: None,
            promised: None,
        });
        assert!(!replay_stalled(&state, later, REPLAY_HEAD_START));
        state.replay_since = Some(now);
        assert!(replay_stalled(&state, later, REPLAY_HEAD_START));
        assert!(!replay_stalled(&state, now, REPLAY_HEAD_START));
        assert!(!replay_stalled(&state, later, REPLAY_OPEN_TIMEOUT));
        state.awaiting_start = Some(3);
        assert!(!replay_stalled(&state, later, REPLAY_HEAD_START));
        state.awaiting_start = None;
        state.prepared_fallback = None;
        assert!(!replay_stalled(&state, later, REPLAY_HEAD_START));
    }

    #[cfg(any(windows, unix))]
    #[tokio::test(flavor = "current_thread")]
    async fn ipc_reader_enforces_limit_before_allocating_an_unbounded_line() {
        let bytes = vec![b'x'; MAX_IPC_LINE_BYTES + 1];
        let mut reader = BufReader::new(bytes.as_slice());
        assert_eq!(
            read_ipc_line(&mut reader).await.unwrap_err().kind(),
            io::ErrorKind::InvalidData
        );
        let mut reader = BufReader::new(b"one\ntwo\n".as_slice());
        assert_eq!(
            read_ipc_line(&mut reader).await.unwrap().as_deref(),
            Some("one\n")
        );
        assert_eq!(
            read_ipc_line(&mut reader).await.unwrap().as_deref(),
            Some("two\n")
        );
        assert!(read_ipc_line(&mut reader).await.unwrap().is_none());
    }

    #[cfg(windows)]
    #[test]
    fn dropping_owned_process_terminates_its_descendant() {
        use std::os::windows::io::{AsRawHandle, FromRawHandle, OwnedHandle};
        use std::os::windows::process::CommandExt;
        use windows_sys::Win32::Foundation::WAIT_OBJECT_0;
        use windows_sys::Win32::System::Threading::{
            OpenProcess, WaitForSingleObject, PROCESS_SYNCHRONIZE,
        };

        let directory = env::temp_dir().join(format!(
            "tide-job-test-{}-{}",
            std::process::id(),
            PIPE_COUNTER.fetch_add(1, Ordering::Relaxed)
        ));
        fs::create_dir(&directory).unwrap();
        let mut process = Command::new(env::current_exe().unwrap())
            .args(["--exact", "tests::job_tree_probe", "--ignored"])
            .env("TIDE_PLAYBACK_TREE_TEST_DIR", &directory)
            .env_remove("TIDE_PLAYBACK_TREE_TEST_LEAF")
            .stdin(Stdio::null())
            .stdout(Stdio::piped())
            .stderr(Stdio::piped())
            .creation_flags(0x08000000)
            .spawn()
            .unwrap();
        let job = match OwnedJob::attach(&process) {
            Ok(job) => job,
            Err(error) => {
                let _ = process.kill();
                let _ = process.wait();
                panic!("Could not attach the test process to a job: {error}");
            }
        };
        let mut owner = OwnedChild { process, _job: job };
        fs::write(directory.join("go"), b"go").unwrap();
        let deadline = Instant::now() + Duration::from_secs(15);
        let leaf_pid = loop {
            if let Ok(pid) = fs::read_to_string(directory.join("leaf-pid")) {
                if let Ok(pid) = pid.parse::<u32>() {
                    break pid;
                }
            }
            if let Some(status) = owner.try_wait().unwrap() {
                use std::io::Read;
                let mut details = String::new();
                owner
                    .process
                    .stdout
                    .take()
                    .unwrap()
                    .read_to_string(&mut details)
                    .unwrap();
                owner
                    .process
                    .stderr
                    .take()
                    .unwrap()
                    .read_to_string(&mut details)
                    .unwrap();
                panic!("Process-tree probe exited early ({status}): {details}");
            }
            assert!(
                Instant::now() < deadline,
                "Child process did not report its descendant"
            );
            thread::sleep(Duration::from_millis(10));
        };
        // SAFETY: OpenProcess returns a new owned handle. OwnedHandle closes it
        // exactly once; WaitForSingleObject only observes process termination.
        let leaf_handle = unsafe {
            let handle = OpenProcess(PROCESS_SYNCHRONIZE, 0, leaf_pid);
            assert!(
                !handle.is_null(),
                "Could not observe the descendant process"
            );
            OwnedHandle::from_raw_handle(handle)
        };
        drop(owner);
        let result = unsafe { WaitForSingleObject(leaf_handle.as_raw_handle(), 15_000) };
        assert_eq!(
            result, WAIT_OBJECT_0,
            "Descendant outlived its owned process tree"
        );
        fs::remove_dir_all(directory).unwrap();
    }

    #[cfg(windows)]
    #[test]
    fn cancelling_contained_process_terminates_descendant_and_closes_pipes() {
        use std::io::Read;
        use std::os::windows::io::{AsRawHandle, FromRawHandle, OwnedHandle};
        use windows_sys::Win32::Foundation::WAIT_OBJECT_0;
        use windows_sys::Win32::System::Threading::{
            OpenProcess, WaitForSingleObject, PROCESS_SYNCHRONIZE,
        };
        let directory = env::temp_dir().join(format!(
            "tide-cancel-test-{}-{}",
            std::process::id(),
            PIPE_COUNTER.fetch_add(1, Ordering::Relaxed)
        ));
        fs::create_dir(&directory).unwrap();
        let mut command = Command::new(env::current_exe().unwrap());
        command
            .args(["--exact", "tests::job_tree_probe", "--ignored"])
            .env("TIDE_PLAYBACK_TREE_TEST_DIR", &directory)
            .env_remove("TIDE_PLAYBACK_TREE_TEST_LEAF")
            .stdin(Stdio::null())
            .stdout(Stdio::piped())
            .stderr(Stdio::piped());
        let mut owner = OwnedProcess::spawn(&mut command).unwrap();
        let mut stdout = owner.take_stdout().unwrap();
        let mut stderr = owner.take_stderr().unwrap();
        let (done_tx, done_rx) = std::sync::mpsc::channel();
        let stdout_tx = done_tx.clone();
        let stdout_reader = thread::spawn(move || {
            let _ = stdout.read_to_end(&mut Vec::new());
            let _ = stdout_tx.send(());
        });
        let stderr_reader = thread::spawn(move || {
            let _ = stderr.read_to_end(&mut Vec::new());
            let _ = done_tx.send(());
        });
        fs::write(directory.join("go"), b"go").unwrap();
        let deadline = Instant::now() + Duration::from_secs(15);
        let pid = loop {
            if let Ok(pid) = fs::read_to_string(directory.join("leaf-pid")) {
                if let Ok(pid) = pid.parse::<u32>() {
                    break pid;
                }
            }
            assert!(
                owner.try_wait().unwrap().is_none(),
                "Contained root exited early"
            );
            assert!(Instant::now() < deadline, "Descendant did not start");
            thread::sleep(Duration::from_millis(10));
        };
        // SAFETY: OpenProcess returns a new owned handle used only to wait.
        let leaf_handle = unsafe {
            let handle = OpenProcess(PROCESS_SYNCHRONIZE, 0, pid);
            assert!(!handle.is_null());
            OwnedHandle::from_raw_handle(handle)
        };
        owner.terminate_tree().unwrap();
        assert_eq!(
            unsafe { WaitForSingleObject(leaf_handle.as_raw_handle(), 15_000) },
            WAIT_OBJECT_0
        );
        done_rx
            .recv_timeout(Duration::from_secs(15))
            .expect("Pipe remained open after cancellation");
        done_rx
            .recv_timeout(Duration::from_secs(15))
            .expect("Pipe remained open after cancellation");
        stdout_reader.join().unwrap();
        stderr_reader.join().unwrap();
        drop(owner);
        fs::remove_dir_all(directory).unwrap();
    }

    // Only the cleanup test launches this probe. The root waits until the job
    // is attached before spawning the leaf, exactly as idle mpv does.
    #[cfg(windows)]
    #[test]
    #[ignore = "process-tree cleanup test helper"]
    fn job_tree_probe() {
        use std::os::windows::process::CommandExt;
        let directory = PathBuf::from(
            env::var_os("TIDE_PLAYBACK_TREE_TEST_DIR")
                .expect("This helper must be launched by its owning test"),
        );
        if env::var_os("TIDE_PLAYBACK_TREE_TEST_LEAF").is_none() {
            let deadline = Instant::now() + Duration::from_secs(5);
            while !directory.join("go").is_file() {
                assert!(Instant::now() < deadline);
                thread::sleep(Duration::from_millis(10));
            }
            let leaf = Command::new(env::current_exe().unwrap())
                .args(["--exact", "tests::job_tree_probe", "--ignored"])
                .env("TIDE_PLAYBACK_TREE_TEST_LEAF", "1")
                .stdin(Stdio::null())
                .stdout(Stdio::inherit())
                .stderr(Stdio::inherit())
                .creation_flags(0x08000000)
                .spawn()
                .unwrap();
            fs::write(directory.join("leaf-pid"), leaf.id().to_string()).unwrap();
            // The owner must kill this whole process tree before this returns.
            thread::sleep(Duration::from_secs(30));
            let mut leaf = leaf;
            let _ = leaf.kill();
            let _ = leaf.wait();
        } else {
            thread::sleep(Duration::from_secs(30));
        }
    }

    #[test]
    fn validates_youtube_hosts_without_accepting_suffix_spoofs() {
        assert!(
            validate_source("https://music.youtube.com/watch?v=abc")
                .unwrap()
                .is_youtube
        );
        assert!(validate_source("https://youtu.be/abc").unwrap().is_youtube);
        assert!(
            !validate_source("https://youtube.com.example.org/watch?v=abc")
                .unwrap()
                .is_youtube
        );
    }

    #[test]
    fn rejects_unsupported_schemes_and_embedded_credentials() {
        assert!(validate_source("ftp://example.org/audio.mp3").is_err());
        assert!(validate_source("https://user:pass@example.org/song.mp3").is_err());
        assert!(validate_source("https://example.org/\ntrack").is_err());
    }

    #[test]
    fn accepts_existing_local_files_and_returns_absolute_path() {
        let path = std::env::temp_dir().join(format!(
            "tide-playback-test-{}-{}.mp3",
            std::process::id(),
            PIPE_COUNTER.fetch_add(1, Ordering::Relaxed)
        ));
        fs::write(&path, b"not decoded by this validation test").unwrap();
        let validated = validate_source(path.to_str().unwrap()).unwrap();
        assert!(Path::new(&validated.source).is_absolute());
        assert!(!validated.is_youtube);
        let _ = fs::remove_file(path);
    }

    #[test]
    fn stop_clears_audio_failure_without_retaining_a_resume_signal() {
        let mut snapshot = PlaybackSnapshot {
            output_unavailable: true,
            error: Some("Audio output unavailable".into()),
            position: 81.5,
            ..Default::default()
        };
        reset_snapshot(&mut snapshot);
        assert!(!snapshot.output_unavailable);
        assert!(snapshot.error.is_none());
        assert!(snapshot.paused);
        assert_eq!(snapshot.position, 0.0);
    }
    #[test]
    fn rejects_invalid_control_values() {
        assert!(finite_non_negative(&json!(-1.0)).is_none());
        assert!(finite_non_negative(&json!("NaN")).is_none());
        let mut snapshot = PlaybackSnapshot::default();
        apply_property(&mut snapshot, "volume", &json!(130.0));
        assert_eq!(snapshot.volume, 100.0);
        apply_property(&mut snapshot, "media-title", &json!("  "));
        assert!(snapshot.title.is_none());
    }

    #[cfg(windows)]
    #[test]
    fn ignores_end_file_and_property_events_from_superseded_entries() {
        let mut state = PlayerState {
            active_generation: Some(4),
            active_epoch: Some(2),
            active_entry_id: Some(11),
            ..PlayerState::default()
        };
        let mut snapshot = PlaybackSnapshot {
            generation: 5,
            loading: true,
            volume: 100.0,
            ..PlaybackSnapshot::default()
        };

        apply_ipc_message(
            &mut state,
            &mut snapshot,
            &json!({
                "event": "end-file",
                "reason": "error",
                "playlist_entry_id": 11,
                "file_error": "old URL with sensitive query data"
            }),
            5,
            2,
        );
        apply_ipc_message(
            &mut state,
            &mut snapshot,
            &json!({ "event": "property-change", "name": "media-title", "data": "old title" }),
            5,
            2,
        );

        assert!(snapshot.loading);
        assert!(snapshot.error.is_none());
        assert!(snapshot.title.is_none());
        apply_ipc_message(
            &mut state,
            &mut snapshot,
            &json!({"event":"property-change","name":"audio-codec-name","data":"opus"}),
            5,
            2,
        );
        assert!(
            snapshot.audio_codec.is_none(),
            "superseded quality must not label the new song"
        );
    }

    #[cfg(windows)]
    #[test]
    fn stop_epoch_suppresses_late_events_even_when_generation_is_unchanged() {
        let mut state = PlayerState {
            active_generation: Some(4),
            active_epoch: Some(8),
            active_entry_id: Some(13),
            ..PlayerState::default()
        };
        let mut snapshot = PlaybackSnapshot {
            generation: 4,
            loading: false,
            position: 12.0,
            volume: 100.0,
            ..PlaybackSnapshot::default()
        };

        apply_ipc_message(
            &mut state,
            &mut snapshot,
            &json!({ "event": "end-file", "reason": "error", "playlist_entry_id": 13 }),
            4,
            9,
        );
        apply_ipc_message(
            &mut state,
            &mut snapshot,
            &json!({ "event": "property-change", "name": "time-pos", "data": 99.0 }),
            4,
            9,
        );

        assert!(!snapshot.ended);
        assert!(snapshot.error.is_none());
        assert_eq!(snapshot.position, 12.0);
    }

    #[cfg(windows)]
    #[test]
    fn maps_file_events_to_the_waiting_generation_and_discards_stale_completion() {
        let mut state = PlayerState {
            awaiting_start: Some(6),
            active_generation: Some(6),
            active_epoch: Some(3),
            ..PlayerState::default()
        };
        let mut snapshot = PlaybackSnapshot {
            generation: 6,
            loading: true,
            volume: 100.0,
            ..PlaybackSnapshot::default()
        };
        apply_ipc_message(
            &mut state,
            &mut snapshot,
            &json!({ "event": "start-file", "playlist_entry_id": 12 }),
            6,
            3,
        );
        apply_ipc_message(
            &mut state,
            &mut snapshot,
            &json!({ "event": "file-loaded" }),
            6,
            3,
        );
        assert!(!snapshot.loading);
        apply_ipc_message(
            &mut state,
            &mut snapshot,
            &json!({ "event": "end-file", "reason": "eof", "playlist_entry_id": 12 }),
            6,
            3,
        );
        assert!(snapshot.ended);
        assert!(snapshot.paused);
    }
}
