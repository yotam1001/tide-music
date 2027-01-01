use serde::{Deserialize, Serialize};
#[cfg(any(windows, unix))]
use std::process::{Command, Stdio};
#[cfg(any(windows, unix))]
use std::time::Instant;
use std::{
    collections::BTreeMap,
    fs,
    io::{Read, Write},
    path::{Path, PathBuf},
    sync::{
        atomic::{AtomicBool, AtomicU64, Ordering},
        Arc,
    },
    time::Duration,
};
use tide_core::Track;
use zeroize::Zeroize;
pub mod browser_companion;
mod feedback;
#[cfg(feature = "native-login")]
pub mod native_login;
pub use feedback::{
    custom_playlist_id, valid_identifier, FeedbackOperation, FeedbackRequest, FeedbackResult,
    PlaylistDetails, Rating,
};

const MAX_SESSION: usize = 65536;
// Local encrypted metadata, removed before any headers reach a helper or HTTP.
const CONNECTION_REVISION: &str = "tide-connection-revision";
#[cfg(windows)]
const SESSION_FILE_NAME: &str = "session.dpapi";
#[cfg(not(windows))]
const SESSION_FILE_NAME: &str = "session.sealed";

/// Opaque login generation and selected identity; contains no credentials.
/// A normal cookie refresh keeps this generation, while explicit imports
/// create a new one. Legacy sessions have no generation until reimported.
#[derive(Clone, PartialEq, Eq)]
pub struct SavedConnection {
    pub revision: Option<String>,
    pub account_index: u32,
    pub page_id: Option<String>,
}
impl SavedConnection {
    fn from_headers(headers: &BTreeMap<String, String>, revision: Option<String>) -> Self {
        Self {
            revision,
            account_index: headers
                .get("x-goog-authuser")
                .and_then(|value| value.parse::<u32>().ok())
                .filter(|index| *index < 10)
                .unwrap_or(0),
            page_id: headers.get("x-goog-pageid").cloned(),
        }
    }
}

/// Fixed, credential-free outcomes for browser-assisted session imports.
#[derive(Debug, PartialEq, Eq)]
pub enum SessionImportError {
    InvalidHeaders,
    SessionRejected,
    VerificationUnavailable,
    SessionChanged,
    StorageError,
    Cancelled,
}
static LEASE_COUNTER: AtomicU64 = AtomicU64::new(1);

// Serialize read/compare/write across Tide instances. The Windows mutex is
// recursive, so guarded merges can reuse the ordinary protected import path.
#[cfg(windows)]
struct SessionWriteLock(windows_sys::Win32::Foundation::HANDLE);
#[cfg(windows)]
impl SessionWriteLock {
    fn acquire(_directory: &Path) -> Result<Self, &'static str> {
        Self::acquire_with_timeout(1000)
    }
    fn try_acquire(_directory: &Path) -> Result<Self, &'static str> {
        Self::acquire_with_timeout(0)
    }
    fn acquire_with_timeout(timeout_ms: u32) -> Result<Self, &'static str> {
        use windows_sys::Win32::{
            Foundation::{CloseHandle, WAIT_ABANDONED, WAIT_OBJECT_0},
            System::Threading::{CreateMutexW, WaitForSingleObject},
        };
        let name: Vec<u16> = "Local\\TideMusicSessionStorage"
            .encode_utf16()
            .chain(Some(0))
            .collect();
        // SAFETY: terminated name and a uniquely owned handle; no raw data is logged.
        unsafe {
            let handle = CreateMutexW(std::ptr::null(), 0, name.as_ptr());
            if handle.is_null() {
                return Err("Account storage lock unavailable");
            }
            match WaitForSingleObject(handle, timeout_ms) {
                WAIT_OBJECT_0 | WAIT_ABANDONED => Ok(Self(handle)),
                _ => {
                    CloseHandle(handle);
                    Err("Account storage is busy; retry the request")
                }
            }
        }
    }
}
#[cfg(windows)]
impl Drop for SessionWriteLock {
    fn drop(&mut self) {
        // SAFETY: this thread acquired this unique handle exactly once.
        unsafe {
            windows_sys::Win32::System::Threading::ReleaseMutex(self.0);
            windows_sys::Win32::Foundation::CloseHandle(self.0);
        }
    }
}

#[cfg(unix)]
std::thread_local! {
    static HELD_SESSION_LOCKS: std::cell::RefCell<Vec<((u64, u64), usize)>> =
        const { std::cell::RefCell::new(Vec::new()) };
}

#[cfg(unix)]
struct SessionWriteLock {
    lock_id: (u64, u64),
    _file: Option<fs::File>,
    _not_send: std::marker::PhantomData<*const ()>,
}

#[cfg(unix)]
impl SessionWriteLock {
    fn acquire(directory: &Path) -> Result<Self, &'static str> {
        Self::acquire_with_timeout(directory, Duration::from_millis(1000))
    }

    fn try_acquire(directory: &Path) -> Result<Self, &'static str> {
        Self::acquire_with_timeout(directory, Duration::ZERO)
    }

    fn acquire_with_timeout(directory: &Path, timeout: Duration) -> Result<Self, &'static str> {
        use std::os::unix::{
            fs::{MetadataExt, OpenOptionsExt, PermissionsExt},
            io::AsRawFd,
        };
        if directory_is_linked(directory) {
            return Err("Account storage lock unavailable");
        }
        let dir_file = fs::OpenOptions::new()
            .read(true)
            .custom_flags(libc::O_NOFOLLOW)
            .open(directory)
            .map_err(|_| "Account storage lock unavailable")?;
        let dir_meta = dir_file
            .metadata()
            .map_err(|_| "Account storage lock unavailable")?;
        // SAFETY: geteuid has no preconditions and always succeeds.
        let euid = unsafe { libc::geteuid() };
        if !dir_meta.is_dir() || dir_meta.uid() != euid {
            return Err("Account storage lock unavailable");
        }
        let lock_id = (dir_meta.dev(), dir_meta.ino());
        drop(dir_file);

        let reentrant = HELD_SESSION_LOCKS.with(|locks| {
            let mut locks = locks.borrow_mut();
            if let Some((_, depth)) = locks.iter_mut().find(|(id, _)| *id == lock_id) {
                *depth += 1;
                true
            } else {
                false
            }
        });
        if reentrant {
            return Ok(Self {
                lock_id,
                _file: None,
                _not_send: std::marker::PhantomData,
            });
        }

        let lock_path = directory.join(".session.lock");
        let file = fs::OpenOptions::new()
            .read(true)
            .write(true)
            .create(true)
            .mode(0o600)
            .custom_flags(libc::O_NOFOLLOW)
            .open(&lock_path)
            .map_err(|_| "Account storage lock unavailable")?;
        let meta = file
            .metadata()
            .map_err(|_| "Account storage lock unavailable")?;
        if !meta.is_file() || meta.uid() != euid {
            return Err("Account storage lock unavailable");
        }
        let _ = file.set_permissions(fs::Permissions::from_mode(0o600));

        let started = Instant::now();
        loop {
            // SAFETY: file holds a valid open descriptor for the duration of this call.
            let rc = unsafe { libc::flock(file.as_raw_fd(), libc::LOCK_EX | libc::LOCK_NB) };
            if rc == 0 {
                HELD_SESSION_LOCKS.with(|locks| locks.borrow_mut().push((lock_id, 1)));
                return Ok(Self {
                    lock_id,
                    _file: Some(file),
                    _not_send: std::marker::PhantomData,
                });
            }
            let errno = std::io::Error::last_os_error().raw_os_error();
            if errno == Some(libc::EINTR) {
                continue;
            }
            if errno == Some(libc::EWOULDBLOCK) || errno == Some(libc::EAGAIN) {
                let elapsed = started.elapsed();
                if elapsed >= timeout {
                    return Err("Account storage is busy; retry the request");
                }
                let remaining = timeout.saturating_sub(elapsed);
                std::thread::sleep(remaining.min(Duration::from_millis(10)));
                continue;
            }
            return Err("Account storage lock unavailable");
        }
    }
}

#[cfg(unix)]
impl Drop for SessionWriteLock {
    fn drop(&mut self) {
        HELD_SESSION_LOCKS.with(|locks| {
            let mut locks = locks.borrow_mut();
            if let Some(pos) = locks.iter().position(|(id, _)| *id == self.lock_id) {
                if locks[pos].1 > 1 {
                    locks[pos].1 -= 1;
                } else {
                    locks.swap_remove(pos);
                }
            }
        });
    }
}

#[cfg(not(any(windows, unix)))]
struct SessionWriteLock;
#[cfg(not(any(windows, unix)))]
impl SessionWriteLock {
    fn acquire(_directory: &Path) -> Result<Self, &'static str> {
        Ok(Self)
    }
    fn try_acquire(_directory: &Path) -> Result<Self, &'static str> {
        Ok(Self)
    }
}

#[derive(Clone, Deserialize, Serialize)]
pub struct Playlist {
    pub id: String,
    pub title: String,
    pub subtitle: String,
    #[serde(default)]
    pub artwork_url: Option<String>,
    #[serde(default)]
    pub owned: bool,
}
#[derive(Clone, Deserialize, Serialize)]
pub struct Card {
    #[serde(default)]
    pub duration_seconds: Option<u64>,
    pub id: String,
    pub title: String,
    pub subtitle: String,
    pub kind: String,
    pub shelf: String,
    #[serde(default)]
    pub artists: Vec<tide_core::Artist>,
    #[serde(default)]
    pub artwork_url: Option<String>,
    #[serde(default)]
    pub featured_artwork_url: Option<String>,
}
#[derive(Clone, Serialize)]
#[serde(tag = "action", rename_all = "lowercase")]
pub enum Request {
    /// Connect an existing Zen session. `None` asks the helper to find the
    /// signed-in profile itself ("Connect from Zen").
    Connect {
        database: Option<PathBuf>,
        index: u32,
    },
    SwitchAccount {
        index: u32,
    },
    Library,
    /// The account check and the first page of playlists: the answer Tide needs
    /// before it may play, without waiting for a large library. Sent as
    /// "library" with `first_page`, which a helper without it answers in full.
    #[serde(rename = "library")]
    LibraryStart,
    /// The playlists after a `LibraryStart` reply. Never verifies the account.
    LibraryMore(LibraryRest),
    LibraryAlbums,
    LibraryArtists,
    History,
    Explore,
    Mood {
        params: String,
    },
    Suggestions {
        query: String,
    },
    Search {
        query: String,
        kind: SearchKind,
        /// From the previous page's reply, to fetch the results after it.
        #[serde(skip_serializing_if = "Option::is_none")]
        continuation: Option<String>,
    },
    Album {
        id: String,
    },
    Playlist {
        id: String,
        page: u32,
    },
    PlaylistShuffle {
        id: Option<String>,
    },
    Radio {
        video_id: String,
    },
    /// Personalized continuation, like YouTube Music's own autoplay, seeded
    /// by `video_id` and skipping songs already queued or played.
    Autoplay {
        video_id: String,
        exclude: Vec<String>,
        /// The playlist the queue was started from, when there is one: its
        /// radio is blended in, like YouTube Music continuing a playlist.
        #[serde(skip_serializing_if = "Option::is_none")]
        playlist_id: Option<String>,
    },
    Liked {
        page: u32,
    },
    Supermix,
    Home,
    Artist {
        id: String,
    },
    Artists {
        video_id: String,
    },
    Lyrics {
        video_id: String,
        allow_external: bool,
    },
    Feedback {
        request: FeedbackRequest,
        #[serde(skip)]
        expected: SavedConnection,
    },
}
#[derive(Clone, Deserialize, Debug, PartialEq)]
pub struct LyricLine {
    pub text: String,
    pub start_ms: Option<u64>,
    #[serde(default)]
    pub end_ms: Option<u64>,
    #[serde(default)]
    pub words: Vec<LyricWord>,
}

#[derive(Clone, Deserialize, Debug, PartialEq)]
pub struct LyricWord {
    pub start_ms: u64,
    pub end_byte: usize,
}

#[derive(Clone, Copy, Debug, Deserialize, PartialEq, Eq, Hash)]
#[serde(rename_all = "lowercase")]
pub enum BrowseSection {
    Albums,
    Artists,
    History,
    Explore,
}

#[derive(Clone, Copy, Debug, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "lowercase")]
pub enum SearchKind {
    Songs,
    Albums,
    Artists,
    Playlists,
    Videos,
    /// YouTube Music's unfiltered mix: top result plus each kind, by section.
    All,
}

#[derive(Clone, Debug, Deserialize)]
pub struct ExploreCategory {
    pub title: String,
    pub group: String,
    pub params: String,
}

/// Where a partly loaded library continues.
#[derive(Clone, Serialize, Deserialize)]
pub struct LibraryRest {
    token: String,
    loaded: u32,
}

#[derive(Deserialize)]
#[serde(tag = "type", rename_all = "lowercase")]
pub enum Response {
    Connected,
    Lyrics {
        lines: Vec<LyricLine>,
        synced: bool,
        source: String,
        #[serde(default)]
        retry_after_seconds: u32,
    },
    Artist {
        #[serde(default)]
        artwork_url: Option<String>,
        #[serde(default)]
        releases: Vec<Card>,
        name: String,
        tracks: Vec<Track>,
        truncated: bool,
    },
    Artists {
        artists: Vec<tide_core::Artist>,
    },
    Session {
        headers: BTreeMap<String, String>,
    },
    Library {
        account: String,
        playlists: Vec<Playlist>,
        truncated: bool,
        /// Set only for `LibraryStart`, when more pages exist.
        #[serde(default)]
        more: Option<LibraryRest>,
    },
    Playlists {
        playlists: Vec<Playlist>,
        truncated: bool,
    },
    Tracks {
        tracks: Vec<Track>,
        truncated: bool,
        #[serde(default)]
        playlist: Option<PlaylistDetails>,
        #[serde(default)]
        total: Option<u64>,
    },
    /// The first songs of a playlist whose complete `Tracks` reply is still on
    /// its way. Only `execute_with_partial` reports it; it is never a result.
    Partial {
        /// The playlist asked for; none for Liked Songs.
        #[serde(default)]
        id: Option<String>,
        tracks: Vec<Track>,
        #[serde(default)]
        total: Option<u64>,
    },
    Feedback {
        result: FeedbackResult,
    },
    Home {
        cards: Vec<Card>,
    },
    Browse {
        section: BrowseSection,
        cards: Vec<Card>,
        truncated: bool,
    },
    Suggestions {
        items: Vec<String>,
    },
    Search {
        kind: SearchKind,
        cards: Vec<Card>,
        /// Where the next page starts, when YouTube Music has more results.
        #[serde(default)]
        continuation: Option<String>,
    },
    Explore {
        cards: Vec<Card>,
        categories: Vec<ExploreCategory>,
        categories_available: bool,
        truncated: bool,
    },
    Mood {
        cards: Vec<Card>,
        truncated: bool,
    },
    Error {
        code: String,
    },
}

// Keep refreshed credentials inside the provider; callers receive metadata only.
#[cfg(any(windows, unix, test))]
struct HelperReply {
    response: Response,
    refreshed: RefreshedHeaders,
}
#[derive(Default)]
struct RefreshedHeaders(Option<BTreeMap<String, String>>);
impl Drop for RefreshedHeaders {
    fn drop(&mut self) {
        if let Some(headers) = &mut self.0 {
            for value in headers.values_mut() {
                value.zeroize();
            }
        }
    }
}

// Deserialize only the optional credentials a second time. Serde skips the
// already-decoded track/card metadata without allocating another JSON tree.
#[cfg(any(windows, unix, test))]
#[derive(Default, Deserialize)]
#[serde(transparent)]
struct RefreshedJson(serde_json::Value);
#[cfg(any(windows, unix, test))]
impl Drop for RefreshedJson {
    fn drop(&mut self) {
        zeroize_json(&mut self.0);
    }
}
#[cfg(any(windows, unix, test))]
#[derive(Deserialize)]
struct RefreshEnvelope {
    #[serde(default)]
    refreshed_headers: RefreshedJson,
}

#[cfg(any(windows, unix, test))]
fn decode_helper_reply(bytes: &[u8]) -> Result<HelperReply, &'static str> {
    // Parse data independently so an invalid optional update cannot hide valid
    // library results or turn a transient error into a rejected session.
    let response: Response = serde_json::from_slice(bytes)
        .map_err(|_| "Account helper returned an unsupported response")?;
    let mut refreshed = RefreshedHeaders::default();
    if (matches!(
        response,
        Response::Library { .. }
            | Response::Playlists { .. }
            | Response::Tracks { .. }
            | Response::Home { .. }
            | Response::Browse { .. }
            | Response::Search { .. }
            | Response::Suggestions { .. }
            | Response::Explore { .. }
            | Response::Mood { .. }
            | Response::Artist { .. }
            | Response::Artists { .. }
            | Response::Lyrics { .. }
            | Response::Feedback { .. }
    ) || matches!(&response, Response::Error { code } if code.starts_with("feedback_") || code == "lyrics_unavailable"))
        && bytes.windows(19).any(|w| w == b"\"refreshed_headers\"")
    {
        if let Ok(document) = serde_json::from_slice::<RefreshEnvelope>(bytes) {
            if !document.refreshed_headers.0.is_null() {
                let mut encoded =
                    serde_json::to_vec(&document.refreshed_headers.0).unwrap_or_default();
                if encoded.len() <= MAX_SESSION {
                    refreshed.0 = parse_headers(&encoded).ok();
                }
                encoded.zeroize();
            }
        }
    }
    Ok(HelperReply {
        response,
        refreshed,
    })
}

/// The first songs of `playlist`. A damaged line, or one left over from another
/// playlist, is dropped: the complete reply does not depend on it.
#[cfg(any(windows, unix, test))]
fn decode_partial(bytes: &[u8], playlist: Option<&str>) -> Option<Response> {
    match serde_json::from_slice(bytes) {
        Ok(Response::Partial { id, tracks, total }) if id.as_deref() == playlist => {
            Some(Response::Partial { id, tracks, total })
        }
        _ => None,
    }
}

#[cfg(any(windows, unix, test))]
fn zeroize_json(value: &mut serde_json::Value) {
    match value {
        serde_json::Value::String(value) => value.zeroize(),
        serde_json::Value::Array(values) => values.iter_mut().for_each(zeroize_json),
        serde_json::Value::Object(values) => values.values_mut().for_each(zeroize_json),
        _ => {}
    }
}

#[cfg(unix)]
trait SessionKeyStore: Send + Sync {
    fn load_key(&self) -> Result<Option<zeroize::Zeroizing<[u8; 32]>>, &'static str>;
    fn load_or_create_key(&self) -> Result<zeroize::Zeroizing<[u8; 32]>, &'static str>;
    fn delete_key(&self) -> Result<(), &'static str>;
    /// A second key that may have sealed the session instead of `load_key`'s.
    fn load_other_key(&self) -> Result<Option<zeroize::Zeroizing<[u8; 32]>>, &'static str> {
        Ok(None)
    }
    /// The other key opened the session: make it the only one.
    fn keep_other_key(&self, _key: &[u8; 32]) {}
}

#[cfg(target_os = "macos")]
const KEYCHAIN_SERVICE: &str = "com.tidemusic.Tide.session";
/// Items under this account are readable by every Tide build. Ad-hoc signed
/// builds have a different code hash after every update, and macOS ties a
/// Keychain item to the code hashes allowed to read it (its partition list),
/// so the login password was asked for after each update. The owner chose
/// open access (2026-11-24): the item allows any application, and Tide
/// reads and writes it through Apple's `security` tool, whose `apple-tool:`
/// partition is always on the list. The key stays encrypted in the login
/// Keychain; any process running as this user can read it, as with DPAPI on
/// Windows.
#[cfg(target_os = "macos")]
const KEYCHAIN_ACCOUNT: &str = "session-key-v2";
/// Items created before 0.4.37, restricted to the build that created them.
#[cfg(target_os = "macos")]
const KEYCHAIN_LEGACY_ACCOUNT: &str = "session-key";
#[cfg(target_os = "macos")]
const ERR_SEC_ITEM_NOT_FOUND: i32 = -25300;

#[cfg(target_os = "macos")]
struct KeychainKeyStore;

#[cfg(target_os = "macos")]
fn keychain_key(account: &str) -> Result<Option<zeroize::Zeroizing<[u8; 32]>>, &'static str> {
    use security_framework::passwords::{generic_password, PasswordOptions};
    match generic_password(PasswordOptions::new_generic_password(
        KEYCHAIN_SERVICE,
        account,
    )) {
        Ok(mut bytes) => {
            if bytes.len() != 32 {
                bytes.zeroize();
                return Err("Account session key in Keychain is invalid");
            }
            let mut key = zeroize::Zeroizing::new([0u8; 32]);
            key.copy_from_slice(&bytes);
            bytes.zeroize();
            Ok(Some(key))
        }
        Err(err) if err.code() == ERR_SEC_ITEM_NOT_FOUND => Ok(None),
        Err(_) => Err("Could not read account session key from Keychain"),
    }
}

/// Run Apple's `security` tool with `input` on stdin; never put the key in
/// its arguments. Returns the exit code and stdout.
#[cfg(target_os = "macos")]
fn security_tool(
    arguments: &[&str],
    input: &[u8],
) -> Result<(Option<i32>, zeroize::Zeroizing<Vec<u8>>), &'static str> {
    use std::io::{Read, Write};
    use std::process::{Command, Stdio};
    let mut child = Command::new("/usr/bin/security")
        .args(arguments)
        .stdin(Stdio::piped())
        .stdout(Stdio::piped())
        .stderr(Stdio::null())
        .spawn()
        .map_err(|_| "Could not open the Keychain")?;
    let written = child
        .stdin
        .take()
        .ok_or("Could not open the Keychain")
        .and_then(|mut stdin| {
            stdin
                .write_all(input)
                .map_err(|_| "Could not open the Keychain")
        });
    let mut output = zeroize::Zeroizing::new(Vec::new());
    if let Some(stdout) = child.stdout.take() {
        let _ = stdout.take(4096).read_to_end(&mut output);
    }
    let status = child.wait().map_err(|_| "Could not open the Keychain")?;
    written?;
    Ok((status.code(), output))
}

/// The open-access key, read through `security` so no build is prompted.
#[cfg(target_os = "macos")]
fn open_keychain_key() -> Result<Option<zeroize::Zeroizing<[u8; 32]>>, &'static str> {
    const INVALID: &str = "Account session key in Keychain is invalid";
    let (code, output) = security_tool(
        &[
            "find-generic-password",
            "-w",
            "-s",
            KEYCHAIN_SERVICE,
            "-a",
            KEYCHAIN_ACCOUNT,
        ],
        b"",
    )?;
    match code {
        Some(0) => {}
        // errSecItemNotFound
        Some(44) => return Ok(None),
        _ => return Err("Could not read account session key from Keychain"),
    }
    let hex = output.strip_suffix(b"\n").unwrap_or(&output);
    if hex.len() != 64 {
        return Err(INVALID);
    }
    let mut key = zeroize::Zeroizing::new([0u8; 32]);
    for (index, pair) in hex.chunks(2).enumerate() {
        let text = std::str::from_utf8(pair).map_err(|_| INVALID)?;
        key[index] = u8::from_str_radix(text, 16).map_err(|_| INVALID)?;
    }
    Ok(Some(key))
}

#[cfg(target_os = "macos")]
fn delete_keychain_key(account: &str) -> Result<(), &'static str> {
    use security_framework::passwords::delete_generic_password;
    match delete_generic_password(KEYCHAIN_SERVICE, account) {
        Ok(()) => Ok(()),
        Err(err) if err.code() == ERR_SEC_ITEM_NOT_FOUND => Ok(()),
        Err(_) => Err("Could not remove account session key from Keychain"),
    }
}

/// Store `key` readable by any application. The Security framework's
/// non-deprecated API cannot build that access list, so Apple's `security`
/// tool does it. The key reaches it on stdin, never on its command line.
#[cfg(target_os = "macos")]
fn store_open_keychain_key(key: &[u8; 32]) -> Result<(), &'static str> {
    const FAILED: &str = "Could not store account session key in Keychain";
    let mut line = zeroize::Zeroizing::new(format!(
        "add-generic-password -U -A -s {KEYCHAIN_SERVICE} -a {KEYCHAIN_ACCOUNT} -l {KEYCHAIN_SERVICE} -X "
    ));
    for byte in key {
        line.push_str(&format!("{byte:02x}"));
    }
    line.push('\n');
    let (code, _) = security_tool(&["-i"], line.as_bytes()).map_err(|_| FAILED)?;
    // `security -i` reports command failures on stderr only; read back.
    match open_keychain_key()? {
        Some(stored) if code == Some(0) && *stored == *key => Ok(()),
        _ => Err(FAILED),
    }
}

#[cfg(target_os = "macos")]
impl SessionKeyStore for KeychainKeyStore {
    fn load_key(&self) -> Result<Option<zeroize::Zeroizing<[u8; 32]>>, &'static str> {
        if let Some(key) = open_keychain_key()? {
            return Ok(Some(key));
        }
        // One-time move of a pre-0.4.37 key. Reading it may ask for the login
        // password a last time; afterwards updates never ask again.
        let Some(key) = keychain_key(KEYCHAIN_LEGACY_ACCOUNT)? else {
            return Ok(None);
        };
        if store_open_keychain_key(&key).is_ok() {
            let _ = delete_keychain_key(KEYCHAIN_LEGACY_ACCOUNT);
        }
        Ok(Some(key))
    }

    fn load_or_create_key(&self) -> Result<zeroize::Zeroizing<[u8; 32]>, &'static str> {
        if let Some(key) = self.load_key()? {
            return Ok(key);
        }
        use ring::rand::{SecureRandom, SystemRandom};
        let mut key = zeroize::Zeroizing::new([0u8; 32]);
        SystemRandom::new()
            .fill(&mut *key)
            .map_err(|_| "Could not generate account session key")?;
        store_open_keychain_key(&key)?;
        Ok(key)
    }

    fn delete_key(&self) -> Result<(), &'static str> {
        delete_keychain_key(KEYCHAIN_LEGACY_ACCOUNT)?;
        let (code, _) = security_tool(
            &[
                "delete-generic-password",
                "-s",
                KEYCHAIN_SERVICE,
                "-a",
                KEYCHAIN_ACCOUNT,
            ],
            b"",
        )?;
        match code {
            Some(0) | Some(44) => Ok(()),
            _ => Err("Could not remove account session key from Keychain"),
        }
    }
}

/// Linux: the session key lives in the desktop keyring through the Secret
/// Service API (GNOME Keyring, KWallet, KeePassXC), like Keychain on macOS.
/// Desktops without a keyring fall back to a 0600 key file in the private
/// account folder, the same trade-off browsers make on such systems.
#[cfg(all(unix, not(target_os = "macos")))]
struct LinuxKeyStore;

#[cfg(all(unix, not(target_os = "macos")))]
const SECRET_ATTRIBUTES: [(&str, &str); 2] =
    [("application", "tide-music"), ("purpose", "session-key")];

#[cfg(all(unix, not(target_os = "macos")))]
const KEY_FILE_NAME: &str = "session.key";

#[cfg(all(unix, not(target_os = "macos")))]
impl LinuxKeyStore {
    fn key_from(mut bytes: Vec<u8>) -> Result<zeroize::Zeroizing<[u8; 32]>, &'static str> {
        if bytes.len() != 32 {
            bytes.zeroize();
            return Err("Account session key is invalid");
        }
        let mut key = zeroize::Zeroizing::new([0u8; 32]);
        key.copy_from_slice(&bytes);
        bytes.zeroize();
        Ok(key)
    }

    /// Run against the default keyring collection, or None without a keyring.
    fn with_keyring<T>(
        run: impl FnOnce(&secret_service::blocking::Collection<'_>) -> Result<T, &'static str>,
    ) -> Option<Result<T, &'static str>> {
        use secret_service::{blocking::SecretService, EncryptionType};
        let service = SecretService::connect(EncryptionType::Dh).ok()?;
        let collection = service.get_default_collection().ok()?;
        if collection.is_locked().unwrap_or(true) && collection.unlock().is_err() {
            return Some(Err("Unlock your desktop keyring to use your saved account"));
        }
        Some(run(&collection))
    }

    fn keyring_item(
        collection: &secret_service::blocking::Collection<'_>,
    ) -> Result<Option<Vec<u8>>, &'static str> {
        let items = collection
            .search_items(std::collections::HashMap::from(SECRET_ATTRIBUTES))
            .map_err(|_| "Could not read the account session key from your keyring")?;
        match items.first() {
            Some(item) => item
                .get_secret()
                .map(Some)
                .map_err(|_| "Could not read the account session key from your keyring"),
            None => Ok(None),
        }
    }

    fn store_in_keyring(key: &[u8; 32]) -> Option<Result<(), &'static str>> {
        Self::with_keyring(|collection| {
            collection
                .create_item(
                    "Tide Music account session key",
                    std::collections::HashMap::from(SECRET_ATTRIBUTES),
                    key,
                    true,
                    "application/octet-stream",
                )
                .map(drop)
                .map_err(|_| "Could not store the account session key in your keyring")
        })
    }

    fn key_file() -> Option<PathBuf> {
        let base = std::env::var_os("XDG_DATA_HOME")
            .filter(|dir| !dir.is_empty())
            .map(PathBuf::from)
            .or_else(|| {
                std::env::var_os("HOME")
                    .filter(|home| !home.is_empty())
                    .map(|home| PathBuf::from(home).join(".local/share"))
            })?;
        Some(base.join("TideMusic/account").join(KEY_FILE_NAME))
    }

    fn read_key_file() -> Result<Option<zeroize::Zeroizing<[u8; 32]>>, &'static str> {
        use std::os::unix::fs::MetadataExt;
        let Some(path) = Self::key_file() else {
            return Ok(None);
        };
        let meta = match fs::symlink_metadata(&path) {
            Ok(meta) => meta,
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => return Ok(None),
            Err(_) => return Err("Could not read the account session key"),
        };
        if !meta.is_file() || meta.mode() & 0o077 != 0 || meta.uid() != unsafe { libc::getuid() } {
            return Err("Account session key file is not private");
        }
        let bytes = fs::read(&path).map_err(|_| "Could not read the account session key")?;
        Self::key_from(bytes).map(Some)
    }

    fn write_key_file(key: &[u8; 32]) -> Result<(), &'static str> {
        use std::io::Write as _;
        use std::os::unix::fs::OpenOptionsExt;
        let path = Self::key_file().ok_or("User data directory is unavailable")?;
        let parent = path.parent().ok_or("User data directory is unavailable")?;
        private_directory(parent).map_err(|_| "Could not prepare account storage")?;
        let temporary = parent.join(format!("{KEY_FILE_NAME}.{}", std::process::id()));
        let _ = fs::remove_file(&temporary);
        let mut file = fs::OpenOptions::new()
            .write(true)
            .create_new(true)
            .mode(0o600)
            .open(&temporary)
            .map_err(|_| "Could not store the account session key")?;
        let written = file.write_all(key).and_then(|()| file.sync_all());
        drop(file);
        if written.is_err() || fs::rename(&temporary, &path).is_err() {
            let _ = fs::remove_file(&temporary);
            return Err("Could not store the account session key");
        }
        Ok(())
    }
}

#[cfg(all(unix, not(target_os = "macos")))]
impl SessionKeyStore for LinuxKeyStore {
    fn load_key(&self) -> Result<Option<zeroize::Zeroizing<[u8; 32]>>, &'static str> {
        if let Some(found) = Self::with_keyring(Self::keyring_item) {
            if let Some(bytes) = found? {
                return Self::key_from(bytes).map(Some);
            }
        }
        Self::read_key_file()
    }

    fn load_or_create_key(&self) -> Result<zeroize::Zeroizing<[u8; 32]>, &'static str> {
        if let Some(key) = self.load_key()? {
            return Ok(key);
        }
        use ring::rand::{SecureRandom, SystemRandom};
        let mut key = zeroize::Zeroizing::new([0u8; 32]);
        SystemRandom::new()
            .fill(&mut *key)
            .map_err(|_| "Could not generate account session key")?;
        match Self::store_in_keyring(&key) {
            Some(result) => result?,
            None => Self::write_key_file(&key)?,
        }
        Ok(key)
    }

    fn delete_key(&self) -> Result<(), &'static str> {
        if let Some(result) = Self::with_keyring(|collection| {
            let items = collection
                .search_items(std::collections::HashMap::from(SECRET_ATTRIBUTES))
                .map_err(|_| "Could not remove the account session key from your keyring")?;
            for item in items {
                item.delete()
                    .map_err(|_| "Could not remove the account session key from your keyring")?;
            }
            Ok(())
        }) {
            result?;
        }
        if let Some(path) = Self::key_file() {
            match fs::remove_file(path) {
                Ok(()) => {}
                Err(e) if e.kind() == std::io::ErrorKind::NotFound => {}
                Err(_) => return Err("Could not remove the account session key"),
            }
        }
        Ok(())
    }

    /// Signing in while the keyring was away stored a newer key in the file.
    fn load_other_key(&self) -> Result<Option<zeroize::Zeroizing<[u8; 32]>>, &'static str> {
        Self::read_key_file()
    }

    fn keep_other_key(&self, key: &[u8; 32]) {
        // Keep the file unless the keyring now really holds the same key.
        if matches!(Self::store_in_keyring(key), Some(Ok(()))) {
            if let Some(path) = Self::key_file() {
                let _ = fs::remove_file(path);
            }
        }
    }
}

#[cfg(unix)]
fn default_key_store() -> Arc<dyn SessionKeyStore> {
    #[cfg(target_os = "macos")]
    {
        Arc::new(KeychainKeyStore)
    }
    #[cfg(not(target_os = "macos"))]
    {
        Arc::new(LinuxKeyStore)
    }
}

#[derive(Clone)]
pub struct Provider {
    directory: PathBuf,
    #[cfg(unix)]
    key_store: Arc<dyn SessionKeyStore>,
}
pub struct CookieLease {
    path: PathBuf,
}
impl CookieLease {
    pub fn path(&self) -> &Path {
        &self.path
    }
}
impl Drop for CookieLease {
    fn drop(&mut self) {
        let _ = fs::remove_file(&self.path);
    }
}

/// An isolated private login profile. Drop only after its owned browser process
/// tree has exited; a failed cleanup is retried by the normal stale-lease sweep.
pub struct LoginDirectory {
    path: PathBuf,
    parent: PathBuf,
}
impl LoginDirectory {
    pub fn path(&self) -> &Path {
        &self.path
    }
}

impl Drop for LoginDirectory {
    fn drop(&mut self) {
        remove_private_login_directory(&self.path, &self.parent);
    }
}
fn remove_private_login_directory(path: &Path, parent: &Path) {
    if directory_is_linked(path) || directory_is_linked(parent) {
        return;
    }
    // Resolve both before any recursive deletion. Reject links outside the
    // designated account directory and remove only Tide's own login root.
    let (Ok(target), Ok(root)) = (path.canonicalize(), parent.canonicalize()) else {
        return;
    };
    if !target
        .parent()
        .is_some_and(|parent| same_directory(parent, &root))
        || !target
            .file_name()
            .is_some_and(|n| n.to_string_lossy().starts_with("login-"))
    {
        return;
    }
    for _ in 0..5 {
        if fs::remove_dir_all(&target).is_ok() || !target.exists() {
            break;
        }
        std::thread::sleep(Duration::from_millis(100));
    }
}

// Windows canonical strings can retain different casing/aliases. Compare actual
// directory identities instead of weakening containment to a string prefix.
#[cfg(windows)]
fn same_directory(left: &Path, right: &Path) -> bool {
    use std::os::windows::{fs::OpenOptionsExt, io::AsRawHandle};
    use windows_sys::Win32::Storage::FileSystem::{
        GetFileInformationByHandle, BY_HANDLE_FILE_INFORMATION, FILE_FLAG_BACKUP_SEMANTICS,
    };
    let identity = |path: &Path| {
        let file = fs::OpenOptions::new()
            .read(true)
            .custom_flags(FILE_FLAG_BACKUP_SEMANTICS)
            .open(path)
            .ok()?;
        let mut info = BY_HANDLE_FILE_INFORMATION::default();
        if unsafe { GetFileInformationByHandle(file.as_raw_handle().cast(), &mut info) } == 0 {
            return None;
        }
        Some((
            info.dwVolumeSerialNumber,
            info.nFileIndexHigh,
            info.nFileIndexLow,
        ))
    };
    identity(left)
        .zip(identity(right))
        .is_some_and(|(left, right)| left == right)
}
#[cfg(unix)]
fn same_directory(left: &Path, right: &Path) -> bool {
    use std::os::unix::fs::{MetadataExt, OpenOptionsExt};
    let identity = |path: &Path| -> Option<(u64, u64)> {
        let file = fs::OpenOptions::new()
            .read(true)
            .custom_flags(libc::O_NOFOLLOW)
            .open(path)
            .ok()?;
        let meta = file.metadata().ok()?;
        if !meta.is_dir() {
            return None;
        }
        Some((meta.dev(), meta.ino()))
    };
    identity(left)
        .zip(identity(right))
        .is_some_and(|(left, right)| left == right)
}
#[cfg(not(any(windows, unix)))]
fn same_directory(left: &Path, right: &Path) -> bool {
    left == right
}

fn directory_is_linked(path: &Path) -> bool {
    let Ok(metadata) = fs::symlink_metadata(path) else {
        return true;
    };
    #[cfg(windows)]
    {
        use std::os::windows::fs::MetadataExt;
        !metadata.is_dir() || metadata.file_attributes() & 0x400 != 0
    }
    #[cfg(not(windows))]
    {
        !metadata.is_dir() || metadata.file_type().is_symlink()
    }
}

impl Provider {
    pub fn new() -> Result<Self, String> {
        #[cfg(windows)]
        let directory = std::env::var_os("APPDATA")
            .map(PathBuf::from)
            .ok_or("Windows application-data directory is unavailable")?
            .join("TideMusic/account");
        #[cfg(target_os = "macos")]
        let directory = {
            let home = std::env::var_os("HOME")
                .filter(|home| !home.is_empty())
                .map(PathBuf::from)
                .ok_or("macOS home directory is unavailable")?;
            let app_root = home.join("Library/Application Support/TideMusic");
            private_directory(&app_root)?;
            app_root.join("account")
        };
        #[cfg(all(unix, not(target_os = "macos")))]
        let directory = {
            let base = std::env::var_os("XDG_DATA_HOME")
                .filter(|dir| !dir.is_empty())
                .map(PathBuf::from)
                .or_else(|| {
                    std::env::var_os("HOME")
                        .filter(|home| !home.is_empty())
                        .map(|home| PathBuf::from(home).join(".local/share"))
                })
                .ok_or("User data directory is unavailable")?;
            let app_root = base.join("TideMusic");
            private_directory(&app_root)?;
            app_root.join("account")
        };
        #[cfg(not(any(windows, unix)))]
        let directory = return Err("Account storage is unsupported on this platform".into());
        private_directory(&directory)?;
        remove_stale_leases(&directory);
        Ok(Self {
            directory,
            #[cfg(unix)]
            key_store: default_key_store(),
        })
    }

    #[cfg(all(unix, test))]
    fn with_key_store(directory: PathBuf, key_store: Arc<dyn SessionKeyStore>) -> Self {
        Self {
            directory,
            key_store,
        }
    }

    pub fn is_connected(&self) -> bool {
        #[cfg(windows)]
        {
            self.directory.join(SESSION_FILE_NAME).is_file()
        }
        #[cfg(not(windows))]
        {
            !directory_is_linked(&self.directory)
                && fs::symlink_metadata(self.directory.join(SESSION_FILE_NAME))
                    .is_ok_and(|meta| meta.is_file())
        }
    }
    #[cfg(any(windows, target_os = "macos", target_os = "linux"))]
    pub fn owns_login_directory(&self, path: &Path) -> bool {
        if directory_is_linked(path) || directory_is_linked(&self.directory) {
            return false;
        }
        let Ok(target) = path.canonicalize() else {
            return false;
        };
        target
            .parent()
            .is_some_and(|parent| same_directory(parent, &self.directory))
            && target
                .file_name()
                .and_then(|name| name.to_str())
                .and_then(|name| name.strip_prefix("login-"))
                .and_then(|name| name.split_once('-'))
                .is_some_and(|(pid, counter)| {
                    pid.parse::<u32>().is_ok_and(|pid| pid != 0) && counter.parse::<u64>().is_ok()
                })
    }
    #[cfg(not(any(windows, target_os = "macos", target_os = "linux")))]
    pub fn owns_login_directory(&self, _path: &Path) -> bool {
        false
    }
    /// Allocate a fresh profile underneath the existing private account store.
    /// The caller owns its lifetime, never a user-selected browser directory.
    #[cfg(any(windows, target_os = "macos", target_os = "linux"))]
    pub fn new_login_directory(&self) -> Result<LoginDirectory, String> {
        if directory_is_linked(&self.directory) {
            return Err("Login profile storage must be an ordinary private directory".into());
        }
        for _ in 0..16 {
            let path = self.directory.join(format!(
                "login-{}-{}",
                std::process::id(),
                LEASE_COUNTER.fetch_add(1, Ordering::Relaxed)
            ));
            #[cfg(windows)]
            let created = fs::create_dir(&path);
            #[cfg(unix)]
            let created = {
                use std::os::unix::fs::DirBuilderExt;
                fs::DirBuilder::new().mode(0o700).create(&path)
            };
            match created {
                Ok(()) => {
                    let directory = LoginDirectory {
                        path,
                        parent: self.directory.clone(),
                    };
                    private_directory(directory.path())?;
                    return Ok(directory);
                }
                Err(error) if error.kind() == std::io::ErrorKind::AlreadyExists => continue,
                Err(_) => break,
            }
        }
        Err("Could not create an isolated login profile".into())
    }
    #[cfg(not(any(windows, target_os = "macos", target_os = "linux")))]
    pub fn new_login_directory(&self) -> Result<LoginDirectory, String> {
        Err("Native sign-in is unavailable on this system; use the browser companion".into())
    }
    pub fn account_index(&self) -> u32 {
        let Ok(mut headers) = self.headers() else {
            return 0;
        };
        let index = headers
            .get("x-goog-authuser")
            .and_then(|value| value.parse::<u32>().ok())
            .filter(|value| *value < 10)
            .unwrap_or(0);
        for value in headers.values_mut() {
            value.zeroize();
        }
        index
    }
    #[cfg(any(windows, unix))]
    fn save_verified_session(
        &self,
        mut headers: BTreeMap<String, String>,
        cancel: &AtomicBool,
    ) -> Result<Response, String> {
        let encoded = serde_json::to_vec(&headers);
        for value in headers.values_mut() {
            value.zeroize();
        }
        let mut encoded = encoded.map_err(|_| "Could not prepare account session")?;
        let result = if cancel.load(Ordering::Acquire) {
            Err("Account connection cancelled".into())
        } else if encoded.len() > MAX_SESSION {
            Err("Account session exceeds the input limit".into())
        } else {
            self.import_bytes(&encoded)
        };
        encoded.zeroize();
        result?;
        Ok(Response::Connected)
    }
    #[cfg(any(windows, unix))]
    fn save_verified_session_for_connection(
        &self,
        mut headers: BTreeMap<String, String>,
        cancel: &AtomicBool,
        expected: &Option<SavedConnection>,
    ) -> Result<Response, String> {
        let lock = SessionWriteLock::acquire(&self.directory).map_err(str::to_string);
        let current = lock
            .as_ref()
            .map_err(|error| error.clone())
            .and_then(|_| self.saved_connection());
        if current.as_ref().ok() != Some(expected) {
            for value in headers.values_mut() {
                value.zeroize();
            }
            return Err("Saved account changed during connection; retry the request".into());
        }
        self.save_verified_session(headers, cancel)
    }
    pub fn import_session(&self, path: &Path) -> Result<(), String> {
        let mut bytes = read_limited(path, MAX_SESSION)?;
        let result = self.import_bytes(&bytes);
        bytes.zeroize();
        result
    }

    /// Read a local headers, cURL, or browser JSON file, verify it online with
    /// YouTube Music, and replace the saved session only if verification succeeds.
    #[cfg(any(windows, unix))]
    pub fn import_session_file_verified(
        &self,
        path: &Path,
        cancel: Arc<AtomicBool>,
    ) -> Result<(), SessionImportError> {
        if cancel.load(Ordering::Acquire) {
            return Err(SessionImportError::Cancelled);
        }
        let file = fs::File::open(path).map_err(|_| SessionImportError::StorageError)?;
        let mut bytes = Vec::new();
        if file
            .take((MAX_SESSION + 1) as u64)
            .read_to_end(&mut bytes)
            .is_err()
        {
            bytes.zeroize();
            return Err(SessionImportError::StorageError);
        }
        if bytes.len() > MAX_SESSION {
            bytes.zeroize();
            return Err(SessionImportError::InvalidHeaders);
        }
        let result = self.import_browser_session(&bytes, cancel);
        bytes.zeroize();
        result
    }

    #[cfg(not(any(windows, unix)))]
    pub fn import_session_file_verified(
        &self,
        _path: &Path,
        _cancel: Arc<AtomicBool>,
    ) -> Result<(), SessionImportError> {
        Err(SessionImportError::StorageError)
    }

    /// Verify before replacing a saved session. A connection changed while the
    /// network request was in flight must not be overwritten by its result.
    #[cfg(any(windows, unix))]
    pub fn import_browser_session(
        &self,
        bytes: &[u8],
        cancel: Arc<AtomicBool>,
    ) -> Result<(), SessionImportError> {
        if bytes.len() > MAX_SESSION {
            return Err(SessionImportError::InvalidHeaders);
        }
        let baseline = self.import_baseline()?;
        let mut headers = parse_headers(bytes).map_err(|_| SessionImportError::InvalidHeaders)?;
        #[derive(Serialize)]
        struct ImportPayload<'a> {
            action: &'static str,
            headers: &'a BTreeMap<String, String>,
        }
        let encoded = serde_json::to_vec(&ImportPayload {
            action: "verify_import",
            headers: &headers,
        });
        for value in headers.values_mut() {
            value.zeroize();
        }
        let mut input = encoded.map_err(|_| SessionImportError::InvalidHeaders)?;
        if input.len() > MAX_SESSION {
            input.zeroize();
            return Err(SessionImportError::InvalidHeaders);
        }
        let result = execute_helper(
            &input,
            cancel.clone(),
            Duration::from_secs(60),
            Reuse::Never,
            &mut |_| {},
        );
        input.zeroize();
        match result
            .map_err(|_| {
                if cancel.load(Ordering::Acquire) {
                    SessionImportError::Cancelled
                } else {
                    SessionImportError::VerificationUnavailable
                }
            })?
            .response
        {
            Response::Session { headers } => {
                self.commit_browser_session(headers, baseline, &cancel)
            }
            Response::Error { code } if code == "session" => {
                Err(SessionImportError::SessionRejected)
            }
            _ => Err(SessionImportError::VerificationUnavailable),
        }
    }

    #[cfg(not(any(windows, unix)))]
    pub fn import_browser_session(
        &self,
        _bytes: &[u8],
        _cancel: Arc<AtomicBool>,
    ) -> Result<(), SessionImportError> {
        Err(SessionImportError::StorageError)
    }

    #[cfg(any(windows, unix))]
    fn import_baseline(&self) -> Result<Option<Vec<u8>>, SessionImportError> {
        let _lock = SessionWriteLock::acquire(&self.directory)
            .map_err(|_| SessionImportError::StorageError)?;
        let path = self.directory.join(SESSION_FILE_NAME);
        match fs::metadata(&path) {
            Ok(_) => read_limited(&path, MAX_SESSION + 8192)
                .map(Some)
                .map_err(|_| SessionImportError::StorageError),
            Err(error) if error.kind() == std::io::ErrorKind::NotFound => Ok(None),
            _ => Err(SessionImportError::StorageError),
        }
    }

    #[cfg(any(windows, unix))]
    fn commit_browser_session(
        &self,
        mut headers: BTreeMap<String, String>,
        baseline: Option<Vec<u8>>,
        cancel: &AtomicBool,
    ) -> Result<(), SessionImportError> {
        let encoded = serde_json::to_vec(&headers);
        for value in headers.values_mut() {
            value.zeroize();
        }
        let mut encoded = encoded.map_err(|_| SessionImportError::InvalidHeaders)?;
        let result = (|| {
            let _lock = SessionWriteLock::acquire(&self.directory)
                .map_err(|_| SessionImportError::StorageError)?;
            if cancel.load(Ordering::Acquire) {
                return Err(SessionImportError::Cancelled);
            }
            if self.import_baseline()? != baseline {
                return Err(SessionImportError::SessionChanged);
            }
            self.import_bytes(&encoded)
                .map_err(|_| SessionImportError::StorageError)
        })();
        encoded.zeroize();
        result
    }
    fn import_bytes(&self, bytes: &[u8]) -> Result<(), String> {
        self.write_session(bytes, true)
    }
    fn protect_session(&self, clear: &[u8]) -> Result<Vec<u8>, &'static str> {
        #[cfg(windows)]
        {
            protect(clear)
        }
        #[cfg(unix)]
        {
            seal_bytes(&*self.key_store, clear)
        }
        #[cfg(not(any(windows, unix)))]
        {
            let _ = clear;
            Err("Account storage is unsupported on this platform")
        }
    }
    fn unprotect_session(&self, encrypted: &[u8]) -> Result<Vec<u8>, &'static str> {
        #[cfg(windows)]
        {
            unprotect(encrypted)
        }
        #[cfg(unix)]
        {
            unseal_bytes(&*self.key_store, encrypted)
        }
        #[cfg(not(any(windows, unix)))]
        {
            let _ = encrypted;
            Err("Account storage is unsupported on this platform")
        }
    }
    fn write_session(&self, bytes: &[u8], new_connection: bool) -> Result<(), String> {
        let _session_lock = SessionWriteLock::acquire(&self.directory).map_err(str::to_string)?;
        (|| {
            #[cfg(unix)]
            if directory_is_linked(&self.directory) {
                return Err("Account storage must be an ordinary private directory".to_string());
            }
            let mut headers = parse_headers(bytes)?;
            let revision = if new_connection {
                let timestamp = std::time::SystemTime::now()
                    .duration_since(std::time::UNIX_EPOCH)
                    .unwrap_or_default()
                    .as_nanos();
                Some(format!(
                    "v1-{timestamp}-{}-{}",
                    std::process::id(),
                    LEASE_COUNTER.fetch_add(1, Ordering::Relaxed)
                ))
            } else {
                self.saved_connection()
                    .map_err(|_| "Saved account changed during refresh")?
                    .and_then(|connection| connection.revision)
            };
            if let Some(revision) = revision {
                headers.insert(CONNECTION_REVISION.into(), revision);
            }
            let mut clear = serde_json::to_vec(&headers).map_err(|_| "Could not encode session")?;
            for value in headers.values_mut() {
                value.zeroize();
            }
            let encrypted = self.protect_session(&clear);
            clear.zeroize();
            let encrypted = encrypted?;
            let temporary = self.directory.join("session.pending");
            let destination = self.directory.join(SESSION_FILE_NAME);
            #[cfg(windows)]
            {
                fs::write(&temporary, encrypted).map_err(|_| "Could not save protected session")?;
                // Rename in the same protected directory replaces the destination
                // atomically; keep the previous session if replacement fails.
                fs::rename(temporary, destination)
                    .map_err(|_| "Could not finish session import".to_string())
            }
            #[cfg(unix)]
            {
                use std::os::unix::fs::{OpenOptionsExt, PermissionsExt};
                if fs::symlink_metadata(&temporary).is_ok() {
                    let _ = fs::remove_file(&temporary);
                }
                let write_result = (|| -> Result<(), String> {
                    let mut file = fs::OpenOptions::new()
                        .write(true)
                        .create_new(true)
                        .mode(0o600)
                        .custom_flags(libc::O_NOFOLLOW)
                        .open(&temporary)
                        .map_err(|_| "Could not save protected session")?;
                    file.write_all(&encrypted)
                        .map_err(|_| "Could not save protected session")?;
                    file.set_permissions(fs::Permissions::from_mode(0o600))
                        .map_err(|_| "Could not save protected session")?;
                    file.sync_all()
                        .map_err(|_| "Could not save protected session")?;
                    drop(file);
                    if directory_is_linked(&self.directory) {
                        return Err("Account storage must be an ordinary private directory".into());
                    }
                    // Rename in the same protected directory replaces the destination
                    // atomically; keep the previous session if replacement fails.
                    fs::rename(&temporary, &destination)
                        .map_err(|_| "Could not finish session import".to_string())
                })();
                if write_result.is_err() {
                    let _ = fs::remove_file(&temporary);
                }
                write_result
            }
            #[cfg(not(any(windows, unix)))]
            {
                let _ = (temporary, destination, encrypted);
                Err("Account storage is unsupported on this platform".to_string())
            }
        })()
    }
    pub fn disconnect(&self) -> Result<(), String> {
        #[cfg(any(windows, unix))]
        close_warm_helpers();
        remove_stale_leases(&self.directory);
        #[cfg(unix)]
        if let Err(error) = fs::symlink_metadata(&self.directory) {
            if error.kind() == std::io::ErrorKind::NotFound {
                let _ = self.key_store.delete_key();
                return Ok(());
            }
            return Err("Could not inspect account storage".into());
        }
        // Use the same cross-process guard as imports and refreshed-cookie
        // commits. Otherwise an import can pass its baseline check, race a
        // disconnect, and recreate the session the user just removed.
        let _session_lock = SessionWriteLock::acquire(&self.directory).map_err(str::to_string)?;
        let path = self.directory.join(SESSION_FILE_NAME);
        #[cfg(windows)]
        {
            if path.exists() {
                fs::remove_file(path).map_err(|_| "Could not remove the saved session")?;
            }
        }
        #[cfg(not(windows))]
        {
            if directory_is_linked(&self.directory) {
                return Err("Account storage must be an ordinary private directory".into());
            }
            match fs::symlink_metadata(&path) {
                Ok(meta) => {
                    if meta.is_dir() {
                        return Err("Could not remove the saved session".into());
                    }
                    fs::remove_file(&path).map_err(|_| "Could not remove the saved session")?;
                }
                Err(error) if error.kind() == std::io::ErrorKind::NotFound => {}
                Err(_) => return Err("Could not remove the saved session".into()),
            }
        }
        #[cfg(unix)]
        {
            let _ = self.key_store.delete_key();
        }
        Ok(())
    }
    fn headers(&self) -> Result<BTreeMap<String, String>, String> {
        let (headers, _) = self.read_session()?;
        Ok(headers)
    }
    fn read_session(&self) -> Result<(BTreeMap<String, String>, Option<String>), String> {
        let path = self.directory.join(SESSION_FILE_NAME);
        #[cfg(unix)]
        let encrypted = read_limited_private(&self.directory, &path, MAX_SESSION + 8192)?;
        #[cfg(not(unix))]
        let encrypted = read_limited(&path, MAX_SESSION + 8192)?;
        let mut clear = self.unprotect_session(&encrypted).map_err(str::to_string)?;
        let headers: Result<BTreeMap<String, String>, String> = serde_json::from_slice(&clear)
            .map_err(|_| "Saved session is invalid. Reconnect your account".to_string());
        clear.zeroize();
        let mut headers = headers?;
        let revision = headers.remove(CONNECTION_REVISION);
        if revision.as_ref().is_some_and(|value| {
            let mut parts = value.split('-');
            value.len() > 100
                || parts.next() != Some("v1")
                || (0..3).any(|_| {
                    parts.next().is_none_or(|part| {
                        part.is_empty() || !part.bytes().all(|c| c.is_ascii_digit())
                    })
                })
                || parts.next().is_some()
        }) {
            for value in headers.values_mut() {
                value.zeroize();
            }
            return Err("Saved connection metadata is invalid".into());
        }
        Ok((headers, revision))
    }
    /// Read only a credential-free descriptor for application adoption checks.
    pub fn saved_connection(&self) -> Result<Option<SavedConnection>, String> {
        if !self.is_connected() {
            return Ok(None);
        }
        let (mut headers, revision) = self.read_session()?;
        let connection = SavedConnection::from_headers(&headers, revision);
        for value in headers.values_mut() {
            value.zeroize();
        }
        Ok(Some(connection))
    }
    /// Capture identity and playback cookies under the same session guard (single decrypt).
    pub fn playback_connection(
        &self,
    ) -> Result<(Option<SavedConnection>, Option<CookieLease>), String> {
        let _guard = SessionWriteLock::try_acquire(&self.directory)?;
        if !self.is_connected() {
            return Ok((None, None));
        }
        let (mut headers, revision) = self.read_session()?;
        let connection = SavedConnection::from_headers(&headers, revision);
        let lease = self.cookie_lease_from_headers(&mut headers)?;
        Ok((Some(connection), lease))
    }
    pub fn cookie_lease(&self) -> Result<Option<CookieLease>, String> {
        if !self.is_connected() {
            return Ok(None);
        }
        let mut headers = self.headers()?;
        self.cookie_lease_from_headers(&mut headers)
    }
    fn cookie_lease_from_headers(
        &self,
        headers: &mut BTreeMap<String, String>,
    ) -> Result<Option<CookieLease>, String> {
        let jar = headers
            .get("cookie")
            .ok_or("Saved session has no cookie")
            .and_then(|cookie| cookie_jar(cookie));
        for value in headers.values_mut() {
            value.zeroize();
        }
        let mut jar = jar.map_err(str::to_string)?;
        let name = format!(
            "playback-{}-{}.txt",
            std::process::id(),
            LEASE_COUNTER.fetch_add(1, Ordering::Relaxed)
        );
        let path = self.directory.join(name);
        let mut created = false;
        let result = (|| -> Result<Option<CookieLease>, &'static str> {
            #[cfg(unix)]
            if directory_is_linked(&self.directory) {
                return Err("Account storage must be an ordinary private directory");
            }
            let mut options = fs::OpenOptions::new();
            options.write(true).create_new(true);
            #[cfg(unix)]
            {
                use std::os::unix::fs::OpenOptionsExt;
                options.mode(0o600).custom_flags(libc::O_NOFOLLOW);
            }
            let mut file = options
                .open(&path)
                .map_err(|_| "Could not prepare signed-in playback")?;
            created = true;
            file.write_all(jar.as_bytes())
                .map_err(|_| "Could not prepare signed-in playback")?;
            #[cfg(unix)]
            {
                use std::os::unix::fs::PermissionsExt;
                file.set_permissions(fs::Permissions::from_mode(0o600))
                    .map_err(|_| "Could not prepare signed-in playback")?;
            }
            Ok(Some(CookieLease { path: path.clone() }))
        })();
        jar.zeroize();
        if result.is_err() && created {
            let _ = fs::remove_file(path);
        }
        result.map_err(str::to_string)
    }

    pub fn refresh_cookie_lease(&self, lease: &CookieLease) -> Result<(), String> {
        let mut headers = self.headers()?;
        self.refresh_cookie_lease_with_headers(lease, &mut headers)
    }

    fn refresh_cookie_lease_with_headers(
        &self,
        lease: &CookieLease,
        headers: &mut BTreeMap<String, String>,
    ) -> Result<(), String> {
        #[cfg(unix)]
        if directory_is_linked(&self.directory) {
            for value in headers.values_mut() {
                value.zeroize();
            }
            return Err("Account storage must be an ordinary private directory".into());
        }
        let root = self
            .directory
            .canonicalize()
            .map_err(|_| "Account storage unavailable")?;
        let path = lease
            .path
            .canonicalize()
            .map_err(|_| "Playback cookie lease unavailable")?;
        if lease.path.parent() != Some(self.directory.as_path())
            || path.parent() != Some(root.as_path())
            || fs::symlink_metadata(&lease.path)
                .map_err(|_| "Playback cookie lease unavailable")?
                .file_type()
                .is_symlink()
            || !path.is_file()
            || !path.file_name().is_some_and(|name| {
                let name = name.to_string_lossy();
                name.starts_with(&format!("playback-{}-", std::process::id()))
                    && name.ends_with(".txt")
            })
        {
            for value in headers.values_mut() {
                value.zeroize();
            }
            return Err("Playback cookie lease is outside account storage".into());
        }
        let jar = headers
            .get("cookie")
            .ok_or("Saved session has no cookie")
            .and_then(|cookie| cookie_jar(cookie));
        for value in headers.values_mut() {
            value.zeroize();
        }
        let mut jar = jar.map_err(str::to_string)?;
        let temporary = self.directory.join(format!(
            "playback-{}-{}.pending",
            std::process::id(),
            LEASE_COUNTER.fetch_add(1, Ordering::Relaxed)
        ));
        let result = (|| -> Result<(), &'static str> {
            let mut options = fs::OpenOptions::new();
            options.write(true).create_new(true);
            #[cfg(unix)]
            {
                use std::os::unix::fs::OpenOptionsExt;
                options.mode(0o600).custom_flags(libc::O_NOFOLLOW);
            }
            let mut file = options
                .open(&temporary)
                .map_err(|_| "Could not update signed-in playback")?;
            file.write_all(jar.as_bytes())
                .map_err(|_| "Could not update signed-in playback")?;
            #[cfg(unix)]
            {
                use std::os::unix::fs::PermissionsExt;
                file.set_permissions(fs::Permissions::from_mode(0o600))
                    .map_err(|_| "Could not update signed-in playback")?;
            }
            // Ephemeral runtime-only lease: atomic rename prevents partial reads
            // without stalling callers on synchronous fsync().
            drop(file);
            fs::rename(&temporary, &lease.path).map_err(|_| "Could not update signed-in playback")
        })();
        jar.zeroize();
        if result.is_err() {
            let _ = fs::remove_file(&temporary);
        }
        result.map_err(str::to_string)
    }

    /// Adopt only the exact connection observed by the application. An import
    /// racing this refresh must not pair another identity's cookies with it.
    pub fn refresh_cookie_lease_for_connection(
        &self,
        lease: &CookieLease,
        expected: &SavedConnection,
    ) -> Result<(), String> {
        let _session_lock =
            SessionWriteLock::try_acquire(&self.directory).map_err(str::to_string)?;
        if !self.is_connected() {
            return Err("Saved connection changed; retry adoption".into());
        }
        let (mut headers, revision) = self.read_session()?;
        let current = SavedConnection::from_headers(&headers, revision);
        if &current != expected {
            for value in headers.values_mut() {
                value.zeroize();
            }
            return Err("Saved connection changed; retry adoption".into());
        }
        self.refresh_cookie_lease_with_headers(lease, &mut headers)
    }

    /// Merge only scoped extractor changes based on the still-current session.
    /// Missing rows are not deletions: extractors may omit expired cookies.
    pub fn merge_playback_cookies(
        &self,
        account_index: u32,
        baseline: &[u8],
        updated: &[u8],
    ) -> Result<bool, String> {
        let _session_lock = SessionWriteLock::acquire(&self.directory).map_err(str::to_string)?;
        let (Ok(before), Ok(after)) = (
            scoped_cookie_snapshot(baseline),
            scoped_cookie_snapshot(updated),
        ) else {
            return Ok(false);
        };
        let mut protected = RefreshedHeaders(Some(self.headers()?));
        let headers = protected.0.as_mut().ok_or("Saved session unavailable")?;
        if headers
            .get("x-goog-authuser")
            .and_then(|v| v.parse::<u32>().ok())
            != Some(account_index)
        {
            return Ok(false);
        }
        let current_jar = headers
            .get("cookie")
            .ok_or("Saved session unavailable")
            .and_then(|v| cookie_jar(v))
            .map_err(str::to_string)?;
        let mut current_jar = zeroize::Zeroizing::new(current_jar);
        let mut current = scoped_cookie_snapshot(current_jar.as_bytes()).map_err(str::to_string)?;
        current_jar.zeroize();
        let signing = "__Secure-3PAPISID";
        if !before.0.contains_key(signing) || before.0.get(signing) != current.0.get(signing) {
            return Ok(false);
        }
        let auth_changed = after
            .0
            .iter()
            .any(|(name, value)| authentication_cookie(name) && before.0.get(name) != Some(value));
        // Authentication cookies rotate as a cohort. Reject a stale cohort
        // rather than combining independently refreshed account credentials.
        if auth_changed
            && before.0.iter().chain(current.0.iter()).any(|(name, _)| {
                authentication_cookie(name) && before.0.get(name) != current.0.get(name)
            })
        {
            return Ok(false);
        }
        let mut changed = false;
        for (name, value) in &after.0 {
            if before.0.get(name) != Some(value) && current.0.get(name) == before.0.get(name) {
                if let Some(mut old) = current.0.insert(name.clone(), value.clone()) {
                    old.zeroize();
                }
                changed = true;
            }
        }
        if !changed {
            return Ok(false);
        }
        let mut cookie = String::new();
        for (name, value) in &current.0 {
            if !cookie.is_empty() {
                cookie.push_str("; ");
            }
            cookie.push_str(name);
            cookie.push('=');
            cookie.push_str(value);
        }
        if cookie.len() > 32768 {
            cookie.zeroize();
            return Err("Playback session exceeds the size limit".into());
        }
        if let Some(mut old) = headers.insert("cookie".into(), cookie) {
            old.zeroize();
        }
        let mut encoded =
            serde_json::to_vec(headers).map_err(|_| "Could not prepare playback session")?;
        let result = self.write_session(&encoded, false);
        encoded.zeroize();
        result?;
        Ok(true)
    }

    #[cfg(any(windows, unix))]
    fn persist_refreshed_headers(
        &self,
        refreshed: &RefreshedHeaders,
        expected_authuser: Option<&str>,
        expected_pageid: Option<&str>,
        expected_cookie: &str,
        cancel: &AtomicBool,
    ) -> bool {
        let Some(candidate) = &refreshed.0 else {
            return false;
        };
        let Ok(_session_lock) = SessionWriteLock::acquire(&self.directory) else {
            return false;
        };
        if cancel.load(Ordering::Acquire)
            || candidate.get("x-goog-authuser").map(String::as_str) != expected_authuser
            || candidate.get("x-goog-pageid").map(String::as_str) != expected_pageid
        {
            return false;
        }
        let Ok(current_headers) = self.headers() else {
            return false;
        };
        let mut protected = RefreshedHeaders(Some(current_headers));
        let Some(headers) = protected.0.as_mut() else {
            return false;
        };
        if headers.get("x-goog-authuser").map(String::as_str) != expected_authuser
            || headers.get("x-goog-pageid").map(String::as_str) != expected_pageid
        {
            return false;
        }
        let (Ok(before), Ok(after), Ok(mut current)) = (
            scoped_header_cookies(expected_cookie),
            scoped_header_cookies(
                candidate
                    .get("cookie")
                    .map(String::as_str)
                    .unwrap_or_default(),
            ),
            scoped_header_cookies(
                headers
                    .get("cookie")
                    .map(String::as_str)
                    .unwrap_or_default(),
            ),
        ) else {
            return false;
        };
        let signing = "__Secure-3PAPISID";
        if !before.0.contains_key(signing) || before.0.get(signing) != current.0.get(signing) {
            return false;
        }
        let auth_changed = after
            .0
            .iter()
            .any(|(name, value)| authentication_cookie(name) && before.0.get(name) != Some(value));
        // Concurrent non-authentication updates do not invalidate a response's
        // authentication baseline. A newer authentication cohort does.
        if auth_changed
            && before.0.iter().chain(current.0.iter()).any(|(name, _)| {
                authentication_cookie(name) && before.0.get(name) != current.0.get(name)
            })
        {
            return false;
        }
        let mut changed = false;
        for (name, value) in &after.0 {
            // Omitted cookies are preserved: this envelope carries no explicit
            // deletion information. Each non-authentication change has its own CAS.
            if before.0.get(name) != Some(value) && current.0.get(name) == before.0.get(name) {
                if let Some(mut old) = current.0.insert(name.clone(), value.clone()) {
                    old.zeroize();
                }
                changed = true;
            }
        }
        if !changed {
            return false;
        }
        let mut cookie = zeroize::Zeroizing::new(String::new());
        for (name, value) in &current.0 {
            if !cookie.is_empty() {
                cookie.push_str("; ");
            }
            cookie.push_str(name);
            cookie.push('=');
            cookie.push_str(value);
        }
        if cookie.len() > 32768 {
            return false;
        }
        if let Some(mut old) = headers.insert("cookie".into(), std::mem::take(&mut *cookie)) {
            old.zeroize();
        }
        // Only the cookie baseline was captured. Preserve current request
        // metadata instead of rolling it back to the helper's earlier snapshot.
        let Ok(mut encoded) = serde_json::to_vec(headers) else {
            return false;
        };
        let accepted = encoded.len() <= MAX_SESSION && self.write_session(&encoded, false).is_ok();
        encoded.zeroize();
        accepted
    }

    #[cfg(any(windows, unix))]
    pub fn execute(&self, request: Request, cancel: Arc<AtomicBool>) -> Result<Response, String> {
        self.execute_with_partial(request, cancel, None)
    }
    /// Like `execute`, and hands `partial` the first songs of a long playlist
    /// (`Response::Partial`) while the rest still loads.
    #[cfg(any(windows, unix))]
    pub fn execute_with_partial(
        &self,
        request: Request,
        cancel: Arc<AtomicBool>,
        partial: Option<&mut dyn FnMut(Response)>,
    ) -> Result<Response, String> {
        if let Request::Connect {
            ref database,
            index,
        } = request
        {
            if index > 9 {
                return Err("Choose an account between 1 and 10".into());
            }
            let expected_connection = self.saved_connection()?;
            let input = serde_json::to_vec(
                &serde_json::json!({"action":"connect_existing", "database": database, "index": index}),
            )
            .map_err(|_| "Could not prepare account connection")?;
            return match execute_helper(
                &input,
                cancel.clone(),
                Duration::from_secs(600),
                Reuse::Never,
                &mut |_| {},
            )?
            .response
            {
                Response::Session { headers } => self.save_verified_session_for_connection(
                    headers,
                    &cancel,
                    &expected_connection,
                ),
                Response::Error { code } => Ok(Response::Error { code }),
                _ => Err("Account connection did not return a session".into()),
            };
        }
        let switching = matches!(request, Request::SwitchAccount { .. });
        let reuse = match request {
            Request::SwitchAccount { .. } => Reuse::Never,
            Request::Feedback { .. } => Reuse::Write,
            _ => Reuse::Read,
        };
        let timeout = if matches!(request, Request::Lyrics { .. }) {
            Duration::from_secs(25)
        } else if matches!(request, Request::Suggestions { .. }) {
            Duration::from_secs(6)
        } else {
            Duration::from_secs(60)
        };
        if matches!(request, Request::SwitchAccount { index } if index > 9) {
            return Err("Choose an account between 1 and 10".into());
        }
        let (mut headers, revision) = self.read_session()?;
        let expected_connection = SavedConnection::from_headers(&headers, revision);
        if let Request::Feedback { expected, request } = &request {
            if expected != &expected_connection
                || !request.valid()
                || cancel.load(Ordering::Acquire)
            {
                for value in headers.values_mut() {
                    value.zeroize();
                }
                return Err(
                    "Account changed or collection action is invalid; choose the action again"
                        .into(),
                );
            }
        }
        let expected_authuser = headers.get("x-goog-authuser").cloned();
        let expected_pageid = headers.get("x-goog-pageid").cloned();
        let expected_cookie =
            zeroize::Zeroizing::new(headers.get("cookie").cloned().unwrap_or_default());
        #[derive(Serialize)]
        struct Payload<'a> {
            #[serde(flatten)]
            request: Request,
            headers: &'a BTreeMap<String, String>,
            #[serde(skip_serializing_if = "std::ops::Not::not")]
            progressive: bool,
            #[serde(skip_serializing_if = "std::ops::Not::not")]
            first_page: bool,
        }
        let progressive = partial.is_some()
            && matches!(
                request,
                Request::Playlist { page: 0, .. } | Request::Liked { page: 0 }
            );
        let first_page = matches!(request, Request::LibraryStart);
        let playlist = match &request {
            Request::Playlist { id, .. } => Some(id.clone()),
            _ => None,
        };
        let mut input = serde_json::to_vec(&Payload {
            request,
            headers: &headers,
            progressive,
            first_page,
        })
        .map_err(|_| "Could not prepare library request")?;
        for header in headers.values_mut() {
            header.zeroize();
        }
        if input.len() > MAX_SESSION {
            input.zeroize();
            return Err("Session headers exceed the helper input limit".into());
        }
        let mut partial = partial;
        let result = execute_helper(&input, cancel.clone(), timeout, reuse, &mut |bytes| {
            let (Some(partial), Some(response)) =
                (partial.as_mut(), decode_partial(bytes, playlist.as_deref()))
            else {
                return;
            };
            // The same account check the complete reply gets.
            if !cancel.load(Ordering::Acquire)
                && self
                    .saved_connection()
                    .is_ok_and(|current| current.as_ref() == Some(&expected_connection))
            {
                partial(response);
            }
        });
        input.zeroize();
        let mut reply = result?;
        let _session_lock = SessionWriteLock::acquire(&self.directory).map_err(str::to_string)?;
        if cancel.load(Ordering::Acquire)
            || self.saved_connection()?.as_ref() != Some(&expected_connection)
        {
            if let Response::Session { headers } = &mut reply.response {
                for value in headers.values_mut() {
                    value.zeroize();
                }
            }
            return Err("Saved account changed or request cancelled; refresh to retry".into());
        }
        // A concurrent successful request may have renewed authentication
        // after this request took its snapshot. Its old rejection is inconclusive.
        if !switching && matches!(&reply.response, Response::Error { code } if code == "session") {
            let current = RefreshedHeaders(Some(self.headers()?));
            let current_cookie = current
                .0
                .as_ref()
                .and_then(|headers| headers.get("cookie"))
                .map(String::as_str)
                .unwrap_or_default();
            if !same_authentication_cookies(&expected_cookie, current_cookie) {
                return Err("Session changed while checking the account; refresh to retry".into());
            }
        }
        if !switching {
            self.persist_refreshed_headers(
                &reply.refreshed,
                expected_authuser.as_deref(),
                expected_pageid.as_deref(),
                &expected_cookie,
                &cancel,
            );
        }
        match reply.response {
            Response::Session { headers } if switching => {
                self.save_verified_session(headers, &cancel)
            }
            Response::Session { mut headers } => {
                for value in headers.values_mut() {
                    value.zeroize();
                }
                Err("Unexpected account session response".into())
            }
            response => Ok(response),
        }
    }
    #[cfg(not(any(windows, unix)))]
    pub fn execute(&self, _: Request, _: Arc<AtomicBool>) -> Result<Response, String> {
        Err("Account integration currently requires Windows".into())
    }
    #[cfg(not(any(windows, unix)))]
    pub fn execute_with_partial(
        &self,
        request: Request,
        cancel: Arc<AtomicBool>,
        _: Option<&mut dyn FnMut(Response)>,
    ) -> Result<Response, String> {
        self.execute(request, cancel)
    }
}

// Never delete another running Tide instance's lease. A crash is reaped on the
// next startup/disconnect; inaccessible or reused PIDs are conservatively kept.
#[cfg(windows)]
fn remove_stale_leases(directory: &Path) {
    use windows_sys::Win32::{
        Foundation::{CloseHandle, GetLastError, ERROR_INVALID_PARAMETER, WAIT_OBJECT_0},
        System::Threading::{OpenProcess, WaitForSingleObject, PROCESS_SYNCHRONIZE},
    };
    let Ok(entries) = fs::read_dir(directory) else {
        return;
    };
    for entry in entries.flatten() {
        let name = entry.file_name();
        let Some(name) = name.to_str() else {
            continue;
        };
        let login = name.starts_with("login-");
        let Some(body) = (if login {
            name.strip_prefix("login-")
        } else {
            name.strip_prefix("playback-")
                // `.pending` is a copy a crash left before its final rename.
                .and_then(|s| {
                    s.strip_suffix(".txt")
                        .or_else(|| s.strip_suffix(".pending"))
                })
        }) else {
            continue;
        };
        let Some((pid, counter)) = body.split_once('-') else {
            continue;
        };
        // Playback copies carry a time and a counter: `playback-<pid>-<time>-<n>`.
        let numbered = counter.split('-').all(|part| part.parse::<u64>().is_ok());
        let (Ok(pid), true) = (pid.parse::<u32>(), numbered) else {
            continue;
        };
        if pid == 0 {
            continue;
        }
        // SAFETY: valid process ID; close exactly the handle obtained here.
        let gone = unsafe {
            let handle = OpenProcess(PROCESS_SYNCHRONIZE, 0, pid);
            if handle.is_null() {
                GetLastError() == ERROR_INVALID_PARAMETER
            } else {
                let exited = WaitForSingleObject(handle, 0) == WAIT_OBJECT_0;
                CloseHandle(handle);
                exited
            }
        };
        if gone {
            if login {
                remove_private_login_directory(&entry.path(), directory);
            } else {
                let _ = fs::remove_file(entry.path());
            }
        }
    }
}
#[cfg(unix)]
fn remove_stale_leases(directory: &Path) {
    if directory_is_linked(directory) {
        return;
    }
    let Ok(entries) = fs::read_dir(directory) else {
        return;
    };
    for entry in entries.flatten() {
        let Ok(file_type) = entry.file_type() else {
            continue;
        };
        if file_type.is_symlink() {
            continue;
        }
        let name = entry.file_name();
        let Some(name) = name.to_str() else {
            continue;
        };
        let login = name.starts_with("login-");
        let Some(body) = (if login {
            name.strip_prefix("login-")
        } else {
            name.strip_prefix("playback-")
                // `.pending` is a copy a crash left before its final rename.
                .and_then(|s| {
                    s.strip_suffix(".txt")
                        .or_else(|| s.strip_suffix(".pending"))
                })
        }) else {
            continue;
        };
        let Some((pid, counter)) = body.split_once('-') else {
            continue;
        };
        // Playback copies carry a time and a counter: `playback-<pid>-<time>-<n>`.
        let numbered = counter.split('-').all(|part| part.parse::<u64>().is_ok());
        let (Ok(pid), true) = (pid.parse::<u32>(), numbered) else {
            continue;
        };
        if pid == 0 {
            continue;
        }
        let gone = if let Ok(pid) = libc::pid_t::try_from(pid) {
            // SAFETY: pid > 0 (validated above); signal 0 checks process existence only.
            let rc = unsafe { libc::kill(pid, 0) };
            if rc == 0 {
                false
            } else {
                match std::io::Error::last_os_error().raw_os_error() {
                    Some(libc::ESRCH) => true,
                    Some(libc::EPERM) => false,
                    _ => false,
                }
            }
        } else {
            true
        };
        if gone {
            if login && file_type.is_dir() {
                remove_private_login_directory(&entry.path(), directory);
            } else if !login && file_type.is_file() {
                let _ = fs::remove_file(entry.path());
            }
        }
    }
}
#[cfg(not(any(windows, unix)))]
fn remove_stale_leases(_: &Path) {}

#[cfg(unix)]
fn read_limited_private(directory: &Path, path: &Path, limit: usize) -> Result<Vec<u8>, String> {
    use std::os::unix::fs::OpenOptionsExt;
    if directory_is_linked(directory) {
        return Err("Account storage must be an ordinary private directory".into());
    }
    let file = fs::OpenOptions::new()
        .read(true)
        .custom_flags(libc::O_NOFOLLOW)
        .open(path)
        .map_err(|_| "Could not read the local session file")?;
    let meta = file
        .metadata()
        .map_err(|_| "Could not read the local session file")?;
    if !meta.is_file() {
        return Err("Could not read the local session file".into());
    }
    let mut bytes = Vec::new();
    file.take((limit + 1) as u64)
        .read_to_end(&mut bytes)
        .map_err(|_| "Could not read the local session file")?;
    if bytes.len() > limit {
        bytes.zeroize();
        return Err("Session file is too large".into());
    }
    Ok(bytes)
}

fn read_limited(path: &Path, limit: usize) -> Result<Vec<u8>, String> {
    let file = fs::File::open(path).map_err(|_| "Could not read the local session file")?;
    let mut bytes = Vec::new();
    file.take((limit + 1) as u64)
        .read_to_end(&mut bytes)
        .map_err(|_| "Could not read the local session file")?;
    if bytes.len() > limit {
        bytes.zeroize();
        return Err("Session file is too large".into());
    }
    Ok(bytes)
}

struct ZeroizedMap(BTreeMap<String, String>);
impl Drop for ZeroizedMap {
    fn drop(&mut self) {
        for value in self.0.values_mut() {
            value.zeroize();
        }
    }
}

struct ZeroizedTokens(Vec<String>);
impl Drop for ZeroizedTokens {
    fn drop(&mut self) {
        for token in &mut self.0 {
            token.zeroize();
        }
    }
}

fn is_curl_command(text: &str) -> bool {
    let trimmed = text.trim_start();
    let rest = trimmed
        .strip_prefix("curl.exe")
        .or_else(|| trimmed.strip_prefix("curl"));
    let Some(rest) = rest else {
        return false;
    };
    rest.starts_with(char::is_whitespace) && !rest.trim_start().starts_with(':')
}

fn tokenize_curl_posix(text: &str) -> Result<ZeroizedTokens, &'static str> {
    let mut tokens = ZeroizedTokens(Vec::new());
    let mut current = zeroize::Zeroizing::new(String::new());
    let mut has_token = false;
    let mut chars = text.chars().peekable();
    while let Some(c) = chars.next() {
        match c {
            ' ' | '\t' | '\r' | '\n' => {
                if has_token {
                    tokens.0.push(std::mem::take(&mut *current));
                    has_token = false;
                }
            }
            '\\' => {
                if chars.peek() == Some(&'\r') {
                    chars.next();
                    if chars.peek() == Some(&'\n') {
                        chars.next();
                    }
                } else if chars.peek() == Some(&'\n') {
                    chars.next();
                } else if let Some(next) = chars.next() {
                    current.push(next);
                    has_token = true;
                }
            }
            '\'' => {
                has_token = true;
                let mut closed = false;
                for next in chars.by_ref() {
                    if next == '\'' {
                        closed = true;
                        break;
                    }
                    current.push(next);
                }
                if !closed {
                    return Err("Session cURL command has an unclosed quote");
                }
            }
            '$' if chars.peek() == Some(&'\'') => {
                chars.next();
                has_token = true;
                let mut closed = false;
                while let Some(next) = chars.next() {
                    if next == '\'' {
                        closed = true;
                        break;
                    }
                    if next == '\\' {
                        let Some(esc) = chars.next() else {
                            return Err("Session cURL command has an unclosed quote");
                        };
                        match esc {
                            '\\' => current.push('\\'),
                            '\'' => current.push('\''),
                            '"' => current.push('"'),
                            'n' => current.push('\n'),
                            'r' => current.push('\r'),
                            't' => current.push('\t'),
                            'x' => {
                                let mut hex = String::with_capacity(2);
                                for _ in 0..2 {
                                    if let Some(&h) = chars.peek() {
                                        if h.is_ascii_hexdigit() {
                                            hex.push(h);
                                            chars.next();
                                        }
                                    }
                                }
                                if let Ok(byte) = u8::from_str_radix(&hex, 16) {
                                    current.push(byte as char);
                                }
                            }
                            // Chrome writes characters such as `!` as \u0021.
                            'u' | 'U' => {
                                let most = if esc == 'u' { 4 } else { 8 };
                                let mut hex = String::with_capacity(most);
                                while hex.len() < most {
                                    let Some(&digit) =
                                        chars.peek().filter(|digit| digit.is_ascii_hexdigit())
                                    else {
                                        break;
                                    };
                                    hex.push(digit);
                                    chars.next();
                                }
                                let character = u32::from_str_radix(&hex, 16)
                                    .ok()
                                    .and_then(char::from_u32)
                                    .ok_or("Session cURL command has an invalid character")?;
                                current.push(character);
                            }
                            other => current.push(other),
                        }
                    } else {
                        current.push(next);
                    }
                }
                if !closed {
                    return Err("Session cURL command has an unclosed quote");
                }
            }
            '"' => {
                has_token = true;
                let mut closed = false;
                while let Some(next) = chars.next() {
                    if next == '"' {
                        closed = true;
                        break;
                    }
                    if next == '\\' {
                        if chars.peek() == Some(&'\r') {
                            chars.next();
                            if chars.peek() == Some(&'\n') {
                                chars.next();
                            }
                        } else if chars.peek() == Some(&'\n') {
                            chars.next();
                        } else if let Some(esc) = chars.next() {
                            match esc {
                                '"' | '\\' | '$' | '`' => current.push(esc),
                                other => {
                                    current.push('\\');
                                    current.push(other);
                                }
                            }
                        } else {
                            return Err("Session cURL command has an unclosed quote");
                        }
                    } else {
                        current.push(next);
                    }
                }
                if !closed {
                    return Err("Session cURL command has an unclosed quote");
                }
            }
            other => {
                current.push(other);
                has_token = true;
            }
        }
    }
    if has_token {
        tokens.0.push(std::mem::take(&mut *current));
    }
    Ok(tokens)
}

fn tokenize_curl_cmd(text: &str) -> Result<ZeroizedTokens, &'static str> {
    let mut normalized = zeroize::Zeroizing::new(String::with_capacity(text.len()));
    let mut chars = text.chars().peekable();
    while let Some(c) = chars.next() {
        if c == '^' {
            if chars.peek() == Some(&'\r') {
                chars.next();
                if chars.peek() == Some(&'\n') {
                    chars.next();
                }
                continue;
            }
            if chars.peek() == Some(&'\n') {
                chars.next();
                continue;
            }
        }
        normalized.push(c);
    }
    let mut tokens = ZeroizedTokens(Vec::new());
    let mut current = zeroize::Zeroizing::new(String::new());
    let mut has_token = false;
    let mut chars = normalized.chars().peekable();
    while let Some(c) = chars.next() {
        match c {
            ' ' | '\t' | '\r' | '\n' => {
                if has_token {
                    tokens.0.push(std::mem::take(&mut *current));
                    has_token = false;
                }
            }
            '^' if chars.peek() == Some(&'"') => {
                chars.next();
                has_token = true;
                let mut closed = false;
                while let Some(next) = chars.next() {
                    if next == '^' {
                        match chars.peek().copied() {
                            Some('"') => {
                                chars.next();
                                closed = true;
                                break;
                            }
                            Some('\\') => {
                                chars.next();
                                if chars.peek() == Some(&'^') {
                                    chars.next();
                                    if chars.peek() == Some(&'"') {
                                        chars.next();
                                        current.push('"');
                                    } else {
                                        current.push('\\');
                                    }
                                } else {
                                    current.push('\\');
                                }
                            }
                            Some(esc) => {
                                chars.next();
                                current.push(esc);
                            }
                            None => break,
                        }
                    } else if next == '\\' && chars.peek() == Some(&'"') {
                        chars.next();
                        current.push('"');
                    } else {
                        current.push(next);
                    }
                }
                if !closed {
                    return Err("Session cURL command has an unclosed quote");
                }
            }
            '"' => {
                has_token = true;
                let mut closed = false;
                while let Some(next) = chars.next() {
                    if next == '"' {
                        if chars.peek() == Some(&'"') {
                            chars.next();
                            current.push('"');
                        } else {
                            closed = true;
                            break;
                        }
                    } else if next == '\\' && chars.peek() == Some(&'"') {
                        chars.next();
                        current.push('"');
                    } else {
                        current.push(next);
                    }
                }
                if !closed {
                    return Err("Session cURL command has an unclosed quote");
                }
            }
            '^' => {
                if let Some(esc) = chars.next() {
                    current.push(esc);
                    has_token = true;
                }
            }
            other => {
                current.push(other);
                has_token = true;
            }
        }
    }
    if has_token {
        tokens.0.push(std::mem::take(&mut *current));
    }
    Ok(tokens)
}

fn insert_curl_cookie(imported: &mut BTreeMap<String, String>, value: &str) {
    let trimmed = value.trim();
    // `-b <file>` without `=` specifies a cookie filename, not inline cookies.
    if trimmed.is_empty() || !trimmed.contains('=') {
        return;
    }
    if let Some(existing) = imported.get_mut("cookie") {
        if existing != trimmed && existing.len() + trimmed.len() + 2 <= 32768 {
            existing.push_str("; ");
            existing.push_str(trimmed);
        }
    } else {
        imported.insert("cookie".into(), trimmed.to_string());
    }
}

fn insert_curl_header(imported: &mut BTreeMap<String, String>, raw: &str) {
    let Some((key, value)) = raw.split_once(':') else {
        return;
    };
    let key = key.trim().to_ascii_lowercase();
    let value = value.trim();
    if key == "cookie" {
        insert_curl_cookie(imported, value);
    } else if !key.is_empty() {
        if let Some(mut old) = imported.insert(key, value.to_string()) {
            old.zeroize();
        }
    }
}

fn parse_curl_headers(text: &str) -> Result<ZeroizedMap, &'static str> {
    let cmd_style = text.contains("^\"") || text.contains("^\n") || text.contains("^\r\n");
    let tokens = if cmd_style {
        tokenize_curl_cmd(text)?
    } else {
        tokenize_curl_posix(text)?
    };
    let mut imported = ZeroizedMap(BTreeMap::new());
    let mut index = 1;
    while index < tokens.0.len() {
        let token = tokens.0[index].as_str();
        if token == "-H" || token == "--header" {
            if let Some(value) = tokens.0.get(index + 1) {
                insert_curl_header(&mut imported.0, value);
                index += 2;
                continue;
            }
        } else if let Some(value) = token.strip_prefix("--header=") {
            insert_curl_header(&mut imported.0, value);
        } else if let Some(value) = token.strip_prefix("-H") {
            if !value.is_empty() {
                insert_curl_header(&mut imported.0, value);
            }
        } else if token == "-b" || token == "--cookie" {
            if let Some(value) = tokens.0.get(index + 1) {
                insert_curl_cookie(&mut imported.0, value);
                index += 2;
                continue;
            }
        } else if let Some(value) = token.strip_prefix("--cookie=") {
            insert_curl_cookie(&mut imported.0, value);
        } else if let Some(value) = token.strip_prefix("-b") {
            if !value.is_empty() {
                insert_curl_cookie(&mut imported.0, value);
            }
        } else if token == "-A" || token == "--user-agent" {
            if let Some(value) = tokens.0.get(index + 1) {
                if let Some(mut old) = imported
                    .0
                    .insert("user-agent".into(), value.trim().to_string())
                {
                    old.zeroize();
                }
                index += 2;
                continue;
            }
        } else if let Some(value) = token.strip_prefix("--user-agent=") {
            if let Some(mut old) = imported
                .0
                .insert("user-agent".into(), value.trim().to_string())
            {
                old.zeroize();
            }
        }
        index += 1;
    }
    Ok(imported)
}

fn parse_headers(bytes: &[u8]) -> Result<BTreeMap<String, String>, &'static str> {
    if bytes.len() > MAX_SESSION {
        return Err("Account session exceeds the input limit");
    }
    let text = std::str::from_utf8(bytes)
        .map_err(|_| "Session file must be UTF-8 request headers, cURL, or browser JSON")?;
    let text = text.strip_prefix('\u{feff}').unwrap_or(text);
    let mut imported = if text.trim_start().starts_with('{') {
        ZeroizedMap(
            serde_json::from_str(text)
                .map_err(|_| "Use browser authentication JSON, not OAuth tokens")?,
        )
    } else if is_curl_command(text) {
        parse_curl_headers(text)?
    } else {
        ZeroizedMap(
            text.lines()
                .filter_map(|line| line.split_once(':'))
                .map(|(key, value)| (key.trim().to_lowercase(), value.trim().to_string()))
                .collect(),
        )
    };
    let mut selected = ZeroizedMap(BTreeMap::new());
    for (key, mut value) in std::mem::take(&mut imported.0) {
        let key = key.to_ascii_lowercase();
        if [
            "cookie",
            "x-goog-authuser",
            "x-goog-pageid",
            "x-goog-visitor-id",
            "accept-language",
            "user-agent",
        ]
        .contains(&key.as_str())
        {
            let limit = match key.as_str() {
                "cookie" => 32768,
                "x-goog-authuser" => 8,
                "x-goog-pageid" => 128,
                "x-goog-visitor-id" => 4096,
                _ => 1024,
            };
            if value.is_empty()
                || value.len() > limit
                || !value.is_ascii()
                || value.chars().any(char::is_control)
            {
                value.zeroize();
                return Err("Session headers contain invalid characters");
            }
            if let Some(mut old) = selected.0.insert(key, value) {
                old.zeroize();
            }
        } else {
            value.zeroize();
        }
    }
    let cookie = selected
        .0
        .get("cookie")
        .ok_or("The file needs a Cookie header from a signed-in YouTube Music request")?;
    if !cookie.split(';').any(|part| {
        part.trim()
            .strip_prefix("__Secure-3PAPISID=")
            .is_some_and(|value| !value.is_empty())
    }) {
        return Err("No YouTube Music sign-in cookie found. Follow the connection guide");
    }
    let mut jar = cookie_jar(cookie)?;
    jar.zeroize();
    for name in ["x-goog-authuser", "x-goog-pageid"] {
        if let Some(value) = selected.0.get(name) {
            if !value.bytes().all(|byte| byte.is_ascii_digit()) {
                return Err("Session account selection is invalid");
            }
        }
    }
    selected
        .0
        .insert("x-origin".into(), "https://music.youtube.com".into());
    // ytmusicapi identifies browser auth from this marker and calculates a
    // fresh SAPISIDHASH from the cookie for every actual request.
    selected
        .0
        .insert("authorization".into(), "SAPISIDHASH".into());
    Ok(std::mem::take(&mut selected.0))
}

fn cookie_jar(cookie: &str) -> Result<String, &'static str> {
    let mut jar = zeroize::Zeroizing::new(String::from("# Netscape HTTP Cookie File\n"));
    for pair in cookie.split(';') {
        let Some((name, value)) = pair.trim().split_once('=') else {
            continue;
        };
        if name.is_empty()
            || !name
                .bytes()
                .all(|c| c.is_ascii_alphanumeric() || c == b'-' || c == b'_')
            || value.chars().any(char::is_control)
        {
            return Err("Session cookie is malformed");
        }
        // An empty cookie carries nothing, but a jar holding one is refused as
        // a whole, which would stop every later sign-in renewal.
        if value.is_empty() {
            continue;
        }
        jar.push_str(".youtube.com\tTRUE\t/\tTRUE\t0\t");
        jar.push_str(name);
        jar.push('\t');
        jar.push_str(value);
        jar.push('\n');
        if jar.len() > MAX_SESSION {
            jar.zeroize();
            return Err("Playback cookie lease exceeds the size limit");
        }
    }
    Ok(std::mem::take(&mut *jar))
}

#[cfg(any(windows, unix, test))]
fn scoped_header_cookies(cookie: &str) -> Result<ScopedCookies, &'static str> {
    if cookie.len() > 32768 {
        return Err("Session cookie exceeds the size limit");
    }
    let jar = zeroize::Zeroizing::new(cookie_jar(cookie)?);
    scoped_cookie_snapshot(jar.as_bytes())
}

struct ScopedCookies(BTreeMap<String, String>);
impl Drop for ScopedCookies {
    fn drop(&mut self) {
        for value in self.0.values_mut() {
            value.zeroize();
        }
    }
}
#[cfg(any(windows, unix, test))]
fn same_authentication_cookies(before: &str, current: &str) -> bool {
    if before == current {
        return true;
    }
    let (Ok(before), Ok(current)) = (
        scoped_header_cookies(before),
        scoped_header_cookies(current),
    ) else {
        return false;
    };
    before
        .0
        .iter()
        .filter(|(name, _)| authentication_cookie(name))
        .eq(current
            .0
            .iter()
            .filter(|(name, _)| authentication_cookie(name)))
}

fn authentication_cookie(name: &str) -> bool {
    name.starts_with("__Secure-")
        || matches!(
            name,
            "SID" | "HSID" | "SSID" | "APISID" | "SAPISID" | "SIDCC" | "LOGIN_INFO"
        )
}
fn scoped_cookie_snapshot(bytes: &[u8]) -> Result<ScopedCookies, &'static str> {
    if bytes.len() > MAX_SESSION {
        return Err("Playback cookie update exceeds the size limit");
    }
    let text = std::str::from_utf8(bytes).map_err(|_| "Playback cookie update is invalid")?;
    let mut cookies = ScopedCookies(BTreeMap::new());
    let now = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .unwrap_or_default()
        .as_secs();
    for line in text.lines() {
        let line = line.strip_prefix("#HttpOnly_").unwrap_or(line);
        if line.is_empty() || line.starts_with('#') {
            continue;
        }
        let fields: Vec<_> = line.split('\t').collect();
        if fields.len() != 7 {
            return Err("Playback cookie update is malformed");
        }
        if ![
            ".youtube.com",
            "youtube.com",
            ".music.youtube.com",
            "music.youtube.com",
        ]
        .contains(&fields[0])
            || fields[2] != "/"
        {
            continue;
        }
        if !["TRUE", "FALSE"].contains(&fields[1]) {
            return Err("Playback cookie update is malformed");
        }
        // Netscape's include-subdomains flag distinguishes domain cookies
        // from host-only cookies. A host-only youtube.com cookie is not sent
        // to music.youtube.com and must not shadow its domain-scoped session.
        if fields[1] == "FALSE" && fields[0].trim_start_matches('.') != "music.youtube.com" {
            continue;
        }
        let expiry = fields[4]
            .parse::<u64>()
            .map_err(|_| "Playback cookie expiry is malformed")?;
        if expiry != 0 && expiry <= now {
            continue;
        }
        let (name, value) = (fields[5], fields[6]);
        if name.is_empty()
            || name.len() > 128
            || !name
                .bytes()
                .all(|v| v.is_ascii_alphanumeric() || v == b'-' || v == b'_')
            || value.is_empty()
            || value.len() > 4096
            || !value.is_ascii()
            || value.chars().any(char::is_control)
            || value.contains(';')
            || !["TRUE", "FALSE"].contains(&fields[1])
            || !["TRUE", "FALSE"].contains(&fields[3])
            || (name.starts_with("__Secure-") && fields[3] != "TRUE")
        {
            return Err("Playback cookie update is malformed");
        }
        if cookies.0.get(name).is_some_and(|old| old != value) {
            return Err("Playback cookie scopes conflict");
        }
        cookies.0.insert(name.into(), value.into());
        if cookies.0.len() > 200 {
            return Err("Playback cookie update has too many entries");
        }
    }
    Ok(cookies)
}

#[cfg(any(windows, unix))]
const MAX_HELPER_RESPONSE_BYTES: usize = 2 * 1024 * 1024;
#[cfg(any(windows, unix))]
const MAX_WARM_HELPERS: usize = 2;
#[cfg(any(windows, unix))]
const WARM_HELPER_IDLE_TTL: Duration = Duration::from_secs(180);
/// How a line that precedes the reply to the same request starts.
#[cfg(any(windows, unix))]
const PARTIAL_REPLY: &[u8] = b"{\"type\": \"partial\",";
/// How long an abandoned request may keep its worker busy before the worker is
/// stopped rather than reused.
#[cfg(any(windows, unix))]
const ABANDONED_REPLY_WAIT: Duration = Duration::from_secs(8);
#[cfg(any(windows, unix))]
static ABANDONED_WORKERS: AtomicU64 = AtomicU64::new(0);

#[cfg(any(windows, unix))]
struct WarmHelper {
    child: tide_playback::OwnedProcess,
    stdin: std::process::ChildStdin,
    reply_rx: std::sync::mpsc::Receiver<std::io::Result<Vec<u8>>>,
    reader_thread: Option<std::thread::JoinHandle<()>>,
    last_used: Instant,
}

#[cfg(any(windows, unix))]
impl WarmHelper {
    fn spawn(python: &Path, helper: &Path) -> Result<Self, String> {
        let mut command = Command::new(python);
        command
            .arg("-I")
            .arg("-B")
            .arg(helper)
            .arg("--serve")
            .env("TIDE_APP_VERSION", env!("CARGO_PKG_VERSION"))
            .stdin(Stdio::piped())
            .stdout(Stdio::piped())
            .stderr(Stdio::null());
        let mut child =
            tide_playback::OwnedProcess::spawn(&mut command).map_err(|_| HELPER_UNAVAILABLE)?;
        let stdin = child
            .take_stdin()
            .ok_or("Account helper input unavailable")?;
        let stdout = child
            .take_stdout()
            .ok_or("Account helper output unavailable")?;
        let (reply_tx, reply_rx) = std::sync::mpsc::sync_channel::<std::io::Result<Vec<u8>>>(1);
        let reader_thread = std::thread::Builder::new()
            .name("tide-provider-reader".into())
            .spawn(move || {
                use std::io::BufRead;
                let mut reader = std::io::BufReader::new(stdout);
                loop {
                    let mut line = Vec::with_capacity(4096);
                    let mut exceeded = false;
                    loop {
                        match reader.fill_buf() {
                            Ok([]) => {
                                if !line.is_empty() {
                                    let _ = reply_tx.send(Err(std::io::Error::new(
                                        std::io::ErrorKind::UnexpectedEof,
                                        "incomplete helper line",
                                    )));
                                }
                                return;
                            }
                            Ok(buf) => {
                                let nl = buf.iter().position(|&b| b == b'\n');
                                let take = nl.map_or(buf.len(), |i| i + 1);
                                if line.len() + take > MAX_HELPER_RESPONSE_BYTES + 1 {
                                    exceeded = true;
                                } else {
                                    line.extend_from_slice(&buf[..take]);
                                }
                                reader.consume(take);
                                if nl.is_some() {
                                    break;
                                }
                            }
                            Err(err) => {
                                let _ = reply_tx.send(Err(err));
                                return;
                            }
                        }
                    }
                    let msg = if exceeded {
                        line.zeroize();
                        Err(std::io::Error::new(
                            std::io::ErrorKind::InvalidData,
                            "response exceeded limit",
                        ))
                    } else {
                        Ok(line)
                    };
                    if reply_tx.send(msg).is_err() {
                        return;
                    }
                }
            })
            .map_err(|_| "Account helper reader unavailable")?;
        Ok(Self {
            child,
            stdin,
            reply_rx,
            reader_thread: Some(reader_thread),
            last_used: Instant::now(),
        })
    }

    fn is_alive(&mut self) -> bool {
        self.last_used.elapsed() < WARM_HELPER_IDLE_TTL && matches!(self.child.try_wait(), Ok(None))
    }

    fn request(
        &mut self,
        input: &[u8],
        cancel: &AtomicBool,
        timeout: Duration,
        partial: &mut dyn FnMut(&[u8]),
    ) -> Result<Vec<u8>, HelperCallError> {
        // Something arrived after the last reply: this worker is out of step, and
        // its next line may not answer the next request.
        if self.reply_rx.try_recv().is_ok() {
            return Err(HelperCallError::NotSent);
        }
        let mut payload = Vec::with_capacity(input.len() + 1);
        payload.extend_from_slice(input);
        payload.push(b'\n');
        let write_result = self
            .stdin
            .write_all(&payload)
            .and_then(|()| self.stdin.flush());
        payload.zeroize();
        if write_result.is_err() {
            return Err(HelperCallError::NotSent);
        }
        let started = Instant::now();
        let mut poll_ms = 5_u64;
        let mut reported = false;
        loop {
            if cancel.load(Ordering::Acquire) {
                return Err(HelperCallError::Cancelled);
            }
            if started.elapsed() > timeout {
                return Err(HelperCallError::TimedOut);
            }
            let remaining = timeout.saturating_sub(started.elapsed());
            let wait = Duration::from_millis(poll_ms).min(remaining);
            poll_ms = (poll_ms * 2).min(25);
            match self.reply_rx.recv_timeout(wait) {
                Ok(Ok(bytes)) if bytes.starts_with(PARTIAL_REPLY) => {
                    if !std::mem::replace(&mut reported, true) {
                        partial(&bytes);
                    }
                }
                // A cut-off line is not the reply, which may still follow.
                Ok(Ok(bytes)) if bytes.starts_with(b"{") && !bytes.trim_ascii().ends_with(b"}") => {
                    return Err(HelperCallError::BrokenPipe);
                }
                Ok(Ok(bytes)) => {
                    self.last_used = Instant::now();
                    return Ok(bytes);
                }
                Ok(Err(_)) => return Err(HelperCallError::BrokenPipe),
                Err(std::sync::mpsc::RecvTimeoutError::Timeout) => continue,
                Err(std::sync::mpsc::RecvTimeoutError::Disconnected) => {
                    return Err(HelperCallError::BrokenPipe);
                }
            }
        }
    }

    fn terminate(mut self) {
        let _ = self.child.terminate_tree();
        drop(self.stdin);
        if let Some(thread) = self.reader_thread.take() {
            let _ = thread.join();
        }
    }
}

#[cfg(any(windows, unix))]
enum HelperCallError {
    /// The worker never received the complete request, so repeating it is safe.
    NotSent,
    /// The worker died after accepting the request; it may have acted on it.
    BrokenPipe,
    Cancelled,
    TimedOut,
}

#[cfg(any(windows, unix))]
static WARM_HELPER_POOL: std::sync::OnceLock<std::sync::Mutex<Vec<WarmHelper>>> =
    std::sync::OnceLock::new();

#[cfg(any(windows, unix))]
fn warm_helper_pool() -> &'static std::sync::Mutex<Vec<WarmHelper>> {
    WARM_HELPER_POOL.get_or_init(|| std::sync::Mutex::new(Vec::new()))
}

#[cfg(any(windows, unix))]
fn close_warm_helpers() {
    let workers: Vec<WarmHelper> = {
        let mut pool = warm_helper_pool().lock().unwrap_or_else(|p| p.into_inner());
        std::mem::take(&mut *pool)
    };
    for worker in workers {
        worker.terminate();
    }
}

#[cfg(any(windows, unix))]
fn take_warm_helper(python: &Path, helper: &Path) -> Result<WarmHelper, String> {
    let mut stale = Vec::new();
    let reused = {
        let mut pool = warm_helper_pool().lock().unwrap_or_else(|p| p.into_inner());
        let mut found = None;
        while let Some(mut worker) = pool.pop() {
            if worker.is_alive() {
                found = Some(worker);
                break;
            }
            stale.push(worker);
        }
        found
    };
    for worker in stale {
        worker.terminate();
    }
    match reused {
        Some(worker) => Ok(worker),
        None => WarmHelper::spawn(python, helper),
    }
}

#[cfg(any(windows, unix))]
fn return_warm_helper(worker: WarmHelper) {
    let evicted = {
        let mut pool = warm_helper_pool().lock().unwrap_or_else(|p| p.into_inner());
        if pool.len() < MAX_WARM_HELPERS {
            pool.push(worker);
            None
        } else {
            Some(worker)
        }
    };
    start_warm_helper_reaper();
    if let Some(worker) = evicted {
        worker.terminate();
    }
}

/// Stop workers nobody has used for a while, so an idle Tide holds no Python
/// process. The thread ends with the last pooled worker.
#[cfg(any(windows, unix))]
fn start_warm_helper_reaper() {
    static RUNNING: std::sync::Mutex<bool> = std::sync::Mutex::new(false);
    let mut running = RUNNING.lock().unwrap_or_else(|p| p.into_inner());
    if *running {
        return;
    }
    *running = std::thread::Builder::new()
        .name("tide-provider-idle".into())
        .spawn(|| loop {
            std::thread::sleep(Duration::from_secs(15));
            let mut running = RUNNING.lock().unwrap_or_else(|p| p.into_inner());
            let idle: Vec<WarmHelper> = {
                let mut pool = warm_helper_pool().lock().unwrap_or_else(|p| p.into_inner());
                let (alive, idle) = std::mem::take(&mut *pool)
                    .into_iter()
                    .partition(|worker| worker.last_used.elapsed() < WARM_HELPER_IDLE_TTL);
                *pool = alive;
                if pool.is_empty() {
                    *running = false;
                }
                idle
            };
            let done = !*running;
            drop(running);
            for worker in idle {
                worker.terminate();
            }
            if done {
                return;
            }
        })
        .is_ok();
}

/// The reply nobody waits for any more. A partial line is not that reply:
/// reusing the worker after one would answer the next request with this one's.
#[cfg(any(windows, unix))]
fn drain_abandoned(worker: &WarmHelper, wait: Duration) -> Option<Vec<u8>> {
    let deadline = Instant::now() + wait;
    loop {
        let left = deadline.saturating_duration_since(Instant::now());
        match worker.reply_rx.recv_timeout(left) {
            Ok(Ok(bytes)) if bytes.starts_with(PARTIAL_REPLY) => {}
            Ok(Ok(bytes)) => return Some(bytes),
            _ => return None,
        }
    }
}

/// Let a cancelled read finish in the background and keep its worker. Typing
/// cancels a suggestion request per keystroke; stopping the worker each time
/// would make every following request pay for a new Python process.
#[cfg(any(windows, unix))]
fn recycle_abandoned(worker: WarmHelper) {
    if ABANDONED_WORKERS.fetch_add(1, Ordering::AcqRel) >= MAX_WARM_HELPERS as u64 {
        ABANDONED_WORKERS.fetch_sub(1, Ordering::AcqRel);
        worker.terminate();
        return;
    }
    let slot = Arc::new(std::sync::Mutex::new(Some(worker)));
    let owned = slot.clone();
    let spawned = std::thread::Builder::new()
        .name("tide-provider-drain".into())
        .spawn(move || {
            let worker = owned.lock().unwrap_or_else(|p| p.into_inner()).take();
            if let Some(mut worker) = worker {
                match drain_abandoned(&worker, ABANDONED_REPLY_WAIT) {
                    Some(mut bytes) => {
                        bytes.zeroize();
                        worker.last_used = Instant::now();
                        return_warm_helper(worker);
                    }
                    _ => worker.terminate(),
                }
            }
            ABANDONED_WORKERS.fetch_sub(1, Ordering::AcqRel);
        })
        .is_ok();
    if !spawned {
        ABANDONED_WORKERS.fetch_sub(1, Ordering::AcqRel);
        if let Some(worker) = slot.lock().unwrap_or_else(|p| p.into_inner()).take() {
            worker.terminate();
        }
    }
}

/// Start a worker ahead of a request that is probably coming, such as when the
/// listener begins typing a search. It receives no account data until used.
#[cfg(any(windows, unix))]
pub fn prewarm() {
    static STARTING: AtomicBool = AtomicBool::new(false);
    let ready = warm_helper_pool()
        .lock()
        .unwrap_or_else(|p| p.into_inner())
        .iter()
        .any(|worker| worker.last_used.elapsed() < WARM_HELPER_IDLE_TTL);
    if ready || custom_helper() || STARTING.swap(true, Ordering::AcqRel) {
        return;
    }
    let spawned = std::thread::Builder::new()
        .name("tide-provider-prewarm".into())
        .spawn(|| {
            let (python, helper) = resolve_helper_paths();
            if let Ok(worker) = WarmHelper::spawn(&python, &helper) {
                return_warm_helper(worker);
            }
            STARTING.store(false, Ordering::Release);
        })
        .is_ok();
    if !spawned {
        STARTING.store(false, Ordering::Release);
    }
}
#[cfg(not(any(windows, unix)))]
pub fn prewarm() {}

#[cfg(any(windows, unix))]
fn custom_helper() -> bool {
    std::env::var_os("TIDE_PROVIDER_PYTHON").is_some()
        || std::env::var_os("TIDE_PROVIDER_HELPER").is_some()
}

#[cfg(any(windows, unix))]
fn resolve_helper_paths() -> (PathBuf, PathBuf) {
    #[cfg(windows)]
    let python = runtime_path(
        "TIDE_PROVIDER_PYTHON",
        &[".tools/provider-venv/Scripts/python.exe"],
        "python",
    );
    #[cfg(unix)]
    let python = runtime_path(
        "TIDE_PROVIDER_PYTHON",
        &[
            "Resources/python/bin/python3",
            // Linux AppImage: usr/lib/tide-music beside usr/bin.
            "lib/tide-music/python/bin/python3",
            ".tools/provider-venv/bin/python3",
        ],
        "python3",
    );
    let helper = runtime_path(
        "TIDE_PROVIDER_HELPER",
        &[
            "Resources/helpers/youtube_music.py",
            "lib/tide-music/helpers/youtube_music.py",
            "helpers/youtube_music.py",
        ],
        "tools/youtube_music.py",
    );
    (python, helper)
}

#[cfg(any(windows, unix))]
fn execute_helper(
    input: &[u8],
    cancel: Arc<AtomicBool>,
    timeout: Duration,
    reuse: Reuse,
    partial: &mut dyn FnMut(&[u8]),
) -> Result<HelperReply, String> {
    let (python, helper) = resolve_helper_paths();
    let pooled = reuse != Reuse::Never
        && !custom_helper()
        && !input.contains(&b'\n')
        && !input.contains(&b'\r');
    let mut bytes = if pooled {
        execute_warm(&python, &helper, input, cancel, timeout, reuse, partial)?
    } else {
        execute_helper_oneshot(&python, &helper, input, cancel, timeout)?
    };
    if bytes.len() > MAX_HELPER_RESPONSE_BYTES {
        bytes.zeroize();
        return Err("Account helper failed or response exceeded the size limit".into());
    }
    let response = decode_helper_reply(&bytes);
    bytes.zeroize();
    let reply = response.map_err(str::to_string)?;
    map_helper_reply(reply)
}

/// Whether a request may use a shared warm worker.
#[cfg(any(windows, unix))]
#[derive(Clone, Copy, PartialEq, Eq)]
enum Reuse {
    /// Sign-in and account switching get their own short-lived process.
    Never,
    /// Changes the account: never repeated once a worker may have seen it.
    Write,
    /// Safe to repeat, and to finish unobserved after a cancellation.
    Read,
}

#[cfg(any(windows, unix))]
fn execute_warm(
    python: &Path,
    helper: &Path,
    input: &[u8],
    cancel: Arc<AtomicBool>,
    timeout: Duration,
    reuse: Reuse,
    partial: &mut dyn FnMut(&[u8]),
) -> Result<Vec<u8>, String> {
    let Ok(mut worker) = take_warm_helper(python, helper) else {
        return execute_helper_oneshot(python, helper, input, cancel, timeout);
    };
    match worker.request(input, &cancel, timeout, partial) {
        Ok(bytes) => {
            return_warm_helper(worker);
            Ok(bytes)
        }
        Err(HelperCallError::Cancelled) => {
            if reuse == Reuse::Read {
                recycle_abandoned(worker);
            } else {
                worker.terminate();
            }
            Err("Account request cancelled or timed out".into())
        }
        Err(HelperCallError::TimedOut) => {
            worker.terminate();
            Err("Account request cancelled or timed out".into())
        }
        Err(HelperCallError::BrokenPipe) if reuse == Reuse::Write => {
            worker.terminate();
            Err("Account helper stopped unexpectedly".into())
        }
        Err(HelperCallError::NotSent | HelperCallError::BrokenPipe) => {
            worker.terminate();
            execute_helper_oneshot(python, helper, input, cancel, timeout)
        }
    }
}

#[cfg(any(windows, unix))]
const HELPER_UNAVAILABLE: &str = if cfg!(windows) {
    "Account helper unavailable. Run scripts/setup-provider.ps1"
} else if cfg!(target_os = "macos") {
    "Account helper unavailable. Reinstall Tide, or run scripts/setup-provider-macos.sh in a checkout"
} else {
    "Account helper unavailable. Reinstall Tide"
};

#[cfg(any(windows, unix))]
fn execute_helper_oneshot(
    python: &Path,
    helper: &Path,
    input: &[u8],
    cancel: Arc<AtomicBool>,
    timeout: Duration,
) -> Result<Vec<u8>, String> {
    let mut command = Command::new(python);
    command
        .arg("-I")
        // The macOS bundled interpreter and its libraries are sealed resources.
        .arg("-B")
        .arg(helper)
        .env("TIDE_APP_VERSION", env!("CARGO_PKG_VERSION"))
        .stdin(Stdio::piped())
        .stdout(Stdio::piped())
        .stderr(Stdio::null());
    let mut child =
        tide_playback::OwnedProcess::spawn(&mut command).map_err(|_| HELPER_UNAVAILABLE)?;
    let mut stdin = child
        .take_stdin()
        .ok_or("Account helper input unavailable")?;
    let mut data = input.to_vec();
    let writer = std::thread::spawn(move || {
        let result = stdin.write_all(&data);
        data.zeroize();
        result
    });
    let stdout = child
        .take_stdout()
        .ok_or("Account helper output unavailable")?;
    let reader = std::thread::spawn(move || {
        let mut bytes = Vec::with_capacity(4096);
        stdout
            .take(MAX_HELPER_RESPONSE_BYTES as u64 + 1)
            .read_to_end(&mut bytes)
            .map(|_| bytes)
    });
    let started = Instant::now();
    let mut poll_ms = 5_u64;
    let status = loop {
        if cancel.load(Ordering::Acquire) || started.elapsed() > timeout {
            let _ = child.terminate_tree();
            let _ = writer.join();
            let _ = reader.join();
            return Err("Account request cancelled or timed out".into());
        }
        match child.try_wait() {
            Ok(Some(status)) => break status,
            Ok(None) => {
                std::thread::sleep(Duration::from_millis(poll_ms));
                poll_ms = (poll_ms * 2).min(25);
            }
            Err(_) => {
                let _ = child.terminate_tree();
                let _ = writer.join();
                let _ = reader.join();
                return Err("Account helper stopped unexpectedly".into());
            }
        }
    };
    let _ = child.terminate_tree();
    writer
        .join()
        .map_err(|_| "Account helper input failed")?
        .map_err(|_| "Account helper input failed")?;
    let mut bytes = reader
        .join()
        .map_err(|_| "Account helper output failed")?
        .map_err(|_| "Account helper output failed")?;
    if !status.success() || bytes.len() > MAX_HELPER_RESPONSE_BYTES {
        bytes.zeroize();
        return Err("Account helper failed or response exceeded the size limit".into());
    }
    Ok(bytes)
}

#[cfg(any(windows, unix))]
fn map_helper_reply(reply: HelperReply) -> Result<HelperReply, String> {
    let response: Result<Response, String> = match reply.response {
        // The app explains these itself, and an error here would also discard a
        // sign-in renewed by the same reply.
        Response::Error { code }
            if code == "lyrics_unavailable" || code.starts_with("feedback_") =>
        {
            Ok(Response::Error { code })
        }
        Response::Error { code } if code == "runtime" => {
            Err(if cfg!(windows) {
                "Install the optional account helper with scripts/setup-provider.ps1"
            } else if cfg!(target_os = "linux") {
                "The account helper is incomplete. Reinstall Tide"
            } else {
                "The account helper is incomplete. Reinstall Tide, or run scripts/setup-provider-macos.sh in a checkout"
            }
            .into())
        }
        Response::Error { code } if code == "profile" => {
            Err("Select cookies.sqlite inside your Zen profile, or use Import session for a custom profile".into())
        }
        Response::Error { code } if code == "no_profile" => {
            Err("No Zen profile signed in to YouTube Music was found. Sign in at music.youtube.com in Zen (outside a container), then try again".into())
        }
        Response::Error { code } if code == "profile_read" => {
            Err("Zen's cookie database could not be read. Close Zen after signing in, then reconnect using the same profile.".into())
        }
        Response::Error { code } if code == "cookie_ambiguity" => {
            Err("Zen has conflicting YouTube sign-in cookies. Use Account > Advanced > Import session with request headers from the intended YouTube Music account.".into())
        }
        Response::Error { code } if code == "container" => {
            Err("Sign-in was found in a Zen container. Tide currently needs YouTube Music signed in on a tab outside that container.".into())
        }
        Response::Error { code }
            if code == "session" || code == "request" || code == "supermix_unavailable" || code == "artist_unavailable" || code == "album_unavailable" =>
        {
            Ok(Response::Error { code })
        }
        Response::Error { code } if code == "login_browser" => Err(
            "Could not open the sign-in browser. Install Zen or set TIDE_ZEN_EXE, or use Import session"
                .into(),
        ),
        Response::Error { code } if code == "login_blocked" => Err(
            "Google declined this browser's login. Use Import session from your regular browser"
                .into(),
        ),
        Response::Error { code } if code == "login_closed" || code == "login_timeout" => {
            Err("Sign-in window closed or timed out. Choose Connect account to try again".into())
        }
        Response::Error { code } if code == "cleanup" => {
            Err("Sign-in browser cleanup failed. Close the temporary Zen window and retry Connect account".into())
        }
        Response::Error { .. } => {
            Err("YouTube Music request failed. Re-import a fresh session and try again".into())
        }
        response => Ok(response),
    };
    let response = response?;
    Ok(HelperReply {
        response,
        refreshed: reply.refreshed,
    })
}

#[cfg(any(windows, unix))]
fn runtime_path(variable: &str, relatives: &[&str], fallback: &str) -> PathBuf {
    if let Some(path) = std::env::var_os(variable) {
        return path.into();
    }
    static PYTHON_CACHE: std::sync::OnceLock<PathBuf> = std::sync::OnceLock::new();
    static HELPER_CACHE: std::sync::OnceLock<PathBuf> = std::sync::OnceLock::new();
    let cache = match variable {
        "TIDE_PROVIDER_PYTHON" => Some(&PYTHON_CACHE),
        "TIDE_PROVIDER_HELPER" => Some(&HELPER_CACHE),
        _ => None,
    };
    if let Some(cached) = cache.and_then(|c| c.get()) {
        return cached.clone();
    }
    let resolved = (|| {
        if let Ok(exe) = std::env::current_exe() {
            if let Some(parent) = exe.parent() {
                if variable == "TIDE_PROVIDER_HELPER" && parent.join(fallback).is_file() {
                    return parent.join(fallback);
                }
                for directory in parent.ancestors().take(5) {
                    for relative in relatives {
                        let path = directory.join(relative);
                        if path.is_file() {
                            return path;
                        }
                    }
                }
            }
        }
        PathBuf::from(fallback)
    })();
    if let Some(cache) = cache {
        let _ = cache.set(resolved.clone());
    }
    resolved
}

#[cfg(windows)]
fn private_directory(path: &Path) -> Result<(), String> {
    use std::os::windows::ffi::OsStrExt;
    use windows_sys::Win32::{
        Foundation::LocalFree,
        Security::{
            Authorization::ConvertStringSecurityDescriptorToSecurityDescriptorW, SetFileSecurityW,
            DACL_SECURITY_INFORMATION, PROTECTED_DACL_SECURITY_INFORMATION,
        },
    };
    fs::create_dir_all(path).map_err(|_| "Could not create account storage")?;
    let sddl: Vec<u16> = "D:P(A;OICI;FA;;;SY)(A;OICI;FA;;;OW)"
        .encode_utf16()
        .chain(Some(0))
        .collect();
    let name: Vec<u16> = path.as_os_str().encode_wide().chain(Some(0)).collect();
    let mut descriptor = std::ptr::null_mut();
    // SAFETY: null-terminated UTF-16 inputs and a freshly allocated descriptor,
    // freed exactly once below. The protected ACL grants only owner and SYSTEM.
    unsafe {
        if ConvertStringSecurityDescriptorToSecurityDescriptorW(
            sddl.as_ptr(),
            1,
            &mut descriptor,
            std::ptr::null_mut(),
        ) == 0
        {
            return Err("Could not protect account storage permissions".into());
        }
        let ok = SetFileSecurityW(
            name.as_ptr(),
            DACL_SECURITY_INFORMATION | PROTECTED_DACL_SECURITY_INFORMATION,
            descriptor,
        );
        LocalFree(descriptor);
        if ok == 0 {
            return Err("Could not protect account storage permissions".into());
        }
    }
    Ok(())
}
#[cfg(unix)]
fn private_directory(path: &Path) -> Result<(), String> {
    use std::os::unix::fs::{DirBuilderExt, MetadataExt, OpenOptionsExt, PermissionsExt};
    match fs::symlink_metadata(path) {
        Ok(meta) => {
            if meta.file_type().is_symlink() || !meta.is_dir() {
                return Err("Account storage must be an ordinary private directory".into());
            }
        }
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => {
            fs::DirBuilder::new()
                .recursive(true)
                .mode(0o700)
                .create(path)
                .map_err(|_| "Could not create account storage")?;
        }
        Err(_) => return Err("Could not inspect account storage".into()),
    }
    let dir = fs::OpenOptions::new()
        .read(true)
        .custom_flags(libc::O_NOFOLLOW)
        .open(path)
        .map_err(|_| "Account storage must be an ordinary private directory")?;
    let meta = dir
        .metadata()
        .map_err(|_| "Could not inspect account storage")?;
    if !meta.is_dir() {
        return Err("Account storage must be an ordinary private directory".into());
    }
    // SAFETY: geteuid has no preconditions and always succeeds.
    if meta.uid() != unsafe { libc::geteuid() } {
        return Err("Account storage owner does not match the current user".into());
    }
    dir.set_permissions(fs::Permissions::from_mode(0o700))
        .map_err(|_| "Could not protect account storage permissions")?;
    Ok(())
}
#[cfg(not(any(windows, unix)))]
fn private_directory(_: &Path) -> Result<(), String> {
    Err("Account storage is unsupported on this platform".into())
}

#[cfg(windows)]
fn crypt(bytes: &[u8], encrypt: bool) -> Result<Vec<u8>, &'static str> {
    use windows_sys::Win32::{
        Foundation::LocalFree,
        Security::Cryptography::{
            CryptProtectData, CryptUnprotectData, CRYPTPROTECT_UI_FORBIDDEN, CRYPT_INTEGER_BLOB,
        },
    };
    let input = CRYPT_INTEGER_BLOB {
        cbData: bytes.len() as u32,
        pbData: bytes.as_ptr() as *mut u8,
    };
    let mut output = CRYPT_INTEGER_BLOB {
        cbData: 0,
        pbData: std::ptr::null_mut(),
    };
    // SAFETY: input points to a live slice; output is owned Windows allocation,
    // copied and freed once. No machine-wide DPAPI flag or interactive prompt.
    unsafe {
        let ok = if encrypt {
            CryptProtectData(
                &input,
                std::ptr::null(),
                std::ptr::null(),
                std::ptr::null(),
                std::ptr::null(),
                CRYPTPROTECT_UI_FORBIDDEN,
                &mut output,
            )
        } else {
            CryptUnprotectData(
                &input,
                std::ptr::null_mut(),
                std::ptr::null(),
                std::ptr::null(),
                std::ptr::null(),
                CRYPTPROTECT_UI_FORBIDDEN,
                &mut output,
            )
        };
        if ok == 0 {
            return Err("Windows could not protect or unlock the session. Reconnect your account");
        }
        let result = std::slice::from_raw_parts(output.pbData, output.cbData as usize).to_vec();
        std::slice::from_raw_parts_mut(output.pbData, output.cbData as usize).zeroize();
        LocalFree(output.pbData.cast());
        Ok(result)
    }
}
#[cfg(windows)]
fn protect(bytes: &[u8]) -> Result<Vec<u8>, &'static str> {
    crypt(bytes, true)
}
#[cfg(windows)]
fn unprotect(bytes: &[u8]) -> Result<Vec<u8>, &'static str> {
    crypt(bytes, false)
}

#[cfg(unix)]
const SEALED_MAGIC: [u8; 4] = *b"TIDE";
#[cfg(unix)]
const SEALED_VERSION: u8 = 1;
#[cfg(unix)]
const SEALED_HEADER_LEN: usize = 5;

#[cfg(unix)]
fn seal_bytes(key_store: &dyn SessionKeyStore, plaintext: &[u8]) -> Result<Vec<u8>, &'static str> {
    use ring::{
        aead::{Aad, LessSafeKey, Nonce, UnboundKey, AES_256_GCM, NONCE_LEN},
        rand::{SecureRandom, SystemRandom},
    };
    let key_bytes = key_store.load_or_create_key()?;
    let unbound = UnboundKey::new(&AES_256_GCM, &*key_bytes)
        .map_err(|_| "Could not initialize session cipher")?;
    let key = LessSafeKey::new(unbound);

    let mut nonce_bytes = [0u8; NONCE_LEN];
    SystemRandom::new()
        .fill(&mut nonce_bytes)
        .map_err(|_| "Could not generate session nonce")?;
    let nonce = Nonce::assume_unique_for_key(nonce_bytes);

    let header = [
        SEALED_MAGIC[0],
        SEALED_MAGIC[1],
        SEALED_MAGIC[2],
        SEALED_MAGIC[3],
        SEALED_VERSION,
    ];
    let mut in_out = zeroize::Zeroizing::new(plaintext.to_vec());
    key.seal_in_place_append_tag(nonce, Aad::from(&header), &mut *in_out)
        .map_err(|_| "Could not seal account session")?;

    let mut out = Vec::with_capacity(SEALED_HEADER_LEN + NONCE_LEN + in_out.len());
    out.extend_from_slice(&header);
    out.extend_from_slice(&nonce_bytes);
    out.extend_from_slice(&in_out);
    Ok(out)
}

#[cfg(unix)]
fn unseal_bytes(key_store: &dyn SessionKeyStore, sealed: &[u8]) -> Result<Vec<u8>, &'static str> {
    use ring::aead::{Aad, LessSafeKey, Nonce, UnboundKey, AES_256_GCM, NONCE_LEN};
    let min_len = SEALED_HEADER_LEN + NONCE_LEN + AES_256_GCM.tag_len();
    if sealed.len() < min_len {
        return Err("Saved session is invalid or truncated. Reconnect your account");
    }
    let (header, rest) = sealed.split_at(SEALED_HEADER_LEN);
    if header[..4] != SEALED_MAGIC || header[4] != SEALED_VERSION {
        return Err("Saved session format is unsupported. Reconnect your account");
    }
    let (nonce_bytes, ciphertext) = rest.split_at(NONCE_LEN);
    let open = |key_bytes: &[u8; 32]| -> Result<Option<Vec<u8>>, &'static str> {
        let nonce = Nonce::try_assume_unique_for_key(nonce_bytes)
            .map_err(|_| "Saved session nonce is invalid")?;
        let unbound = UnboundKey::new(&AES_256_GCM, key_bytes)
            .map_err(|_| "Could not initialize session cipher")?;
        let mut buffer = zeroize::Zeroizing::new(ciphertext.to_vec());
        Ok(LessSafeKey::new(unbound)
            .open_in_place(nonce, Aad::from(header), &mut buffer)
            .ok()
            .map(|plaintext| plaintext.to_vec()))
    };

    let key = key_store
        .load_key()?
        .ok_or("Account session key is missing. Reconnect your account")?;
    if let Some(plaintext) = open(&key)? {
        return Ok(plaintext);
    }
    if let Some(other) = key_store.load_other_key()? {
        if let Some(plaintext) = open(&other)? {
            key_store.keep_other_key(&other);
            return Ok(plaintext);
        }
    }
    Err("Could not unlock the saved session. Reconnect your account")
}

#[cfg(test)]
mod tests {
    #[test]
    fn warm_workers_are_reused_and_never_repeat_an_account_change() {
        let python = Path::new(if cfg!(windows) { "python" } else { "python3" });
        if Command::new(python).arg("--version").output().is_err() {
            return; // Contributors without Python still have the other tests.
        }
        let directory = std::env::temp_dir().join(format!("tide-warm-{}", std::process::id()));
        fs::create_dir_all(&directory).unwrap();
        let (helper, log) = (directory.join("stub.py"), directory.join("requests.log"));
        // Records every request it accepts, then answers, stalls or dies.
        fs::write(
            &helper,
            r#"
import os, sys, time
log = os.path.join(os.path.dirname(os.path.abspath(__file__)), "requests.log")
def handle(line):
    with open(log, "a") as out:
        out.write(line.strip() + "\n")
    if "die" in line and "--serve" in sys.argv:
        os._exit(1)
    if "slow" in line:
        time.sleep(0.5)
    print(os.getpid(), flush=True)
if "--serve" in sys.argv:
    for line in sys.stdin:
        handle(line)
else:
    handle(sys.stdin.read())
"#,
        )
        .unwrap();
        let live = || Arc::new(AtomicBool::new(false));
        let ask = |input: &str, reuse, cancel| {
            execute_warm(
                python,
                &helper,
                input.as_bytes(),
                cancel,
                Duration::from_secs(20),
                reuse,
                &mut |_| {},
            )
            .map(|bytes| String::from_utf8(bytes).unwrap().trim().to_owned())
        };
        let first = ask("a", Reuse::Read, live()).unwrap();
        assert_eq!(ask("b", Reuse::Write, live()).unwrap(), first);

        // Cancelling a read returns at once, and its worker comes back.
        let cancel = live();
        let trigger = cancel.clone();
        let stopper = std::thread::spawn(move || {
            std::thread::sleep(Duration::from_millis(100));
            trigger.store(true, Ordering::Release);
        });
        let started = Instant::now();
        assert!(ask("slow", Reuse::Read, cancel).is_err());
        assert!(started.elapsed() < Duration::from_millis(400));
        stopper.join().unwrap();
        while warm_helper_pool().lock().unwrap().is_empty() {
            assert!(started.elapsed() < Duration::from_secs(20));
            std::thread::sleep(Duration::from_millis(10));
        }
        assert_eq!(ask("c", Reuse::Read, live()).unwrap(), first);

        // A read may be repeated after a crash. An account change may not.
        assert!(ask("die-read", Reuse::Read, live()).is_ok());
        assert!(ask("die-write", Reuse::Write, live()).is_err());
        close_warm_helpers();
        let seen = fs::read_to_string(&log).unwrap();
        assert_eq!(seen.matches("die-read").count(), 2);
        assert_eq!(seen.matches("die-write").count(), 1);
        fs::remove_dir_all(directory).unwrap();
    }

    #[test]
    fn partial_lines_precede_a_reply_and_never_answer_the_next_request() {
        let python = Path::new(if cfg!(windows) { "python" } else { "python3" });
        if Command::new(python).arg("--version").output().is_err() {
            return; // Contributors without Python still have the other tests.
        }
        let directory = std::env::temp_dir().join(format!("tide-partial-{}", std::process::id()));
        fs::create_dir_all(&directory).unwrap();
        let helper = directory.join("stub.py");
        fs::write(
            &helper,
            r#"
import json, sys, time
for line in sys.stdin:
    print(json.dumps({"type": "partial", "tracks": [], "total": 5}), flush=True)
    time.sleep(0.4)
    print(line.strip(), flush=True)
"#,
        )
        .unwrap();
        let mut worker = WarmHelper::spawn(python, &helper).unwrap();
        let cancel = AtomicBool::new(false);
        let mut seen = Vec::new();
        let reply = worker.request(b"one", &cancel, Duration::from_secs(20), &mut |line| {
            seen.push(serde_json::from_slice::<Response>(line).unwrap());
        });
        assert_eq!(reply.ok().unwrap().trim_ascii(), b"one");
        assert!(matches!(
            seen.as_slice(),
            [Response::Partial { tracks, total: Some(5), .. }] if tracks.is_empty()
        ));

        // Leaving the page as soon as its first songs arrive: the worker is
        // drained past the partial line before it serves anyone else.
        let abandoned = worker.request(b"two", &cancel, Duration::from_secs(20), &mut |_| {
            cancel.store(true, Ordering::Release);
        });
        assert!(matches!(abandoned, Err(HelperCallError::Cancelled)));
        cancel.store(false, Ordering::Release);
        let next = worker.request(b"three", &cancel, Duration::from_secs(20), &mut |_| {});
        // Without a drain the stale reply is what comes back first.
        assert_eq!(next.ok().unwrap().trim_ascii(), b"two");
        assert_eq!(
            drain_abandoned(&worker, Duration::from_secs(8))
                .unwrap()
                .trim_ascii(),
            b"three"
        );
        worker.terminate();
        fs::remove_dir_all(directory).unwrap();
    }

    #[test]
    fn unexpected_helper_lines_never_become_another_requests_reply() {
        let line = br#"{"type": "partial", "id": "PLa", "tracks": [], "total": 5}"#;
        assert!(decode_partial(line, Some("PLa")).is_some());
        assert!(decode_partial(line, Some("PLb")).is_none());
        assert!(decode_partial(line, None).is_none(), "not Liked Songs");
        assert!(decode_partial(&line[..40], Some("PLa")).is_none());
        assert!(decode_partial(br#"{"type": "partial", "tracks": 1}"#, None).is_none());

        let python = Path::new(if cfg!(windows) { "python" } else { "python3" });
        if Command::new(python).arg("--version").output().is_err() {
            return; // Contributors without Python still have the other tests.
        }
        let directory = std::env::temp_dir().join(format!("tide-lines-{}", std::process::id()));
        fs::create_dir_all(&directory).unwrap();
        let helper = directory.join("stub.py");
        fs::write(
            &helper,
            r#"
import sys
early = '{"type": "partial", "tracks": []}\n'
for line in sys.stdin:
    line = line.strip()
    reply = '{"for": "%s"}\n' % line
    sys.stdout.write({"twice": early * 2 + reply, "damaged": early[:30] + "\n" + reply,
        "cut": '{"type": "par\n' + reply, "huge": early[:-3] + " " * 3000000 + "]}\n" + reply,
        "late": reply + early}.get(line, reply))
    sys.stdout.flush()
"#,
        )
        .unwrap();
        let cancel = AtomicBool::new(false);
        let ask = |worker: &mut WarmHelper, input: &str, seen: &mut usize| {
            worker
                .request(
                    input.as_bytes(),
                    &cancel,
                    Duration::from_secs(20),
                    &mut |_| *seen += 1,
                )
                .map(|bytes| String::from_utf8(bytes).unwrap().trim().to_owned())
        };
        // A helper that predates early lines, a repeated and a damaged line: the
        // reply is the reply, and the worker stays in step.
        let mut worker = WarmHelper::spawn(python, &helper).unwrap();
        for (input, reports) in [("plain", 0), ("twice", 1), ("damaged", 1), ("plain", 0)] {
            let mut seen = 0;
            let reply = ask(&mut worker, input, &mut seen).ok().unwrap();
            assert_eq!(reply, format!(r#"{{"for": "{input}"}}"#));
            assert_eq!(seen, reports, "{input}");
        }
        // An early line after its reply: the worker is given up, not trusted.
        assert!(ask(&mut worker, "late", &mut 0).is_ok());
        std::thread::sleep(Duration::from_millis(300));
        assert!(matches!(
            ask(&mut worker, "plain", &mut 0),
            Err(HelperCallError::NotSent)
        ));
        worker.terminate();
        for input in ["cut", "huge"] {
            let mut worker = WarmHelper::spawn(python, &helper).unwrap();
            assert!(matches!(
                ask(&mut worker, input, &mut 0),
                Err(HelperCallError::BrokenPipe)
            ));
            worker.terminate();
        }
        fs::remove_dir_all(directory).unwrap();
    }

    #[test]
    fn auth_rejection_is_stale_after_cookie_renewal() {
        let old = "__Secure-3PAPISID=old; VISITOR_INFO1_LIVE=old";
        assert!(same_authentication_cookies(
            old,
            "__Secure-3PAPISID=old; VISITOR_INFO1_LIVE=new"
        ));
        assert!(!same_authentication_cookies(
            old,
            "__Secure-3PAPISID=new; VISITOR_INFO1_LIVE=old"
        ));
    }

    #[test]
    fn read_only_browse_contract_has_distinct_sections_and_retains_cookie_refresh() {
        for (request, action, section) in [
            (
                Request::LibraryAlbums,
                "libraryalbums",
                BrowseSection::Albums,
            ),
            (
                Request::LibraryArtists,
                "libraryartists",
                BrowseSection::Artists,
            ),
            (Request::History, "history", BrowseSection::History),
        ] {
            assert_eq!(
                serde_json::to_value(request).unwrap(),
                serde_json::json!({"action":action})
            );
            let payload = serde_json::json!({
                "type":"browse", "section": section_name(section), "cards":[], "truncated":false,
                "refreshed_headers":{"cookie":"__Secure-3PAPISID=fresh", "x-goog-authuser":"1"},
            });
            let reply = decode_helper_reply(&serde_json::to_vec(&payload).unwrap()).unwrap();
            assert!(
                matches!(reply.response, Response::Browse { section: actual, cards, truncated: false } if actual == section && cards.is_empty())
            );
            assert!(reply.refreshed.0.is_some());
        }
        assert!(decode_helper_reply(
            br#"{"type":"browse","section":"unknown","cards":[],"truncated":false}"#
        )
        .is_err());
    }

    #[test]
    fn a_partly_loaded_library_names_where_it_continues() {
        assert_eq!(
            serde_json::to_value(Request::LibraryStart).unwrap(),
            serde_json::json!({"action":"library"})
        );
        let reply = |more: &str| {
            let json = format!(
                r#"{{"type":"library","account":"A","playlists":[],"truncated":false{more}}}"#
            );
            match decode_helper_reply(json.as_bytes()).unwrap().response {
                Response::Library { more, .. } => more,
                _ => panic!("expected a library"),
            }
        };
        assert!(reply("").is_none());
        let rest = reply(r#","more":{"token":"abc%253D","loaded":25}"#).unwrap();
        assert_eq!(
            serde_json::to_value(Request::LibraryMore(rest)).unwrap(),
            serde_json::json!({"action":"librarymore","token":"abc%253D","loaded":25})
        );
        // Fails closed: such a reply never verifies the account.
        for more in [r#"{"loaded":25}"#, r#"{"token":5,"loaded":25}"#, "7"] {
            let json = format!(
                r#"{{"type":"library","account":"A","playlists":[],"truncated":false,"more":{more}}}"#
            );
            assert!(decode_helper_reply(json.as_bytes()).is_err());
        }
        let reply = decode_helper_reply(
            br#"{"type":"playlists","playlists":[],"truncated":true,
            "refreshed_headers":{"cookie":"__Secure-3PAPISID=fresh", "x-goog-authuser":"1"}}"#,
        )
        .unwrap();
        assert!(matches!(
            reply.response,
            Response::Playlists {
                truncated: true,
                ..
            }
        ));
        assert!(reply.refreshed.0.is_some());
    }

    #[test]
    fn typed_search_contract_retains_cookie_refresh_and_rejects_unknown_kind() {
        let request = Request::Search {
            query: "Band".into(),
            kind: SearchKind::Albums,
            continuation: None,
        };
        assert_eq!(
            serde_json::to_value(request).unwrap(),
            serde_json::json!({"action":"search","query":"Band","kind":"albums"})
        );
        let next = Request::Search {
            query: "Band".into(),
            kind: SearchKind::Videos,
            continuation: Some("page2".into()),
        };
        assert_eq!(
            serde_json::to_value(next).unwrap(),
            serde_json::json!({"action":"search","query":"Band","kind":"videos","continuation":"page2"})
        );
        let reply = decode_helper_reply(
            br#"{
            "type": "search", "kind": "albums", "cards": [],
            "refreshed_headers": {"cookie": "__Secure-3PAPISID=fresh", "x-goog-authuser": "1"}
        }"#,
        )
        .unwrap();
        assert!(
            matches!(reply.response, Response::Search {kind: SearchKind::Albums, cards, continuation: None} if cards.is_empty())
        );
        assert!(reply.refreshed.0.is_some());
        assert!(decode_helper_reply(br#"{"type":"search","kind":"unknown","cards":[]}"#).is_err());
    }

    fn section_name(section: BrowseSection) -> &'static str {
        match section {
            BrowseSection::Albums => "albums",
            BrowseSection::Artists => "artists",
            BrowseSection::History => "history",
            BrowseSection::Explore => "explore",
        }
    }
    // These fixtures intentionally use the production machine-wide Windows mutex.
    // Serialize fixture owners while keeping each test's real cross-thread locking.
    #[cfg(windows)]
    static SESSION_FIXTURES: std::sync::Mutex<()> = std::sync::Mutex::new(());
    use super::*;

    #[cfg(windows)]
    #[test]
    fn native_login_profiles_are_unique_and_drop_only_the_owned_profile() {
        let _fixture = SESSION_FIXTURES.lock().unwrap_or_else(|e| e.into_inner());
        let directory = std::env::temp_dir().join(format!(
            "tide-login-profile-{}-{}",
            std::process::id(),
            LEASE_COUNTER.fetch_add(1, Ordering::Relaxed)
        ));
        private_directory(&directory).unwrap();
        let provider = Provider {
            directory: directory.clone(),
        };
        let first = provider.new_login_directory().unwrap();
        let second = provider.new_login_directory().unwrap();
        assert_ne!(first.path(), second.path());
        assert_eq!(first.path().parent(), Some(directory.as_path()));
        let first_path = first.path().to_owned();
        let second_path = second.path().to_owned();
        fs::write(first_path.join("fixture"), b"nonsecret fixture").unwrap();
        fs::write(second_path.join("fixture"), b"another fixture").unwrap();
        drop(first);
        assert!(!first_path.exists());
        assert!(second_path.join("fixture").is_file());
        drop(second);
        assert!(!second_path.exists());
        assert!(directory.is_dir());
        let alias = Provider {
            directory: PathBuf::from(directory.to_string_lossy().to_ascii_uppercase()),
        };
        let profile = alias.new_login_directory().unwrap();
        let profile_path = profile.path().to_owned();
        assert!(
            provider.owns_login_directory(&profile_path),
            "physical parent must match across Windows path casing"
        );
        assert!(!provider.owns_login_directory(&directory));
        drop(profile);
        assert!(!profile_path.exists());
        fs::remove_dir(directory).unwrap();
    }

    #[cfg(windows)]
    #[test]
    fn native_rotation_merges_without_rollback_deletion_or_account_switch() {
        let _fixture = SESSION_FIXTURES.lock().unwrap_or_else(|e| e.into_inner());
        let directory = std::env::temp_dir().join(format!(
            "tide-native-merge-{}-{}",
            std::process::id(),
            LEASE_COUNTER.fetch_add(1, Ordering::Relaxed)
        ));
        private_directory(&directory).unwrap();
        let provider = Provider {
            directory: directory.clone(),
        };
        let original_cookie = "__Secure-3PAPISID=old; SID=old; PREF=quiet";
        provider.import_bytes(&serde_json::to_vec(&serde_json::json!({"cookie":original_cookie, "x-goog-authuser":"1", "x-goog-pageid":"123"})).unwrap()).unwrap();
        let before = cookie_jar(original_cookie).unwrap();
        let after = cookie_jar("__Secure-3PAPISID=fresh; SID=new; PREF=quiet").unwrap();
        assert!(!provider
            .merge_playback_cookies(0, before.as_bytes(), after.as_bytes())
            .unwrap());
        assert!(!provider
            .merge_playback_cookies(1, before.as_bytes(), b"malformed")
            .unwrap());
        let omitted = cookie_jar(concat!("__Secure-3PAPISID=", "old")).unwrap();
        assert!(!provider
            .merge_playback_cookies(1, before.as_bytes(), omitted.as_bytes())
            .unwrap());
        assert!(provider
            .merge_playback_cookies(1, before.as_bytes(), after.as_bytes())
            .unwrap());
        let saved = provider.headers().unwrap();
        assert_eq!(saved["x-goog-pageid"], "123");
        assert!(saved["cookie"].contains("PREF=quiet"));
        assert!(saved["cookie"].contains("SID=new"));
        let stale_cohort = cookie_jar("__Secure-3PAPISID=fresh; SID=old; PREF=quiet").unwrap();
        let conflicting = cookie_jar("__Secure-3PAPISID=fresh; SID=later; PREF=quiet").unwrap();
        assert!(!provider
            .merge_playback_cookies(1, stale_cohort.as_bytes(), conflicting.as_bytes())
            .unwrap());
        let encrypted = fs::read(directory.join("session.dpapi")).unwrap();
        assert!(!provider
            .merge_playback_cookies(1, before.as_bytes(), after.as_bytes())
            .unwrap());
        let stale_api = refresh_fixture(
            "home",
            serde_json::json!({"cookie":"__Secure-3PAPISID=later", "x-goog-authuser":"1", "x-goog-pageid":"123"}),
        );
        assert!(!provider.persist_refreshed_headers(
            &stale_api.refreshed,
            Some("1"),
            Some("123"),
            original_cookie,
            &AtomicBool::new(false)
        ));
        assert_eq!(
            fs::read(directory.join("session.dpapi")).unwrap(),
            encrypted
        );
        provider.disconnect().unwrap();
        fs::remove_dir_all(directory).unwrap();
    }

    #[cfg(windows)]
    #[test]
    fn api_auth_rotation_preserves_concurrent_non_auth_cookies_and_metadata() {
        let _fixture = SESSION_FIXTURES.lock().unwrap_or_else(|e| e.into_inner());
        for concurrent_update in [false, true] {
            let directory = std::env::temp_dir().join(format!(
                "tide-api-merge-{}-{}",
                std::process::id(),
                LEASE_COUNTER.fetch_add(1, Ordering::Relaxed)
            ));
            private_directory(&directory).unwrap();
            let provider = Provider {
                directory: directory.clone(),
            };
            let baseline = "__Secure-3PAPISID=old; SID=old; PREF=quiet; KEEP=retained";
            provider
                .import_bytes(
                    &serde_json::to_vec(&serde_json::json!({
                        "cookie":baseline, "x-goog-authuser":"1", "x-goog-pageid":"123",
                        "x-goog-visitor-id":"visitor-original", "user-agent":"agent-original"
                    }))
                    .unwrap(),
                )
                .unwrap();
            if concurrent_update {
                let before = cookie_jar(baseline).unwrap();
                let after = cookie_jar(
                    "__Secure-3PAPISID=old; SID=old; PREF=native; KEEP=retained; NATIVE=added",
                )
                .unwrap();
                assert!(provider
                    .merge_playback_cookies(1, before.as_bytes(), after.as_bytes())
                    .unwrap());
            }
            // Simulate newer metadata and a different serialization order while
            // the API request is in flight; neither changes account identity.
            let mut current = provider.headers().unwrap();
            if !concurrent_update {
                current.insert(
                    "cookie".into(),
                    "KEEP=retained; __Secure-3PAPISID=old; PREF=quiet; SID=old".into(),
                );
            }
            current.insert("x-goog-visitor-id".into(), "visitor-current".into());
            current.insert("user-agent".into(), "agent-current".into());
            provider
                .import_bytes(&serde_json::to_vec(&current).unwrap())
                .unwrap();
            let candidate = refresh_fixture(
                "home",
                serde_json::json!({
                    "cookie":"__Secure-3PAPISID=api-fresh; SID=api-fresh; PREF=api; API=added",
                    "x-goog-authuser":"1", "x-goog-pageid":"123",
                    "x-goog-visitor-id":"visitor-stale", "user-agent":"agent-stale"
                }),
            );
            assert!(provider.persist_refreshed_headers(
                &candidate.refreshed,
                Some("1"),
                Some("123"),
                baseline,
                &AtomicBool::new(false)
            ));
            let saved = provider.headers().unwrap();
            let cookies = scoped_header_cookies(&saved["cookie"]).unwrap();
            assert_eq!(cookies.0["__Secure-3PAPISID"], "api-fresh");
            assert_eq!(cookies.0["SID"], "api-fresh");
            assert_eq!(
                cookies.0["PREF"],
                if concurrent_update { "native" } else { "api" }
            );
            assert_eq!(cookies.0["KEEP"], "retained");
            assert_eq!(cookies.0["API"], "added");
            assert_eq!(
                cookies.0.get("NATIVE").map(String::as_str),
                concurrent_update.then_some("added")
            );
            assert_eq!(saved["x-goog-visitor-id"], "visitor-current");
            assert_eq!(saved["user-agent"], "agent-current");
            let encrypted = fs::read(directory.join("session.dpapi")).unwrap();
            assert!(!encrypted
                .windows(b"api-fresh".len())
                .any(|bytes| bytes == b"api-fresh"));
            // Repeating the same completed response must not change storage.
            assert!(!provider.persist_refreshed_headers(
                &candidate.refreshed,
                Some("1"),
                Some("123"),
                baseline,
                &AtomicBool::new(false)
            ));
            assert_eq!(
                fs::read(directory.join("session.dpapi")).unwrap(),
                encrypted
            );
            provider.disconnect().unwrap();
            fs::remove_dir_all(directory).unwrap();
        }
    }

    #[cfg(windows)]
    #[test]
    fn api_refresh_rejects_newer_auth_cohort_even_if_signing_cookie_is_unchanged() {
        let _fixture = SESSION_FIXTURES.lock().unwrap_or_else(|e| e.into_inner());
        let directory = std::env::temp_dir().join(format!(
            "tide-api-auth-conflict-{}-{}",
            std::process::id(),
            LEASE_COUNTER.fetch_add(1, Ordering::Relaxed)
        ));
        private_directory(&directory).unwrap();
        let provider = Provider {
            directory: directory.clone(),
        };
        let baseline = "__Secure-3PAPISID=old; SID=old; PREF=quiet";
        provider
            .import_bytes(
                &serde_json::to_vec(&serde_json::json!({
                    "cookie":baseline, "x-goog-authuser":"1", "x-goog-pageid":"123"
                }))
                .unwrap(),
            )
            .unwrap();
        let before = cookie_jar(baseline).unwrap();
        let after = cookie_jar("__Secure-3PAPISID=old; SID=native-fresh; PREF=quiet").unwrap();
        assert!(provider
            .merge_playback_cookies(1, before.as_bytes(), after.as_bytes())
            .unwrap());
        let encrypted = fs::read(directory.join("session.dpapi")).unwrap();
        let candidate = refresh_fixture(
            "tracks",
            serde_json::json!({
                "cookie":"__Secure-3PAPISID=api-stale; SID=api-stale; PREF=api-stale",
                "x-goog-authuser":"1", "x-goog-pageid":"123"
            }),
        );
        assert!(!provider.persist_refreshed_headers(
            &candidate.refreshed,
            Some("1"),
            Some("123"),
            baseline,
            &AtomicBool::new(false)
        ));
        assert_eq!(
            fs::read(directory.join("session.dpapi")).unwrap(),
            encrypted
        );
        let saved = provider.headers().unwrap();
        assert_eq!(
            scoped_header_cookies(&saved["cookie"]).unwrap().0["SID"],
            "native-fresh"
        );
        for (authuser, pageid) in [("2", "123"), ("1", "456")] {
            // The original authentication cookies do not authorize overwriting
            // an account or page selection made while the request was in flight.
            provider
                .import_bytes(
                    &serde_json::to_vec(&serde_json::json!({
                        "cookie":baseline, "x-goog-authuser":authuser, "x-goog-pageid":pageid
                    }))
                    .unwrap(),
                )
                .unwrap();
            let selected = fs::read(directory.join("session.dpapi")).unwrap();
            assert!(!provider.persist_refreshed_headers(
                &candidate.refreshed,
                Some("1"),
                Some("123"),
                baseline,
                &AtomicBool::new(false)
            ));
            assert_eq!(fs::read(directory.join("session.dpapi")).unwrap(), selected);
        }
        provider.disconnect().unwrap();
        fs::remove_dir_all(directory).unwrap();
    }

    #[test]
    fn native_cookie_scope_and_visitor_bounds_are_enforced() {
        let bytes = b"# Netscape HTTP Cookie File\n#HttpOnly_.youtube.com\tTRUE\t/\tTRUE\t0\tSID\tfixture\n.evil.test\tTRUE\t/\tTRUE\t0\tSID\tforeign\n.youtube.com\tTRUE\t/subpath\tTRUE\t0\tPREF\tforeign\n";
        let cookies = scoped_cookie_snapshot(bytes).unwrap();
        assert_eq!(cookies.0.len(), 1);
        assert_eq!(cookies.0["SID"], "fixture");
        let scoped = scoped_cookie_snapshot(
            b".youtube.com\tTRUE\t/\tTRUE\t0\tSID\tdomain-session\nyoutube.com\tFALSE\t/\tTRUE\t0\tSID\troot-host-only\nmusic.youtube.com\tFALSE\t/\tTRUE\t0\tPREF\tmusic-host-only\n",
        )
        .unwrap();
        assert_eq!(scoped.0.len(), 2);
        assert_eq!(scoped.0["SID"], "domain-session");
        assert_eq!(scoped.0["PREF"], "music-host-only");
        assert!(scoped_cookie_snapshot(
            b"youtube.com\tTRUE\t/\tTRUE\t0\tSID\tdomain-one\n.youtube.com\tTRUE\t/\tTRUE\t0\tSID\tdomain-two\n"
        )
        .is_err());
        assert!(scoped_cookie_snapshot(&vec![b'x'; MAX_SESSION + 1]).is_err());
        for length in [4096, 4097] {
            let headers = serde_json::to_vec(&serde_json::json!({"cookie":"__Secure-3PAPISID=fixture", "x-goog-authuser":"1", "x-goog-visitor-id":"v".repeat(length)})).unwrap();
            assert_eq!(parse_headers(&headers).is_ok(), length == 4096);
        }
    }

    fn refresh_fixture(response_type: &str, refreshed: serde_json::Value) -> HelperReply {
        let mut response = match response_type {
            "error" => serde_json::json!({"type":"error", "code":"request"}),
            "home" => serde_json::json!({"type":"home", "cards":[]}),
            "library" => {
                serde_json::json!({"type":"library", "account":"Fixture", "playlists":[], "truncated":false})
            }
            _ => serde_json::json!({"type":"tracks", "tracks":[], "truncated":false}),
        };
        response["refreshed_headers"] = refreshed;
        decode_helper_reply(&serde_json::to_vec(&response).unwrap()).unwrap()
    }

    #[test]
    fn refreshed_headers_are_optional_bounded_and_ignored_on_errors() {
        let headers = serde_json::json!({"cookie":"__Secure-3PAPISID=fresh", "x-goog-authuser":"1", "x-goog-visitor-id":"fixturevisitor"});
        for response_type in ["library", "tracks", "home"] {
            let reply = refresh_fixture(response_type, headers.clone());
            assert_eq!(
                reply.refreshed.0.as_ref().unwrap()["x-goog-visitor-id"],
                "fixturevisitor"
            );
        }
        assert!(refresh_fixture("error", headers).refreshed.0.is_none());
        for invalid in [
            serde_json::json!("invalid"),
            serde_json::json!({"cookie":12}),
            serde_json::json!({"cookie":concat!("__Secure-3PAPISID=", "fixture\nInjected:value")}),
            serde_json::json!({"cookie":format!("__Secure-3PAPISID={}", "x".repeat(MAX_SESSION))}),
        ] {
            let reply = refresh_fixture("tracks", invalid);
            assert!(matches!(reply.response, Response::Tracks { .. }));
            assert!(reply.refreshed.0.is_none());
        }
        for response in [
            serde_json::json!({"type":"artist", "name":"Band", "tracks":[], "truncated":false}),
            serde_json::json!({"type":"artists", "artists":[]}),
        ] {
            let mut response = response;
            response["refreshed_headers"] =
                serde_json::json!({"cookie":"__Secure-3PAPISID=fresh", "x-goog-authuser":"1"});
            let reply = decode_helper_reply(&serde_json::to_vec(&response).unwrap()).unwrap();
            assert!(
                reply.refreshed.0.is_some(),
                "artist navigation must retain refreshed session cookies"
            );
        }
        let reply = decode_helper_reply(br#"{"type":"home","cards":[]}"#).unwrap();
        assert!(reply.refreshed.0.is_none());
    }

    #[test]
    fn large_playlist_keeps_metadata_and_optional_credentials_separate() {
        let tracks: Vec<_> = (0..tide_core::MAX_QUEUE_TRACKS)
            .map(|index| {
                serde_json::json!({
                    "title":format!("Track {index}"), "artist":"Fixture artist",
                    "album":"Fixture album", "source":format!("fixture-{index}"),
                    "artwork_url":"https://i.ytimg.com/fixture.jpg"
                })
            })
            .collect();
        let bytes = serde_json::to_vec(&serde_json::json!({
            "type":"tracks", "tracks":tracks, "truncated":true,
            "refreshed_headers":{"cookie":"__Secure-3PAPISID=fresh", "x-goog-authuser":"1"}
        }))
        .unwrap();
        let reply = decode_helper_reply(&bytes).unwrap();
        let Response::Tracks {
            tracks, truncated, ..
        } = reply.response
        else {
            panic!("Playlist response was lost");
        };
        assert!(truncated);
        assert_eq!(tracks.len(), tide_core::MAX_QUEUE_TRACKS);
        assert_eq!(tracks.last().unwrap().title, "Track 1999");
        assert_eq!(reply.refreshed.0.as_ref().unwrap()["x-goog-authuser"], "1");

        // An ambiguous optional update must not discard playable results.
        let reply = decode_helper_reply(
            br#"{"type":"tracks","tracks":[],"truncated":false,"refreshed_headers":{"cookie":"__Secure-3PAPISID=fresh" },"refreshed_headers":null}"#,
        )
        .unwrap();
        assert!(matches!(reply.response, Response::Tracks { .. }));
        assert!(reply.refreshed.0.is_none());
    }

    #[cfg(windows)]
    #[test]
    fn successful_refresh_is_encrypted_and_updates_existing_playback_lease() {
        let _fixture = SESSION_FIXTURES.lock().unwrap_or_else(|e| e.into_inner());
        let directory = std::env::temp_dir().join(format!(
            "tide-refresh-test-{}-{}",
            std::process::id(),
            LEASE_COUNTER.fetch_add(1, Ordering::Relaxed)
        ));
        private_directory(&directory).unwrap();
        let provider = Provider {
            directory: directory.clone(),
        };
        provider.import_bytes(br#"{"cookie":"__Secure-3PAPISID=old", "x-goog-authuser":"1", "x-goog-pageid":"123"}"#).unwrap();
        let connection_before_refresh = provider.saved_connection().unwrap();
        let lease = provider.cookie_lease().unwrap().unwrap();
        let lease_path = lease.path().to_owned();
        let reply = refresh_fixture(
            "home",
            serde_json::json!({"cookie":"__Secure-3PAPISID=fresh", "x-goog-authuser":"1", "x-goog-pageid":"123", "x-goog-visitor-id":"fixturevisitor"}),
        );
        assert!(provider.persist_refreshed_headers(
            &reply.refreshed,
            Some("1"),
            Some("123"),
            "__Secure-3PAPISID=old",
            &AtomicBool::new(false)
        ));
        assert_eq!(
            provider.headers().unwrap()["cookie"],
            "__Secure-3PAPISID=fresh"
        );
        assert!(provider.saved_connection().unwrap() == connection_before_refresh);
        let encrypted = fs::read(directory.join("session.dpapi")).unwrap();
        assert!(!encrypted
            .windows(b"fresh".len())
            .any(|window| window == b"fresh"));
        provider.refresh_cookie_lease(&lease).unwrap();
        let jar = fs::read_to_string(&lease_path).unwrap();
        assert!(jar.contains("fresh"));
        assert!(!jar.contains("old"));
        drop(lease);
        assert!(!lease_path.exists());
        provider.disconnect().unwrap();
        fs::remove_dir_all(directory).unwrap();
    }

    #[cfg(windows)]
    #[test]
    fn rejected_refresh_preserves_session_and_selected_identity() {
        let _fixture = SESSION_FIXTURES.lock().unwrap_or_else(|e| e.into_inner());
        let directory = std::env::temp_dir().join(format!(
            "tide-refresh-reject-test-{}-{}",
            std::process::id(),
            LEASE_COUNTER.fetch_add(1, Ordering::Relaxed)
        ));
        private_directory(&directory).unwrap();
        let provider = Provider {
            directory: directory.clone(),
        };
        provider.import_bytes(br#"{"cookie":"__Secure-3PAPISID=old", "x-goog-authuser":"1", "x-goog-pageid":"123"}"#).unwrap();
        let original = fs::read(directory.join("session.dpapi")).unwrap();
        for candidate in [
            serde_json::json!({"cookie":"__Secure-3PAPISID=fresh", "x-goog-authuser":"2", "x-goog-pageid":"123"}),
            serde_json::json!({"cookie":"__Secure-3PAPISID=fresh", "x-goog-authuser":"1", "x-goog-pageid":"456"}),
            serde_json::json!({"cookie":"__Secure-3PAPISID=fresh", "x-goog-authuser":"1"}),
            serde_json::json!({"cookie":"__Secure-3PAPISID=", "x-goog-authuser":"1", "x-goog-pageid":"123"}),
        ] {
            let reply = refresh_fixture("tracks", candidate);
            assert!(!provider.persist_refreshed_headers(
                &reply.refreshed,
                Some("1"),
                Some("123"),
                "__Secure-3PAPISID=old",
                &AtomicBool::new(false)
            ));
            assert_eq!(fs::read(directory.join("session.dpapi")).unwrap(), original);
        }
        let valid = serde_json::json!({"cookie":"__Secure-3PAPISID=fresh", "x-goog-authuser":"1", "x-goog-pageid":"123"});
        let error = refresh_fixture("error", valid.clone());
        assert!(!provider.persist_refreshed_headers(
            &error.refreshed,
            Some("1"),
            Some("123"),
            "__Secure-3PAPISID=old",
            &AtomicBool::new(false)
        ));
        let cancelled = refresh_fixture("tracks", valid);
        assert!(!provider.persist_refreshed_headers(
            &cancelled.refreshed,
            Some("1"),
            Some("123"),
            "__Secure-3PAPISID=old",
            &AtomicBool::new(true)
        ));
        assert_eq!(fs::read(directory.join("session.dpapi")).unwrap(), original);
        provider.disconnect().unwrap();
        fs::remove_dir_all(directory).unwrap();
    }

    #[cfg(windows)]
    #[test]
    fn disconnect_waits_for_in_flight_session_commit() {
        let _fixture = SESSION_FIXTURES.lock().unwrap_or_else(|e| e.into_inner());
        let directory = std::env::temp_dir().join(format!(
            "tide-disconnect-lock-test-{}-{}",
            std::process::id(),
            LEASE_COUNTER.fetch_add(1, Ordering::Relaxed)
        ));
        private_directory(&directory).unwrap();
        let provider = Provider {
            directory: directory.clone(),
        };
        provider
            .import_bytes(br#"{"cookie":"__Secure-3PAPISID=old", "x-goog-authuser":"1"}"#)
            .unwrap();
        let guard = SessionWriteLock::acquire(&directory).unwrap();
        let (ready_tx, ready_rx) = std::sync::mpsc::channel();
        let (done_tx, done_rx) = std::sync::mpsc::channel();
        let worker = std::thread::spawn(move || {
            ready_tx.send(()).unwrap();
            done_tx.send(provider.disconnect()).unwrap();
        });
        ready_rx.recv_timeout(Duration::from_secs(2)).unwrap();
        let blocked = done_rx.recv_timeout(Duration::from_millis(150));
        let session_retained = directory.join("session.dpapi").exists();
        drop(guard);
        let result = match blocked {
            Ok(result) => result,
            Err(_) => done_rx.recv_timeout(Duration::from_secs(2)).unwrap(),
        };
        worker.join().unwrap();
        result.unwrap();
        assert!(
            session_retained,
            "disconnect bypassed the session commit guard"
        );
        assert!(!directory.join("session.dpapi").exists());
        fs::remove_dir_all(directory).unwrap();
    }

    #[cfg(windows)]
    #[test]
    fn login_generation_preserves_legacy_refreshes_and_tracks_explicit_imports() {
        let _fixture = SESSION_FIXTURES.lock().unwrap_or_else(|e| e.into_inner());
        let directory = std::env::temp_dir().join(format!(
            "tide-connection-revision-test-{}-{}",
            std::process::id(),
            LEASE_COUNTER.fetch_add(1, Ordering::Relaxed)
        ));
        private_directory(&directory).unwrap();
        let provider = Provider {
            directory: directory.clone(),
        };
        assert!(provider.saved_connection().unwrap().is_none());
        let legacy =
            br#"{"cookie":"__Secure-3PAPISID=old", "x-goog-authuser":"1", "x-goog-pageid":"123"}"#;
        fs::write(directory.join("session.dpapi"), protect(legacy).unwrap()).unwrap();
        assert!(provider
            .saved_connection()
            .unwrap()
            .unwrap()
            .revision
            .is_none());
        let refreshed =
            br#"{"cookie":"__Secure-3PAPISID=fresh", "x-goog-authuser":"1", "x-goog-pageid":"123"}"#;
        provider.write_session(refreshed, false).unwrap();
        assert!(provider
            .saved_connection()
            .unwrap()
            .unwrap()
            .revision
            .is_none());
        provider.import_bytes(legacy).unwrap();
        let imported = provider.saved_connection().unwrap().unwrap();
        assert!(imported.revision.is_some());
        assert_eq!(imported.account_index, 1);
        assert_eq!(imported.page_id.as_deref(), Some("123"));
        assert!(!provider
            .headers()
            .unwrap()
            .contains_key(CONNECTION_REVISION));
        provider.write_session(refreshed, false).unwrap();
        assert!(provider.saved_connection().unwrap().unwrap() == imported);
        // A reconnect of the same identity must still notify the running player.
        provider.import_bytes(refreshed).unwrap();
        assert!(provider.saved_connection().unwrap().unwrap().revision != imported.revision);
        provider.import_bytes(br#"{"cookie":"__Secure-3PAPISID=fresh", "x-goog-authuser":"2", "x-goog-pageid":"456"}"#).unwrap();
        let switched = provider.saved_connection().unwrap().unwrap();
        assert_eq!(switched.account_index, 2);
        assert_eq!(switched.page_id.as_deref(), Some("456"));
        provider.disconnect().unwrap();
        assert!(provider.saved_connection().unwrap().is_none());
        fs::remove_dir_all(directory).unwrap();
    }
    #[cfg(windows)]
    #[test]
    fn reconnect_rejects_stale_playback_lease_and_verified_candidate() {
        let _fixture = SESSION_FIXTURES.lock().unwrap_or_else(|e| e.into_inner());
        // Isolate this multi-step race scenario from other storage fixtures.
        let directory = std::env::temp_dir().join(format!(
            "tide-adoption-race-test-{}-{}",
            std::process::id(),
            LEASE_COUNTER.fetch_add(1, Ordering::Relaxed)
        ));
        private_directory(&directory).unwrap();
        let _guard = SessionWriteLock::acquire(&directory).unwrap();
        let provider = Provider {
            directory: directory.clone(),
        };
        let old = br#"{"cookie":"__Secure-3PAPISID=old", "x-goog-authuser":"1"}"#;
        let fresh = br#"{"cookie":"__Secure-3PAPISID=fresh", "x-goog-authuser":"1"}"#;
        provider.import_bytes(old).unwrap();
        let (original, lease) = provider.playback_connection().unwrap();
        let lease = lease.unwrap();
        let before = fs::read(lease.path()).unwrap();
        provider.import_bytes(fresh).unwrap();
        let current = provider.saved_connection().unwrap();
        assert!(provider
            .refresh_cookie_lease_for_connection(&lease, original.as_ref().unwrap())
            .is_err());
        assert_eq!(fs::read(lease.path()).unwrap(), before);
        let candidate = serde_json::from_slice(old).unwrap();
        assert!(provider
            .save_verified_session_for_connection(candidate, &AtomicBool::new(false), &original)
            .is_err());
        assert!(provider.saved_connection().unwrap() == current);
        provider
            .refresh_cookie_lease_for_connection(&lease, current.as_ref().unwrap())
            .unwrap();
        assert!(fs::read(lease.path()).unwrap() != before);
        provider.disconnect().unwrap();
        assert!(provider
            .save_verified_session_for_connection(
                serde_json::from_slice(fresh).unwrap(),
                &AtomicBool::new(false),
                &current
            )
            .is_err());
        assert!(provider.saved_connection().unwrap().is_none());
        drop(lease);
        fs::remove_dir_all(directory).unwrap();
    }
    #[test]
    fn feedback_envelope_does_not_send_local_account_revision_to_the_helper() {
        let request = Request::Feedback {
            request: FeedbackRequest::Rate {
                video_id: "K4DyBUG242c".into(),
                rating: Rating::Like,
            },
            expected: SavedConnection {
                revision: Some("local-generation".into()),
                account_index: 1,
                page_id: None,
            },
        };
        assert_eq!(
            serde_json::to_value(request).unwrap(),
            serde_json::json!({
                "action":"feedback", "request":{"kind":"rate", "video_id":"K4DyBUG242c", "rating":"LIKE"}
            })
        );
        let reply = decode_helper_reply(br#"{"type":"error","code":"feedback_unconfirmed","refreshed_headers":{"cookie":"__Secure-3PAPISID=fresh", "x-goog-authuser":"1"}}"#).unwrap();
        assert!(reply.refreshed.0.is_some());
        let lyrics = decode_helper_reply(br#"{"type":"error","code":"lyrics_unavailable","refreshed_headers":{"cookie":"__Secure-3PAPISID=fresh", "x-goog-authuser":"1"}}"#).unwrap();
        assert!(
            lyrics.refreshed.0.is_some(),
            "Optional lyrics failures must retain refreshed cookies"
        );
        // Both must also survive the step that turns codes into messages.
        for code in ["feedback_entry_changed", "feedback_unconfirmed"] {
            let bytes = format!(
                r#"{{"type":"error","code":"{code}","refreshed_headers":{{"cookie":"__Secure-3PAPISID=fresh", "x-goog-authuser":"1"}}}}"#
            );
            let reply = map_helper_reply(decode_helper_reply(bytes.as_bytes()).unwrap()).unwrap();
            assert!(matches!(reply.response, Response::Error { code: kept } if kept == code));
            assert!(reply.refreshed.0.is_some());
        }
    }
    #[test]
    fn an_empty_cookie_does_not_block_the_rest_of_the_session() {
        let cookies = scoped_header_cookies("__Secure-3PAPISID=x; FOO=; SID=y").unwrap();
        assert_eq!(cookies.0.len(), 2);
        assert!(same_authentication_cookies(
            "__Secure-3PAPISID=x; FOO=",
            "__Secure-3PAPISID=x; FOO="
        ));
        assert!(!same_authentication_cookies(
            "__Secure-3PAPISID=x; FOO=",
            "__Secure-3PAPISID=y; FOO="
        ));
    }

    #[cfg(windows)]
    #[test]
    fn changed_account_rejects_collection_write_before_starting_any_helper() {
        let _fixture = SESSION_FIXTURES.lock().unwrap_or_else(|e| e.into_inner());
        let directory = std::env::temp_dir().join(format!(
            "tide-feedback-binding-{}-{}",
            std::process::id(),
            LEASE_COUNTER.fetch_add(1, Ordering::Relaxed)
        ));
        private_directory(&directory).unwrap();
        let provider = Provider {
            directory: directory.clone(),
        };
        provider
            .import_bytes(br#"{"cookie":"__Secure-3PAPISID=old", "x-goog-authuser":"1"}"#)
            .unwrap();
        let mut expected = provider.saved_connection().unwrap().unwrap();
        expected.account_index = 2;
        let result = provider.execute(
            Request::Feedback {
                request: FeedbackRequest::History {
                    video_id: "K4DyBUG242c".into(),
                },
                expected,
            },
            Arc::new(AtomicBool::new(false)),
        );
        assert!(
            matches!(result, Err(message) if message == "Account changed or collection action is invalid; choose the action again")
        );
        fs::remove_dir_all(directory).unwrap();
    }

    #[test]
    fn radio_request_matches_helper_contract() {
        let request = Request::Radio {
            video_id: "K4DyBUG242c".into(),
        };
        assert_eq!(
            serde_json::to_value(request).unwrap(),
            serde_json::json!({
                "action": "radio", "video_id": "K4DyBUG242c"
            })
        );
    }
    #[test]
    fn autoplay_request_matches_helper_contract() {
        let request = Request::Autoplay {
            video_id: "K4DyBUG242c".into(),
            exclude: vec!["abcdefghijk".into()],
            playlist_id: None,
        };
        assert_eq!(
            serde_json::to_value(request).unwrap(),
            serde_json::json!({
                "action": "autoplay", "video_id": "K4DyBUG242c", "exclude": ["abcdefghijk"]
            })
        );
    }
    #[test]
    fn supermix_request_matches_helper_contract() {
        assert_eq!(
            serde_json::to_value(Request::Supermix).unwrap(),
            serde_json::json!({"action": "supermix"})
        );
    }
    #[test]
    fn older_metadata_without_artwork_still_deserializes() {
        let response: Response = serde_json::from_value(serde_json::json!({
            "type": "tracks", "tracks": [{"title":"Song", "artist":"", "album":"", "source":"fixture"}],
            "truncated":false
        })).unwrap();
        let Response::Tracks { tracks, .. } = response else {
            panic!("expected tracks")
        };
        assert_eq!(tracks[0].artwork_url, None);
        let playlist: Playlist = serde_json::from_value(serde_json::json!({
            "id":"PLfixture", "title":"Mix", "subtitle":""
        }))
        .unwrap();
        let card: Card = serde_json::from_value(serde_json::json!({
            "id":"PLfixture", "title":"Mix", "subtitle":"", "kind":"playlist", "shelf":"For you"
        }))
        .unwrap();
        assert_eq!(playlist.artwork_url, None);
        assert_eq!(card.artwork_url, None);
    }
    #[test]
    fn only_needed_headers_are_retained() {
        let headers = parse_headers(
            concat!(
                "Cookie: __Secure-3PAPISID=",
                "fixture",
                "\r\nAuthorization: ignored\r\nHost: unrelated.example\r\nX-Goog-AuthUser: 0"
            )
            .as_bytes(),
        )
        .unwrap();
        assert_eq!(headers.len(), 4);
        assert_eq!(headers["authorization"], "SAPISIDHASH");
        assert_eq!(headers["x-origin"], "https://music.youtube.com");
    }
    #[test]
    fn rejects_missing_or_injected_auth() {
        assert!(parse_headers(b"{\"cookie\":\"other=fixture\"}").is_err());
        assert!(parse_headers(
            concat!("{\"cookie\":\"SAPISID=", "fixture", "\\nInjected: value\"}").as_bytes()
        )
        .is_err());
    }
    #[test]
    fn jar_is_scoped_to_youtube() {
        let jar = cookie_jar("SAPISID=fixture; PREF=test").unwrap();
        assert!(jar.contains(".youtube.com\tTRUE\t/\tTRUE\t0\tSAPISID\tfixture"));
        assert!(!jar.contains(".google.com"));
        assert!(cookie_jar(&"a=b;".repeat(MAX_SESSION / 4)).is_err());
    }
    #[cfg(windows)]
    #[test]
    fn dpapi_roundtrip_and_tamper_rejection() {
        let encrypted = protect(b"public fixture").unwrap();
        assert_ne!(encrypted, b"public fixture");
        assert_eq!(unprotect(&encrypted).unwrap(), b"public fixture");
        assert!(unprotect(b"invalid ciphertext").is_err());
    }
    #[cfg(windows)]
    #[test]
    fn imported_session_is_encrypted_and_lease_is_removed() {
        let _fixture = SESSION_FIXTURES.lock().unwrap_or_else(|e| e.into_inner());
        let directory = std::env::temp_dir().join(format!(
            "tide-account-test-{}-{}",
            std::process::id(),
            LEASE_COUNTER.fetch_add(1, Ordering::Relaxed)
        ));
        private_directory(&directory).unwrap();
        let provider = Provider {
            directory: directory.clone(),
        };
        // Verification takes place outside the storage lock. Its eventual result
        // cannot replace an account imported/disconnected in the meantime.
        let first =
            parse_headers(concat!("Cookie: __Secure-3PAPISID=", "fixture-first").as_bytes())
                .unwrap();
        let second =
            parse_headers(concat!("Cookie: __Secure-3PAPISID=", "fixture-second").as_bytes())
                .unwrap();
        let baseline = provider.import_baseline().unwrap();
        let cancel = AtomicBool::new(false);
        provider
            .commit_browser_session(first.clone(), baseline, &cancel)
            .unwrap();
        let baseline = provider.import_baseline().unwrap();
        provider
            .import_bytes(concat!("Cookie: __Secure-3PAPISID=", "fixture-newer").as_bytes())
            .unwrap();
        let newer = provider.import_baseline().unwrap();
        assert_eq!(
            provider.commit_browser_session(second.clone(), baseline, &cancel),
            Err(SessionImportError::SessionChanged)
        );
        assert_eq!(provider.import_baseline().unwrap(), newer);
        let baseline = provider.import_baseline().unwrap();
        provider.disconnect().unwrap();
        assert_eq!(
            provider.commit_browser_session(second.clone(), baseline, &cancel),
            Err(SessionImportError::SessionChanged)
        );
        assert!(!provider.is_connected());
        cancel.store(true, Ordering::Release);
        assert_eq!(
            provider.commit_browser_session(second, None, &cancel),
            Err(SessionImportError::Cancelled)
        );
        assert!(!provider.is_connected());
        let pending = directory.join("playback-4294967295-2.pending");
        fs::write(&pending, b"fixture").unwrap();
        let stale = directory.join("playback-4294967295-1.txt");
        fs::write(&stale, b"public fixture").unwrap();
        let stale_copy = directory.join("playback-4294967295-1797944494921761700-28.txt");
        fs::write(&stale_copy, b"public fixture").unwrap();
        let active = directory.join(format!("playback-{}-999.txt", std::process::id()));
        fs::write(&active, b"public fixture").unwrap();
        remove_stale_leases(&directory);
        assert!(!stale.exists());
        assert!(!stale_copy.exists());
        assert!(!pending.exists());
        assert!(active.exists());
        let stale_profile = directory.join("login-4294967295-1");
        fs::create_dir(&stale_profile).unwrap();
        fs::write(stale_profile.join("public-fixture"), b"fixture").unwrap();
        remove_stale_leases(&directory);
        assert!(!stale_profile.exists());
        let owned_profile = directory.join(format!("login-{}-1000", std::process::id()));
        fs::create_dir(&owned_profile).unwrap();
        let guard = LoginDirectory {
            path: owned_profile.clone(),
            parent: directory.clone(),
        };
        drop(guard);
        assert!(!owned_profile.exists());
        let input = directory.join("fixture-input.txt");
        fs::write(&input, concat!("Cookie: __Secure-3PAPISID=", "fixture")).unwrap();
        provider.import_session(&input).unwrap();
        assert!(provider.is_connected());
        let encrypted = fs::read(directory.join("session.dpapi")).unwrap();
        assert!(!encrypted.windows(7).any(|s| s == b"fixture"));
        let mut candidate = provider.headers().unwrap();
        candidate.insert("x-goog-authuser".into(), "1".into());
        assert!(provider
            .save_verified_session(candidate.clone(), &AtomicBool::new(true))
            .is_err());
        assert_eq!(
            fs::read(directory.join("session.dpapi")).unwrap(),
            encrypted
        );
        assert_eq!(provider.account_index(), 0);
        provider
            .save_verified_session(candidate, &AtomicBool::new(false))
            .unwrap();
        assert_eq!(provider.account_index(), 1);
        let lease = provider.cookie_lease().unwrap().unwrap();
        let path = lease.path().to_owned();
        assert!(path.is_file());
        drop(lease);
        assert!(!path.exists());
        provider.disconnect().unwrap();
        assert!(!provider.is_connected());
        assert!(input.exists());
        fs::remove_dir_all(directory).unwrap();
    }

    #[cfg(unix)]
    struct InMemoryKeyStore {
        key: std::sync::Mutex<Option<[u8; 32]>>,
    }

    #[cfg(unix)]
    impl InMemoryKeyStore {
        fn new() -> Self {
            Self {
                key: std::sync::Mutex::new(None),
            }
        }

        fn has_key(&self) -> bool {
            self.key.lock().unwrap().is_some()
        }
    }

    /// Live check of the Linux keyring path. Run inside a private session:
    /// `dbus-run-session` with an unlocked gnome-keyring (or without one, to
    /// exercise the 0600 key-file fallback) and XDG_DATA_HOME in a temp dir.
    #[cfg(all(unix, not(target_os = "macos")))]
    #[test]
    #[ignore = "needs a D-Bus session; uses the session's keyring or the key-file fallback"]
    fn linux_key_store_round_trip() {
        use std::os::unix::fs::PermissionsExt;
        let data = std::env::var_os("XDG_DATA_HOME").expect("isolated XDG_DATA_HOME");
        assert!(
            std::path::Path::new(&data).starts_with("/tmp"),
            "Run with XDG_DATA_HOME in a temp dir"
        );
        let store = LinuxKeyStore;
        store.delete_key().unwrap();
        assert!(store.load_key().unwrap().is_none());
        let key = store.load_or_create_key().unwrap();
        assert_eq!(*store.load_key().unwrap().unwrap(), *key);
        assert_eq!(*store.load_or_create_key().unwrap(), *key);
        let file = LinuxKeyStore::key_file().unwrap();
        let keyring = LinuxKeyStore::with_keyring(LinuxKeyStore::keyring_item).is_some();
        if keyring {
            assert!(!file.exists(), "With a keyring the key never touches disk");
        } else {
            let mode = fs::metadata(&file).unwrap().permissions().mode();
            assert_eq!(mode & 0o777, 0o600);
        }
        println!(
            "PASS key store via {}",
            if keyring {
                "Secret Service keyring"
            } else {
                "0600 key file"
            }
        );
        store.delete_key().unwrap();
        assert!(store.load_key().unwrap().is_none());
        assert!(!file.exists());
    }

    /// A keyring that still holds an old key beside a newer key file.
    #[cfg(unix)]
    #[derive(Default)]
    struct TwoKeys(std::sync::Mutex<(Option<[u8; 32]>, Option<[u8; 32]>)>);
    #[cfg(unix)]
    impl SessionKeyStore for TwoKeys {
        fn load_key(&self) -> Result<Option<zeroize::Zeroizing<[u8; 32]>>, &'static str> {
            let keys = self.0.lock().unwrap();
            Ok(keys.0.or(keys.1).map(zeroize::Zeroizing::new))
        }
        fn load_or_create_key(&self) -> Result<zeroize::Zeroizing<[u8; 32]>, &'static str> {
            self.load_key()?.ok_or("No key")
        }
        fn delete_key(&self) -> Result<(), &'static str> {
            Ok(())
        }
        fn load_other_key(&self) -> Result<Option<zeroize::Zeroizing<[u8; 32]>>, &'static str> {
            Ok(self.0.lock().unwrap().1.map(zeroize::Zeroizing::new))
        }
        fn keep_other_key(&self, key: &[u8; 32]) {
            *self.0.lock().unwrap() = (Some(*key), None);
        }
    }
    #[cfg(unix)]
    #[test]
    fn a_session_sealed_with_the_key_file_opens_despite_an_older_keyring_key() {
        let store = TwoKeys::default();
        *store.0.lock().unwrap() = (None, Some([2; 32]));
        let sealed = seal_bytes(&store, b"session").unwrap();
        store.0.lock().unwrap().0 = Some([1; 32]);
        assert_eq!(unseal_bytes(&store, &sealed).unwrap(), b"session");
        assert_eq!(*store.0.lock().unwrap(), (Some([2; 32]), None));
        assert_eq!(unseal_bytes(&store, &sealed).unwrap(), b"session");
        store.0.lock().unwrap().0 = Some([3; 32]);
        assert!(unseal_bytes(&store, &sealed).is_err());
    }
    #[cfg(unix)]
    impl SessionKeyStore for InMemoryKeyStore {
        fn load_key(&self) -> Result<Option<zeroize::Zeroizing<[u8; 32]>>, &'static str> {
            Ok(self
                .key
                .lock()
                .map_err(|_| "Key store lock poisoned")?
                .map(zeroize::Zeroizing::new))
        }

        fn load_or_create_key(&self) -> Result<zeroize::Zeroizing<[u8; 32]>, &'static str> {
            use ring::rand::SecureRandom;
            let mut guard = self.key.lock().map_err(|_| "Key store lock poisoned")?;
            if let Some(existing) = *guard {
                return Ok(zeroize::Zeroizing::new(existing));
            }
            let mut fresh = [0u8; 32];
            ring::rand::SystemRandom::new()
                .fill(&mut fresh)
                .map_err(|_| "Could not generate session key")?;
            *guard = Some(fresh);
            Ok(zeroize::Zeroizing::new(fresh))
        }

        fn delete_key(&self) -> Result<(), &'static str> {
            let mut guard = self.key.lock().map_err(|_| "Key store lock poisoned")?;
            if let Some(mut existing) = guard.take() {
                existing.zeroize();
            }
            Ok(())
        }
    }

    #[cfg(unix)]
    #[test]
    fn unix_seal_unseal_roundtrip_tamper_truncation_and_missing_key() {
        let store = InMemoryKeyStore::new();
        let plaintext = b"{\"cookie\":\"__Secure-3PAPISID=testval; PREF=1\"}";
        let sealed = seal_bytes(&store, plaintext).unwrap();
        assert!(store.has_key());
        assert_eq!(&sealed[..4], &SEALED_MAGIC);
        assert_eq!(sealed[4], SEALED_VERSION);
        assert_eq!(sealed.len(), SEALED_HEADER_LEN + 12 + plaintext.len() + 16);
        assert!(!sealed.windows(7).any(|w| w == b"testval"));
        assert_eq!(unseal_bytes(&store, &sealed).unwrap(), plaintext);

        let sealed_again = seal_bytes(&store, plaintext).unwrap();
        assert_ne!(sealed_again, sealed);
        assert_eq!(unseal_bytes(&store, &sealed_again).unwrap(), plaintext);

        // Tamper header magic, version, nonce, ciphertext, and authentication tag.
        for idx in [0, 4, 5, SEALED_HEADER_LEN + 12, sealed.len() - 1] {
            let mut tampered = sealed.clone();
            tampered[idx] ^= 0x01;
            assert!(
                unseal_bytes(&store, &tampered).is_err(),
                "tampered byte at index {idx} was accepted"
            );
        }

        // Reject empty and truncated inputs.
        for truncated_len in [0, 4, 16, SEALED_HEADER_LEN + 12 + 15] {
            assert!(unseal_bytes(&store, &sealed[..truncated_len]).is_err());
        }

        // Reject unsupported version / wrong magic even with minimum length.
        let mut bad_magic = sealed.clone();
        bad_magic[0] = b'X';
        assert!(unseal_bytes(&store, &bad_magic).is_err());
        let mut bad_version = sealed.clone();
        bad_version[4] = 2;
        assert!(unseal_bytes(&store, &bad_version).is_err());

        // Missing key fails without recreating a key.
        store.delete_key().unwrap();
        assert!(!store.has_key());
        assert!(unseal_bytes(&store, &sealed).is_err());
        assert!(!store.has_key());
    }

    #[cfg(unix)]
    #[test]
    fn unix_provider_permissions_leases_and_cleanup() {
        use std::os::unix::fs::PermissionsExt;
        let directory = std::env::temp_dir().join(format!(
            "tide-unix-provider-test-{}-{}",
            std::process::id(),
            LEASE_COUNTER.fetch_add(1, Ordering::Relaxed)
        ));
        private_directory(&directory).unwrap();
        assert_eq!(
            fs::symlink_metadata(&directory)
                .unwrap()
                .permissions()
                .mode()
                & 0o777,
            0o700
        );

        let store = Arc::new(InMemoryKeyStore::new());
        let provider = Provider::with_key_store(directory.clone(), store.clone());
        assert!(!provider.is_connected());

        provider
            .import_bytes(br#"{"cookie":"__Secure-3PAPISID=unix1; PREF=1","x-goog-authuser":"1"}"#)
            .unwrap();
        assert!(provider.is_connected());
        assert!(store.has_key());

        let session_path = directory.join(SESSION_FILE_NAME);
        assert_eq!(
            fs::symlink_metadata(&session_path)
                .unwrap()
                .permissions()
                .mode()
                & 0o777,
            0o600
        );
        assert_eq!(
            fs::symlink_metadata(directory.join(".session.lock"))
                .unwrap()
                .permissions()
                .mode()
                & 0o777,
            0o600
        );
        let sealed = fs::read(&session_path).unwrap();
        assert!(!sealed.windows(5).any(|w| w == b"unix1"));

        let saved = provider.saved_connection().unwrap().unwrap();
        assert_eq!(saved.account_index, 1);
        assert!(provider.headers().unwrap()["cookie"].contains("unix1"));

        let lease = provider.cookie_lease().unwrap().unwrap();
        let lease_path = lease.path().to_owned();
        assert_eq!(
            fs::symlink_metadata(&lease_path)
                .unwrap()
                .permissions()
                .mode()
                & 0o777,
            0o600
        );
        provider
            .write_session(
                br#"{"cookie":"__Secure-3PAPISID=unix2; PREF=1","x-goog-authuser":"1"}"#,
                false,
            )
            .unwrap();
        provider.refresh_cookie_lease(&lease).unwrap();
        assert_eq!(
            fs::symlink_metadata(&lease_path)
                .unwrap()
                .permissions()
                .mode()
                & 0o777,
            0o600
        );
        assert!(fs::read_to_string(&lease_path).unwrap().contains("unix2"));
        drop(lease);
        assert!(!lease_path.exists());

        // Stale PID (including u32::MAX which must not signal -1) is reaped; current PID is kept.
        let pending = directory.join("playback-4294967295-2.pending");
        fs::write(&pending, b"fixture").unwrap();
        let stale = directory.join("playback-4294967295-1.txt");
        fs::write(&stale, b"stale").unwrap();
        let stale_copy = directory.join("playback-4294967295-1797944494921761700-28.txt");
        fs::write(&stale_copy, b"stale").unwrap();
        let active = directory.join(format!("playback-{}-999.txt", std::process::id()));
        fs::write(&active, b"active").unwrap();
        remove_stale_leases(&directory);
        assert!(!stale.exists());
        assert!(!stale_copy.exists());
        assert!(!pending.exists());
        assert!(active.exists());

        provider.disconnect().unwrap();
        assert!(!provider.is_connected());
        assert!(!session_path.exists());
        assert!(!store.has_key());
        fs::remove_dir_all(&directory).unwrap();

        // Disconnecting when storage directory is absent succeeds cleanly.
        assert!(provider.disconnect().is_ok());
    }

    #[cfg(unix)]
    #[test]
    fn unix_symlinks_are_refused() {
        let base = std::env::temp_dir().join(format!(
            "tide-unix-symlink-test-{}-{}",
            std::process::id(),
            LEASE_COUNTER.fetch_add(1, Ordering::Relaxed)
        ));
        let real_dir = base.join("real");
        private_directory(&real_dir).unwrap();
        let link_dir = base.join("link");
        std::os::unix::fs::symlink(&real_dir, &link_dir).unwrap();

        assert!(!directory_is_linked(&real_dir));
        assert!(directory_is_linked(&link_dir));
        assert!(same_directory(&real_dir, &real_dir));
        assert!(!same_directory(&real_dir, &link_dir));
        assert!(private_directory(&link_dir).is_err());

        // Provider pointing at a symlinked directory refuses operations.
        let store = Arc::new(InMemoryKeyStore::new());
        let linked_provider = Provider::with_key_store(link_dir.clone(), store.clone());
        assert!(!linked_provider.is_connected());
        assert!(linked_provider
            .import_bytes(br#"{"cookie":"__Secure-3PAPISID=fixture; PREF=1"}"#)
            .is_err());

        // Symlinked session file inside a real directory is refused.
        let real_provider = Provider::with_key_store(real_dir.clone(), store);
        let decoy = base.join("decoy.sealed");
        fs::write(&decoy, b"decoy").unwrap();
        std::os::unix::fs::symlink(&decoy, real_dir.join(SESSION_FILE_NAME)).unwrap();
        assert!(!real_provider.is_connected());
        assert!(real_provider.read_session().is_err());
        assert!(
            read_limited_private(&real_dir, &real_dir.join(SESSION_FILE_NAME), MAX_SESSION)
                .is_err()
        );
        assert!(real_provider.cookie_lease().unwrap().is_none());

        fs::remove_dir_all(&base).unwrap();
    }

    #[cfg(unix)]
    #[test]
    fn unix_session_write_lock_exclusivity_reentrancy_and_timeout() {
        let directory = std::env::temp_dir().join(format!(
            "tide-unix-lock-test-{}-{}",
            std::process::id(),
            LEASE_COUNTER.fetch_add(1, Ordering::Relaxed)
        ));
        private_directory(&directory).unwrap();
        let store = Arc::new(InMemoryKeyStore::new());
        let provider = Provider::with_key_store(directory.clone(), store);
        provider
            .import_bytes(br#"{"cookie":"__Secure-3PAPISID=old; PREF=1","x-goog-authuser":"1"}"#)
            .unwrap();

        // Same-thread reentrancy succeeds without self-deadlock.
        let guard = SessionWriteLock::acquire(&directory).unwrap();
        let nested = SessionWriteLock::acquire(&directory).unwrap();
        drop(nested);

        // Another thread cannot try_acquire while held.
        let dir_for_try = directory.clone();
        let try_failed =
            std::thread::spawn(move || SessionWriteLock::try_acquire(&dir_for_try).is_err())
                .join()
                .unwrap();
        assert!(try_failed);

        // disconnect() on another thread blocks until guard is dropped.
        let (ready_tx, ready_rx) = std::sync::mpsc::channel();
        let (done_tx, done_rx) = std::sync::mpsc::channel();
        let worker = std::thread::spawn(move || {
            ready_tx.send(()).unwrap();
            done_tx.send(provider.disconnect()).unwrap();
        });
        ready_rx.recv_timeout(Duration::from_secs(2)).unwrap();
        let blocked = done_rx.recv_timeout(Duration::from_millis(150));
        let session_retained = directory.join(SESSION_FILE_NAME).exists();
        drop(guard);
        let result = match blocked {
            Ok(result) => result,
            Err(_) => done_rx.recv_timeout(Duration::from_secs(2)).unwrap(),
        };
        worker.join().unwrap();
        result.unwrap();
        assert!(session_retained);
        assert!(!directory.join(SESSION_FILE_NAME).exists());

        // Timeout when another thread holds the lock past the ~1s acquire limit.
        let (held_tx, held_rx) = std::sync::mpsc::channel();
        let dir_holder = directory.clone();
        let holder = std::thread::spawn(move || {
            let _lock = SessionWriteLock::acquire(&dir_holder).unwrap();
            held_tx.send(()).unwrap();
            std::thread::sleep(Duration::from_millis(1300));
        });
        held_rx.recv_timeout(Duration::from_secs(2)).unwrap();
        assert!(SessionWriteLock::acquire(&directory).is_err());
        holder.join().unwrap();

        // Once released, acquire succeeds again.
        let _reacquired = SessionWriteLock::acquire(&directory).unwrap();
        drop(_reacquired);
        fs::remove_dir_all(&directory).unwrap();
    }

    #[cfg(all(unix, not(any(target_os = "macos", target_os = "linux"))))]
    #[test]
    fn unix_native_login_points_to_browser_companion() {
        let directory = std::env::temp_dir().join(format!(
            "tide-unix-native-login-test-{}-{}",
            std::process::id(),
            LEASE_COUNTER.fetch_add(1, Ordering::Relaxed)
        ));
        private_directory(&directory).unwrap();
        let provider =
            Provider::with_key_store(directory.clone(), Arc::new(InMemoryKeyStore::new()));
        assert!(!provider.owns_login_directory(&directory.join("login-1-1")));
        let error = match provider.new_login_directory() {
            Ok(_) => panic!("expected unsupported new_login_directory to fail"),
            Err(error) => error,
        };
        assert!(error.contains("browser companion"));
        fs::remove_dir_all(&directory).unwrap();
    }
    #[cfg(any(target_os = "macos", target_os = "linux"))]
    #[test]
    fn unix_login_directory_is_private_owned_and_rejects_links() {
        use std::os::unix::fs::{symlink, PermissionsExt};
        let directory = std::env::temp_dir().join(format!(
            "tide-unix-login-{}-{}",
            std::process::id(),
            LEASE_COUNTER.fetch_add(1, Ordering::Relaxed)
        ));
        private_directory(&directory).unwrap();
        let provider =
            Provider::with_key_store(directory.clone(), Arc::new(InMemoryKeyStore::new()));
        let login = provider.new_login_directory().unwrap();
        assert!(provider.owns_login_directory(login.path()));
        assert_eq!(
            fs::metadata(login.path()).unwrap().permissions().mode() & 0o777,
            0o700
        );
        let link = directory.join("login-1-1");
        symlink(login.path(), &link).unwrap();
        assert!(!provider.owns_login_directory(&link));
        fs::remove_file(link).unwrap();
        let path = login.path().to_owned();
        drop(login);
        assert!(!path.exists());
        fs::remove_dir(directory).unwrap();
    }

    #[test]
    fn parse_headers_accepts_copy_as_curl_from_safari_chrome_firefox_and_cmd() {
        let safari_curl =
            br#"curl 'https://music.youtube.com/youtubei/v1/browse?prettyPrint=false' \
-X 'POST' \
-H 'Accept: */*' \
-H 'Cookie: __Secure-3PAPISID=safari; SID=sid123' \
-H 'User-Agent: Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/605.1.15' \
-H 'X-Goog-AuthUser: 1' \
-H 'X-Goog-Visitor-Id: Cgt12345' \
-H 'X-Random-Ignored: drop-me'"#;
        let parsed = parse_headers(safari_curl).unwrap();
        assert_eq!(parsed["cookie"], "__Secure-3PAPISID=safari; SID=sid123");
        assert_eq!(parsed["x-goog-authuser"], "1");

        // Chrome's bash format escapes `!` as four hex digits.
        let escaped = br"curl 'https://music.youtube.com/' -H 'X-Goog-AuthUser: 1' -b $'__Secure-3PAPISID=x; A=a\u0021b'";
        assert_eq!(
            parse_headers(escaped).unwrap()["cookie"],
            "__Secure-3PAPISID=x; A=a!b"
        );
        for broken in [r"\u", r"\ud800"] {
            let command = format!("curl 'https://music.youtube.com/' -H 'X-Goog-AuthUser: 1' -b $'__Secure-3PAPISID=x; A={broken}'");
            assert!(parse_headers(command.as_bytes()).is_err());
        }
        assert_eq!(parsed["x-goog-visitor-id"], "Cgt12345");
        assert_eq!(
            parsed["user-agent"],
            "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/605.1.15"
        );
        assert_eq!(parsed["x-origin"], "https://music.youtube.com");
        assert_eq!(parsed["authorization"], "SAPISIDHASH");
        assert!(!parsed.contains_key("x-random-ignored"));

        let chrome_bash = br#"curl 'https://music.youtube.com/youtubei/v1/browse' \
  -H 'accept-language: en-US,en;q=0.9' \
  -b $'__Secure-3PAPISID=chrome; PREF=tz=America.Los_Angeles' \
  --header='x-goog-pageid: 1020304050' \
  -A "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) Chrome/130.0.0.0""#;
        let mut bom_chrome = b"\xEF\xBB\xBF".to_vec();
        bom_chrome.extend_from_slice(chrome_bash);
        let parsed = parse_headers(&bom_chrome).unwrap();
        assert_eq!(
            parsed["cookie"],
            "__Secure-3PAPISID=chrome; PREF=tz=America.Los_Angeles"
        );
        assert_eq!(parsed["accept-language"], "en-US,en;q=0.9");
        assert_eq!(parsed["x-goog-pageid"], "1020304050");
        assert_eq!(
            parsed["user-agent"],
            "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) Chrome/130.0.0.0"
        );

        let chrome_cmd = b"curl ^\"https://music.youtube.com/youtubei/v1/browse^\" ^\r\n  -H ^\"accept-language: en-US,en;q=0.9^\" ^\r\n  -b ^\"__Secure-3PAPISID=cmd; SID=cmdsid^\" ^\r\n  -H ^\"x-goog-authuser: 2^\"";
        let parsed = parse_headers(chrome_cmd).unwrap();
        assert_eq!(parsed["cookie"], "__Secure-3PAPISID=cmd; SID=cmdsid");
        assert_eq!(parsed["x-goog-authuser"], "2");
        assert_eq!(parsed["accept-language"], "en-US,en;q=0.9");

        // Rejects malformed / incomplete / injected cURL inputs.
        assert!(parse_headers(
            b"curl 'https://music.youtube.com' -H 'Cookie: __Secure-3PAPISID=open"
        )
        .is_err());
        assert!(parse_headers(b"curl 'https://music.youtube.com' -b cookies.txt").is_err());
        assert!(parse_headers(
            b"curl 'https://music.youtube.com' -H $'Cookie: __Secure-3PAPISID=a; x=1\\nEvil: 1'"
        )
        .is_err());
    }

    #[cfg(unix)]
    #[test]
    fn import_session_file_verified_rejects_bad_files_without_clobbering_session() {
        let directory = std::env::temp_dir().join(format!(
            "tide-verified-file-import-{}-{}",
            std::process::id(),
            LEASE_COUNTER.fetch_add(1, Ordering::Relaxed)
        ));
        private_directory(&directory).unwrap();
        let provider =
            Provider::with_key_store(directory.clone(), Arc::new(InMemoryKeyStore::new()));
        provider
            .import_bytes(br#"{"cookie":"__Secure-3PAPISID=old; SID=old","x-goog-authuser":"0"}"#)
            .unwrap();
        let original = fs::read(directory.join(SESSION_FILE_NAME)).unwrap();

        // Missing file -> StorageError
        assert_eq!(
            provider.import_session_file_verified(
                &directory.join("missing.txt"),
                Arc::new(AtomicBool::new(false)),
            ),
            Err(SessionImportError::StorageError)
        );
        // Cancelled before read -> Cancelled
        assert_eq!(
            provider.import_session_file_verified(
                &directory.join("missing.txt"),
                Arc::new(AtomicBool::new(true)),
            ),
            Err(SessionImportError::Cancelled)
        );
        // Invalid contents -> InvalidHeaders
        let bad_file = directory.join("bad.txt");
        fs::write(
            &bad_file,
            b"curl 'https://music.youtube.com' -H 'Accept: */*'",
        )
        .unwrap();
        assert_eq!(
            provider.import_session_file_verified(&bad_file, Arc::new(AtomicBool::new(false))),
            Err(SessionImportError::InvalidHeaders)
        );
        // Oversized file -> InvalidHeaders
        let big_file = directory.join("big.txt");
        fs::write(&big_file, vec![b'a'; MAX_SESSION + 1]).unwrap();
        assert_eq!(
            provider.import_session_file_verified(&big_file, Arc::new(AtomicBool::new(false))),
            Err(SessionImportError::InvalidHeaders)
        );
        assert_eq!(
            fs::read(directory.join(SESSION_FILE_NAME)).unwrap(),
            original
        );
        fs::remove_dir_all(&directory).unwrap();
    }
}
