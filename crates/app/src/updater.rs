//! Published stable releases only. No Google sessions or browser state enter this module.
#[cfg(target_os = "linux")]
#[path = "updater/appimage.rs"]
mod handoff;
#[cfg(not(target_os = "linux"))]
mod handoff;
#[cfg(target_os = "macos")]
mod mac_install;
mod publisher;

/// Linux: whether this AppImage can replace itself in place.
#[cfg(target_os = "linux")]
fn appimage_replaceable() -> bool {
    handoff::replaceable_appimage().is_some()
}
#[cfg(not(target_os = "linux"))]
fn appimage_replaceable() -> bool {
    false
}

/// The Debian package and the files that show dpkg installed this copy.
#[cfg(any(test, target_os = "linux"))]
const LINUX_DEB: &str = "Tide-amd64.deb";
#[cfg(any(test, target_os = "linux"))]
const DEB_PLAYER: &str = "/usr/bin/tide-music";
#[cfg(target_os = "linux")]
const DEB_RECORD: &str = "/var/lib/dpkg/info/tide-music.list";

/// Whether the system package manager owns this copy. Tide then never
/// replaces its own files; the user installs the newer package instead.
#[cfg(any(test, target_os = "linux"))]
fn deb_owned(executable: Option<&Path>, record: &Path) -> bool {
    executable == Some(Path::new(DEB_PLAYER)) && record.is_file()
}
#[cfg(target_os = "linux")]
fn deb_installed() -> bool {
    deb_owned(
        std::env::current_exe().ok().as_deref(),
        Path::new(DEB_RECORD),
    )
}
#[cfg(not(target_os = "linux"))]
fn deb_installed() -> bool {
    false
}

/// Copies updated by downloading a package in the browser: the Mac disk
/// image and the Debian package.
fn updates_in_browser() -> bool {
    cfg!(target_os = "macos") || deb_installed()
}

use semver::Version;
use sha2::{Digest, Sha256};
use slint::ComponentHandle;
#[cfg(all(test, windows))]
use std::time::Instant;
use std::{
    cell::RefCell,
    fs::{self, File, OpenOptions},
    io::{Read, Write},
    path::{Path, PathBuf},
    rc::Rc,
    sync::{
        atomic::{AtomicBool, AtomicU32, Ordering},
        mpsc, Arc,
    },
    time::{Duration, SystemTime, UNIX_EPOCH},
};

/// The AppImage carries its own mpv and yt-dlp, and the Mac disk image also
/// Python, so both are larger than setup.
const MAX_INSTALLER: u64 = if cfg!(target_os = "macos") {
    512 * 1024 * 1024
} else if cfg!(target_os = "linux") {
    192 * 1024 * 1024
} else {
    96 * 1024 * 1024
};
/// The signed package this build installs: setup on Windows, the AppImage
/// itself on Linux. macOS reads the Windows manifest only for its version.
pub(super) const PACKAGE: &str = if cfg!(target_os = "linux") {
    "Tide-x86_64.AppImage"
} else {
    "TideSetup.exe"
};
/// Name of the verified package inside the private update cache.
const STAGED: &str = if cfg!(target_os = "macos") {
    "Tide.dmg"
} else if cfg!(target_os = "linux") {
    "Tide.AppImage"
} else {
    "TideSetup.exe"
};
const CACHE_MARKER: &str = "Tide updater cache v1\n";

#[derive(Clone, Debug)]
pub(super) struct Release {
    version: Version,
    url: String,
    digest: String,
    size: u64,
    authorization: Option<publisher::Authorization>,
}
/// The newest release's signed manifest. GitHub serves release downloads
/// without the API's 60-requests-an-hour limit per network, and the manifest
/// already names the version, installer size and SHA-256, all covered by the
/// publisher signature. No GitHub API call is made.
const LATEST_MANIFEST: &str = if cfg!(target_os = "linux") {
    "https://github.com/yotam1001/tide-music/releases/latest/download/TideUpdate-linux.json"
} else {
    "https://github.com/yotam1001/tide-music/releases/latest/download/TideUpdate.json"
};

/// A stable version newer than `current`, or None. Rejects malformed text.
fn offered_version(text: &str, current: &str) -> Result<Option<Version>, String> {
    let version = Version::parse(text).map_err(|_| "Invalid release version")?;
    if !version.build.is_empty() || version.to_string() != text {
        return Err("Invalid stable release version".into());
    }
    if !version.pre.is_empty() {
        return Ok(None);
    }
    let current = Version::parse(current).map_err(|_| "Invalid installed version")?;
    Ok((version > current).then_some(version))
}

/// The installer download for a signed identity: a fixed URL, a bounded size
/// and a well-formed SHA-256.
fn release_for(version: Version, digest: &str, size: u64) -> Result<Release, String> {
    if !(1..=MAX_INSTALLER).contains(&size) {
        return Err("Invalid installer size".into());
    }
    if digest.len() != 64 || !digest.bytes().all(|b| b.is_ascii_hexdigit()) {
        return Err("This release has no verified installer checksum".into());
    }
    Ok(Release {
        url: format!(
            "https://github.com/yotam1001/tide-music/releases/download/v{version}/{PACKAGE}"
        ),
        version,
        digest: digest.to_lowercase(),
        size,
        authorization: None,
    })
}

#[cfg(all(target_os = "macos", target_arch = "aarch64"))]
const MAC_DMG: &str = "Tide.dmg";
#[cfg(all(target_os = "macos", target_arch = "x86_64"))]
const MAC_DMG: &str = "Tide-Intel.dmg";

fn release_notes_url(version: Option<&Version>) -> String {
    match version {
        Some(version) => format!("https://github.com/yotam1001/tide-music/releases/tag/v{version}"),
        None => "https://github.com/yotam1001/tide-music/releases/latest".into(),
    }
}

#[cfg(any(test, target_os = "macos", target_os = "linux"))]
fn package_download_url(version: &Version, filename: &str) -> String {
    format!("https://github.com/yotam1001/tide-music/releases/download/v{version}/{filename}")
}

/// The disk image for this Mac at the signed release version: its exact
/// GitHub URL, the SHA-256 published beside it and its size. Ok(None) when the
/// release has no image for this architecture yet.
#[cfg(target_os = "macos")]
fn mac_image_identity(version: &Version) -> Result<Option<(String, String, u64)>, String> {
    const FAILED: &str = "Could not check for the Mac disk image. Try again later.";
    let client = agent(15);
    let url = package_download_url(version, MAC_DMG);
    // Follow release redirects to GitHub's asset hosts only.
    let follow =
        |start: &str, head: bool| -> Result<Option<ureq::http::Response<ureq::Body>>, String> {
            let mut url = start.to_owned();
            for _ in 0..4 {
                if !allowed_download(&url) {
                    return Err(FAILED.into());
                }
                let request = if head {
                    client.head(&url)
                } else {
                    client.get(&url)
                };
                let response = request
                    .header("User-Agent", "Tide-Updater")
                    .call()
                    .map_err(|_| FAILED)?;
                match response.status().as_u16() {
                    200 => return Ok(Some(response)),
                    404 => return Ok(None),
                    301 | 302 | 303 | 307 | 308 => {
                        url = response
                            .headers()
                            .get("location")
                            .and_then(|header| header.to_str().ok())
                            .ok_or(FAILED)?
                            .to_owned();
                    }
                    _ => return Err(FAILED.into()),
                }
            }
            Err(FAILED.into())
        };
    let Some(image) = follow(&url, true)? else {
        return Ok(None);
    };
    let size = image
        .headers()
        .get("content-length")
        .and_then(|header| header.to_str().ok())
        .and_then(|text| text.parse::<u64>().ok())
        .ok_or(FAILED)?;
    let Some(mut sums) = follow(&format!("{url}.sha256"), false)? else {
        return Ok(None);
    };
    let mut text = String::new();
    sums.body_mut()
        .as_reader()
        .take(512)
        .read_to_string(&mut text)
        .map_err(|_| FAILED)?;
    let digest = mac_image_digest(&text, MAC_DMG).ok_or(FAILED)?;
    Ok(Some((url, digest, size)))
}

/// `<sha256>  <filename>` as written by shasum, for exactly `filename`.
#[cfg(any(test, target_os = "macos"))]
fn mac_image_digest(text: &str, filename: &str) -> Option<String> {
    let mut lines = text.lines().filter(|line| !line.trim().is_empty());
    let line = lines.next()?;
    if lines.next().is_some() {
        return None;
    }
    let (digest, name) = line.split_once(char::is_whitespace)?;
    let name = name.trim_start().trim_start_matches('*');
    (digest.len() == 64 && digest.bytes().all(|b| b.is_ascii_hexdigit()) && name == filename)
        .then(|| digest.to_lowercase())
}

fn agent(timeout: u64) -> ureq::Agent {
    ureq::Agent::config_builder()
        .https_only(true)
        .max_redirects(0)
        .http_status_as_error(false)
        .timeout_global(Some(Duration::from_secs(timeout)))
        .max_idle_connections(0)
        .max_response_header_size(16 * 1024)
        .build()
        .into()
}

pub(super) fn check() -> Result<Option<Release>, String> {
    let Some(manifest) = fetch_signed(LATEST_MANIFEST)? else {
        return Ok(None);
    };
    let (text, digest, size) = publisher::claimed_identity(&manifest)?;
    let Some(version) = offered_version(&text, env!("CARGO_PKG_VERSION"))? else {
        return Ok(None);
    };
    let mut release = release_for(version, &digest, size)?;
    // The signature covers exactly these claims; nothing is trusted before.
    release.authorization = Some(publisher::authenticate(
        &manifest,
        &text,
        &release.digest,
        release.size,
        unix_time()?,
    )?);
    #[cfg(target_os = "macos")]
    {
        // The signature names the version; the Mac image is the one published
        // under that exact version, checked against its release checksum.
        let Some((url, digest, size)) = mac_image_identity(&release.version)? else {
            return Ok(None);
        };
        if !(1..=MAX_INSTALLER).contains(&size) {
            return Err("Invalid Mac disk image size".into());
        }
        release.url = url;
        release.digest = digest;
        release.size = size;
    }
    Ok(Some(release))
}

fn unix_time() -> Result<u64, String> {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|time| time.as_secs())
        .map_err(|_| "Check your system date and time before updating".into())
}
fn require_authorization(release: &Release) -> Result<(), String> {
    if release
        .authorization
        .as_ref()
        .is_some_and(|auth| unix_time().is_ok_and(|now| auth.valid(now)))
    {
        Ok(())
    } else {
        Err("A valid publisher signature is required. Check for updates again.".into())
    }
}

/// Offline release audit: no window, account, network, install or execution.
pub(super) fn verify_files(manifest: &Path, installer: &Path) -> Result<(), String> {
    plain(manifest)?;
    plain(installer)?;
    let mut envelope = Vec::new();
    File::open(manifest)
        .map_err(|_| "Could not open signed manifest")?
        .take(publisher::MAX_MANIFEST as u64 + 1)
        .read_to_end(&mut envelope)
        .map_err(|_| "Could not read signed manifest")?;
    let mut file = File::open(installer).map_err(|_| "Could not open installer")?;
    let mut sha = Sha256::new();
    let mut count = 0u64;
    let mut buffer = [0u8; 16 * 1024];
    loop {
        let size = file
            .read(&mut buffer)
            .map_err(|_| "Could not hash installer")?;
        if size == 0 {
            break;
        }
        count = count.saturating_add(size as u64);
        if count > MAX_INSTALLER {
            return Err("Installer too large".into());
        }
        sha.update(&buffer[..size]);
    }
    publisher::authenticate(
        &envelope,
        env!("CARGO_PKG_VERSION"),
        &format!("{:x}", sha.finalize()),
        count,
        unix_time()?,
    )?;
    println!("PASS publisher signature and exact installer identity; nothing executed");
    Ok(())
}
/// Download a signed manifest, following GitHub's release redirects only to
/// release hosts. Ok(None) when no release has one yet.
fn fetch_signed(start: &str) -> Result<Option<Vec<u8>>, String> {
    let client = agent(10);
    let mut url = start.to_owned();
    for _ in 0..4 {
        if !allowed_download(&url) {
            return Err("Unexpected signed manifest destination".into());
        }
        let mut response = client
            .get(&url)
            .header("User-Agent", "Tide-Updater")
            .call()
            .map_err(|_| "Could not reach GitHub. Try again later.")?;
        if response.status().as_u16() == 404 {
            return Ok(None);
        }
        if matches!(response.status().as_u16(), 403 | 429) {
            return Err("GitHub is busy right now. Try again in a few minutes.".into());
        }
        if response.status().as_u16() == 200 {
            let mut bytes = Vec::new();
            response
                .body_mut()
                .as_reader()
                .take(publisher::MAX_MANIFEST as u64 + 1)
                .read_to_end(&mut bytes)
                .map_err(|_| "Could not read publisher signature")?;
            if bytes.len() > publisher::MAX_MANIFEST {
                return Err("Signed manifest is too large".into());
            }
            return Ok(Some(bytes));
        }
        if !matches!(response.status().as_u16(), 301 | 302 | 303 | 307 | 308) {
            return Err(
                "This release has no valid publisher signature. Nothing was installed.".into(),
            );
        }
        url = response
            .headers()
            .get("location")
            .and_then(|header| header.to_str().ok())
            .ok_or("Invalid signed manifest redirect")?
            .to_owned();
    }
    Err("Too many signed manifest redirects".into())
}

fn allowed_download(url: &str) -> bool {
    url::Url::parse(url).is_ok_and(|u| {
        u.scheme() == "https"
            && u.username().is_empty()
            && u.password().is_none()
            && u.port().is_none()
            && u.fragment().is_none()
            && matches!(
                u.host_str(),
                Some(
                    "github.com"
                        | "release-assets.githubusercontent.com"
                        | "objects.githubusercontent.com"
                )
            )
    })
}

fn plain(path: &Path) -> Result<(), String> {
    for part in path.ancestors() {
        match fs::symlink_metadata(part) {
            Ok(metadata) => {
                #[cfg(windows)]
                let linked = {
                    use std::os::windows::fs::MetadataExt;
                    metadata.file_attributes() & 0x400 != 0
                };
                #[cfg(not(windows))]
                let linked = metadata.file_type().is_symlink();
                if linked {
                    return Err("Updates cannot use a linked folder or file".into());
                }
            }
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => {}
            Err(_) => return Err("Could not inspect the update folder".into()),
        }
    }
    Ok(())
}

fn cache_directory(base: &Path) -> Result<PathBuf, String> {
    let directory = base.join("TideMusic/updates");
    if !directory.is_absolute() {
        return Err("No local update folder is available".into());
    }
    plain(&directory)?;
    fs::create_dir_all(&directory).map_err(|_| "Could not create the update folder")?;
    let marker = directory.join(".tide-updater");
    plain(&marker)?;
    if !marker.exists() {
        if fs::read_dir(&directory)
            .map_err(|_| "Could not inspect the update folder")?
            .next()
            .is_some()
        {
            return Err("The update folder contains unrecognized files".into());
        }
        OpenOptions::new()
            .write(true)
            .create_new(true)
            .open(&marker)
            .and_then(|mut f| f.write_all(CACHE_MARKER.as_bytes()))
            .map_err(|_| "Could not mark the update folder")?;
    }
    let mut content = String::new();
    File::open(marker)
        .and_then(|f| f.take(64).read_to_string(&mut content))
        .map_err(|_| "Could not read the update folder marker")?;
    if content != CACHE_MARKER {
        return Err("The update folder is not owned by Tide".into());
    }
    Ok(directory)
}

const CANCELED: &str = "Update download canceled";
#[derive(Default)]
struct Transfer {
    canceled: AtomicBool,
    percent: AtomicU32,
}
impl Transfer {
    fn check(&self) -> Result<(), String> {
        if self.canceled.load(Ordering::Relaxed) {
            Err(CANCELED.into())
        } else {
            Ok(())
        }
    }
}
fn copy_verified(
    input: &mut impl Read,
    output: &mut impl Write,
    release: &Release,
) -> Result<(), String> {
    copy_verified_controlled(input, output, release, None)
}
fn copy_verified_controlled(
    input: &mut impl Read,
    output: &mut impl Write,
    release: &Release,
    transfer: Option<&Transfer>,
) -> Result<(), String> {
    let mut sha = Sha256::new();
    let mut size = 0u64;
    let mut buffer = [0; 64 * 1024];
    loop {
        if let Some(transfer) = transfer {
            transfer.check()?;
        }
        let count = input
            .read(&mut buffer)
            .map_err(|_| "The installer download was interrupted")?;
        if count == 0 {
            break;
        }
        size += count as u64;
        if size > release.size || size > MAX_INSTALLER {
            return Err("The installer is larger than expected".into());
        }
        sha.update(&buffer[..count]);
        output
            .write_all(&buffer[..count])
            .map_err(|_| "Could not save the installer. Check free disk space.")?;
        if let Some(transfer) = transfer {
            transfer.percent.store(
                (size.saturating_mul(100) / release.size.max(1)).min(99) as u32,
                Ordering::Relaxed,
            );
        }
    }
    if let Some(transfer) = transfer {
        transfer.check()?;
    }
    if size != release.size || format!("{:x}", sha.finalize()) != release.digest {
        return Err("Installer verification failed. Nothing was installed; try again.".into());
    }
    Ok(())
}

struct PartialDownload(PathBuf);
impl Drop for PartialDownload {
    fn drop(&mut self) {
        let _ = fs::remove_file(&self.0);
    }
}

fn download(release: &Release, base: &Path, transfer: &Transfer) -> Result<PathBuf, String> {
    require_authorization(release)?;
    // The whole transfer must finish within this time. The Mac disk image is
    // about nine times the Windows installer, so allow a slow connection.
    let agent = agent(if cfg!(target_os = "macos") {
        45 * 60
    } else {
        180
    });
    let mut url = release.url.clone();
    let mut response = None;
    for _ in 0..4 {
        transfer.check()?;
        if !allowed_download(&url) {
            return Err("Unexpected installer download destination".into());
        }
        let candidate = agent
            .get(&url)
            .header("User-Agent", "Tide-Updater")
            .call()
            .map_err(|_| "Could not download the installer. Check your connection.")?;
        if candidate.status().as_u16() == 200 {
            response = Some(candidate);
            break;
        }
        if !matches!(candidate.status().as_u16(), 301 | 302 | 303 | 307 | 308) {
            return Err("The installer download is unavailable".into());
        }
        url = candidate
            .headers()
            .get("location")
            .and_then(|h| h.to_str().ok())
            .ok_or("Invalid download redirect")?
            .to_owned();
    }
    let mut response = response.ok_or("Too many installer download redirects")?;
    stage_installer_controlled(
        release,
        base,
        &mut response.body_mut().as_reader(),
        transfer,
    )
}

#[cfg(all(test, windows))]
fn stage_installer(
    release: &Release,
    base: &Path,
    reader: &mut impl Read,
) -> Result<PathBuf, String> {
    stage_installer_controlled(release, base, reader, &Transfer::default())
}
fn stage_installer_controlled(
    release: &Release,
    base: &Path,
    reader: &mut impl Read,
    transfer: &Transfer,
) -> Result<PathBuf, String> {
    transfer.check()?;
    let directory = cache_directory(base)?;
    let partial = directory.join(format!("{STAGED}.part"));
    let destination = directory.join(STAGED);
    let lock = directory.join(".update-lock");
    for path in [&partial, &destination, &lock] {
        plain(path)?;
    }
    let mut options = OpenOptions::new();
    options.read(true).write(true).create(true).truncate(false);
    #[cfg(windows)]
    {
        use std::os::windows::fs::OpenOptionsExt;
        options.share_mode(0);
    }
    let _lock = options
        .open(lock)
        .map_err(|_| "Another Tide update is already using the download folder")?;
    // Only two fixed files in an owned cache: current installer + partial, each <=96 MiB.
    let mut output =
        File::create(&partial).map_err(|_| "Could not create the installer download")?;
    let cleanup = PartialDownload(partial.clone());
    copy_verified_controlled(reader, &mut output, release, Some(transfer))?;
    output
        .sync_all()
        .map_err(|_| "Could not finish saving the installer")?;
    drop(output);
    transfer.check()?;
    fs::rename(&partial, &destination)
        .map_err(|_| "Close the previous Tide installer and retry")?;
    drop(cleanup);
    Ok(destination)
}

#[cfg_attr(target_os = "macos", allow(dead_code))]
fn installed_player(base: &Path, executable: &Path) -> bool {
    let root = base.join("Programs/Tide");
    let record_path = root.join(".tide-install.json");
    if plain(&record_path).is_err() || plain(executable).is_err() {
        return false;
    }
    let Ok(file) = File::open(record_path) else {
        return false;
    };
    let mut bytes = Vec::new();
    if file.take(64 * 1024 + 1).read_to_end(&mut bytes).is_err() || bytes.len() > 64 * 1024 {
        return false;
    }
    let Ok(record) = serde_json::from_slice::<serde_json::Value>(&bytes) else {
        return false;
    };
    let Some(release) = record["Release"].as_str() else {
        return false;
    };
    record["Product"] == "org.tidemusic.windows.preview"
        && release.len() == 32
        && release.bytes().all(|b| b.is_ascii_hexdigit())
        && {
            let expected = root.join("releases").join(release).join("tide-music.exe");
            plain(&expected).is_ok()
                && (executable == expected
                    || fs::canonicalize(executable)
                        .ok()
                        .zip(fs::canonicalize(&expected).ok())
                        .is_some_and(|(actual, registered)| actual == registered))
        }
}

fn verified_installer(path: &Path, release: &Release) -> Result<File, String> {
    require_authorization(release)?;
    plain(path)?;
    let mut options = OpenOptions::new();
    options.read(true);
    #[cfg(windows)]
    {
        use std::os::windows::fs::OpenOptionsExt;
        // Deny writes/deletion while hashing and starting the Windows image.
        options.share_mode(1);
    }
    let mut file = options
        .open(path)
        .map_err(|_| "Could not open the verified installer")?;
    copy_verified(&mut file, &mut std::io::sink(), release)?;
    Ok(file)
}
#[derive(Debug)]
struct LaunchFailure {
    message: String,
    keep_ready: bool,
}
fn launch(path: &Path, release: &Release) -> Result<handoff::Pending, LaunchFailure> {
    let _guard = verified_installer(path, release).map_err(|message| LaunchFailure {
        message,
        keep_ready: false,
    })?;
    handoff::Pending::start(path, &release.version.to_string()).map_err(|message| LaunchFailure {
        message,
        keep_ready: true,
    })
}
fn cached_installer(release: &Release, base: &Path) -> Option<PathBuf> {
    require_authorization(release).ok()?;
    let path = cache_directory(base).ok()?.join(STAGED);
    verified_installer(&path, release).ok()?;
    Some(path)
}

/// Whether a finished check showed this copy is the newest stable release.
/// A failed check says nothing either way, so it does not count as current.
fn up_to_date<R>(checked: &Result<(Option<R>, Option<PathBuf>), String>) -> bool {
    matches!(checked, Ok((None, _)))
}
enum Completion {
    Checked(Result<(Option<Release>, Option<PathBuf>), String>),
    Downloaded(Result<PathBuf, String>),
}
// A single operation owns its channel or process and cancellation state.
// Available/ready artifacts survive operation failures so Retry stays usable.
#[derive(Default)]
enum Task {
    #[default]
    Idle,
    Checking(mpsc::Receiver<Completion>),
    Downloading {
        receiver: mpsc::Receiver<Completion>,
        transfer: Arc<Transfer>,
    },
    Preparing(handoff::Pending),
}

impl Task {
    fn busy(&self) -> bool {
        !matches!(self, Self::Idle)
    }
}

pub(super) struct Updater {
    timer: slint::Timer,
    available: Option<Release>,
    base: Option<PathBuf>,
    executable: Option<PathBuf>,
    ready: Option<PathBuf>,
    task: Task,
}
impl Updater {
    #[cfg(target_os = "macos")]
    fn installable(&self) -> bool {
        self.executable
            .as_deref()
            .and_then(mac_install::current_bundle)
            .is_some()
    }
    #[cfg(not(target_os = "macos"))]
    fn installable(&self) -> bool {
        if cfg!(target_os = "linux") {
            return appimage_replaceable();
        }
        cfg!(windows)
            && self
                .base
                .as_deref()
                .zip(self.executable.as_deref())
                .is_some_and(|(base, executable)| installed_player(base, executable))
    }
    fn refresh_installability(&self, ui: &super::AppWindow) {
        ui.set_update_installable(self.installable());
    }

    fn restart_failed(&mut self, ui: &super::AppWindow, error: LaunchFailure) {
        if !error.keep_ready {
            self.ready = None;
        }
        ui.set_update_busy(false);
        ui.set_update_phase(if self.ready.is_some() { 2 } else { 0 });
        ui.set_update_status(error.message.into());
    }
    fn start(owner: &Rc<RefCell<Self>>, ui: &super::AppWindow, install: bool) {
        let mut state = owner.borrow_mut();
        state.refresh_installability(ui);
        if state.task.busy() {
            return;
        }
        let (sender, receiver) = mpsc::channel();
        let candidate = state.available.clone();
        let base = state.base.clone();
        let transfer = Arc::new(Transfer::default());
        let task_transfer = transfer.clone();
        if install && (candidate.is_none() || base.is_none()) {
            return;
        }
        let task = std::thread::Builder::new()
            .name("tide-update".into())
            .spawn(move || {
                let completion = if install {
                    let candidate = candidate.unwrap();
                    let downloaded = download(&candidate, &base.unwrap(), &task_transfer);
                    // Mac: unpack and check the new Tide.app now, so Restart
                    // only swaps bundles.
                    #[cfg(target_os = "macos")]
                    let downloaded = downloaded.and_then(|image| {
                        task_transfer.check()?;
                        mac_install::stage(&image, &candidate.version.to_string())
                    });
                    Completion::Downloaded(downloaded)
                } else {
                    Completion::Checked(check().map(|candidate| {
                        let cached = if cfg!(any(windows, target_os = "linux")) {
                            candidate
                                .as_ref()
                                .zip(base.as_ref())
                                .and_then(|(release, base)| cached_installer(release, base))
                        } else {
                            None
                        };
                        (candidate, cached)
                    }))
                };
                let _ = sender.send(completion);
            });
        if task.is_err() {
            ui.set_update_status("Could not start the update check".into());
            return;
        }
        state.task = if install {
            Task::Downloading { receiver, transfer }
        } else {
            Task::Checking(receiver)
        };
        if install {
            state.ready = None;
            ui.set_update_phase(1);
            ui.set_update_progress(0.0);
        }
        ui.set_update_busy(true);
        ui.set_update_status(
            if install {
                "Tide checks the download before it installs."
            } else {
                "Checking GitHub for updates…"
            }
            .into(),
        );
        let weak = ui.as_weak();
        let owner = Rc::downgrade(owner);
        state.timer.start(
            slint::TimerMode::Repeated,
            Duration::from_millis(200),
            move || {
                if let (Some(owner), Some(ui)) = (owner.upgrade(), weak.upgrade()) {
                    owner.borrow_mut().poll(&ui);
                }
            },
        );
    }
    fn poll(&mut self, ui: &super::AppWindow) {
        let task = std::mem::take(&mut self.task);
        let (receiver, transfer) = match task {
            Task::Idle => {
                self.timer.stop();
                return;
            }
            Task::Preparing(mut pending) => {
                if let Some(result) = pending.poll() {
                    self.timer.stop();
                    ui.set_update_busy(false);
                    ui.set_update_phase(2);
                    match result {
                        Ok(()) => {
                            ui.set_update_status(
                                if cfg!(target_os = "linux") {
                                    "Update installed. Restarting Tide…"
                                } else {
                                    "Setup is ready. Restarting Tide…"
                                }
                                .into(),
                            );
                            let _ = slint::quit_event_loop();
                        }
                        Err(message) => self.restart_failed(
                            ui,
                            LaunchFailure {
                                message,
                                keep_ready: true,
                            },
                        ),
                    }
                } else {
                    self.task = Task::Preparing(pending);
                }
                return;
            }
            Task::Checking(receiver) => (receiver, None),
            Task::Downloading { receiver, transfer } => {
                ui.set_update_progress(transfer.percent.load(Ordering::Relaxed) as f32);
                (receiver, Some(transfer))
            }
        };
        let result = match receiver.try_recv() {
            Ok(result) => result,
            Err(mpsc::TryRecvError::Empty) => {
                self.task = match transfer {
                    Some(transfer) => Task::Downloading { receiver, transfer },
                    None => Task::Checking(receiver),
                };
                return;
            }
            Err(mpsc::TryRecvError::Disconnected) => {
                Completion::Checked(Err("The update task stopped. Try again later.".into()))
            }
        };
        self.timer.stop();
        ui.set_update_busy(false);
        let canceled = transfer.is_some_and(|t| t.canceled.load(Ordering::Relaxed));
        if canceled {
            self.ready = None;
            ui.set_update_phase(0);
            ui.set_update_progress(0.0);
            ui.set_update_status("Download canceled. Music keeps playing.".into());
            return;
        }
        if let Completion::Checked(checked) = &result {
            ui.set_update_current(up_to_date(checked));
        }
        match result {
            Completion::Checked(Ok((candidate, cached))) => {
                self.refresh_installability(ui);
                self.ready = cached;
                ui.set_update_phase(if self.ready.is_some() { 2 } else { 0 });
                ui.set_update_progress(if self.ready.is_some() { 100.0 } else { 0.0 });
                // The title and version line already name the release; say what it costs.
                let status = candidate
                    .as_ref()
                    .map(|r| format!("About {} MB to download", r.size.div_ceil(1024 * 1024)))
                    .unwrap_or_else(|| "No newer stable release is available".into());
                self.available = candidate;
                ui.set_update_available(self.available.is_some());
                ui.set_update_version(
                    self.available
                        .as_ref()
                        .map(|r| r.version.to_string())
                        .unwrap_or_default()
                        .into(),
                );
                ui.set_update_status(status.into());
            }
            Completion::Checked(Err(error)) | Completion::Downloaded(Err(error)) => {
                ui.set_update_phase(if self.ready.is_some() { 2 } else { 0 });
                ui.set_update_status(error.into())
            }
            Completion::Downloaded(Ok(path)) => {
                self.ready = Some(path);
                ui.set_update_phase(2);
                ui.set_update_progress(100.0);
                ui.set_update_status("Update verified and ready. Restart when convenient.".into());
            }
        }
    }
}

pub(super) fn wire(ui: &super::AppWindow, enabled: bool) -> Rc<RefCell<Updater>> {
    ui.set_app_version(env!("CARGO_PKG_VERSION").into());
    #[cfg(windows)]
    let base = std::env::var_os("LOCALAPPDATA")
        .map(PathBuf::from)
        .filter(|p| p.is_absolute());
    #[cfg(not(any(windows, target_os = "macos")))]
    let base = std::env::var_os("XDG_CACHE_HOME")
        .map(PathBuf::from)
        .filter(|p| p.is_absolute())
        .or_else(|| {
            std::env::var_os("HOME")
                .map(PathBuf::from)
                .filter(|p| p.is_absolute())
                .map(|home| home.join(".cache"))
        });
    #[cfg(target_os = "macos")]
    let base = std::env::var_os("HOME")
        .map(PathBuf::from)
        .filter(|p| p.is_absolute())
        .map(|home| home.join("Library/Caches/TideMusic"));
    let executable = std::env::current_exe().ok();
    #[cfg(target_os = "macos")]
    let installable = executable
        .as_deref()
        .and_then(mac_install::current_bundle)
        .is_some();
    #[cfg(not(target_os = "macos"))]
    let installable = if cfg!(target_os = "linux") {
        appimage_replaceable()
    } else {
        cfg!(windows)
            && base
                .as_deref()
                .zip(executable.as_deref())
                .is_some_and(|(base, exe)| installed_player(base, exe))
    };
    ui.set_update_installable(installable);
    ui.set_update_in_browser(updates_in_browser());
    let owner = Rc::new(RefCell::new(Updater {
        timer: slint::Timer::default(),
        available: None,
        base,
        executable,
        ready: None,
        task: Task::Idle,
    }));
    let state = owner.clone();
    let weak = ui.as_weak();
    // "What's new": the public release page for the offered version. Opened
    // only on click; nothing is fetched in the background.
    ui.on_open_update_notes(move || {
        let url = release_notes_url(state.borrow().available.as_ref().map(|r| &r.version));
        if let Err(error) = crate::platform::open_web_page(&url) {
            if let Some(ui) = weak.upgrade() {
                ui.set_update_status(error.into());
            }
        }
    });
    let state = owner.clone();
    let weak = ui.as_weak();
    ui.on_check_updates(move || {
        if let Some(ui) = weak.upgrade() {
            Updater::start(&state, &ui, false);
        }
    });
    let state = owner.clone();
    let weak = ui.as_weak();
    ui.on_install_update(move || {
        if let Some(ui) = weak.upgrade() {
            let mut updater = state.borrow_mut();
            updater.refresh_installability(&ui);
            if updater.task.busy() {
                return;
            }
            if !ui.get_update_installable() {
                // macOS: hand the disk image for this build's architecture to
                // the browser; dragging Tide into Applications replaces this copy.
                #[cfg(target_os = "macos")]
                {
                    let Some(release) = updater.available.as_ref() else {
                        return;
                    };
                    let url = package_download_url(&release.version, MAC_DMG);
                    let status = match crate::platform::open_web_page(&url) {
                        Ok(()) => "Downloading the Mac disk image in your browser. Quit Tide, then open it and drag Tide to Applications.".into(),
                        Err(_) => format!("Could not open your browser. Download {MAC_DMG} from the Tide {} release on GitHub.", release.version),
                    };
                    ui.set_update_status(status.into());
                    return;
                }
                #[cfg(target_os = "linux")]
                {
                    if deb_installed() {
                        let Some(release) = updater.available.as_ref() else {
                            return;
                        };
                        let url = package_download_url(&release.version, LINUX_DEB);
                        let status = match crate::platform::open_web_page(&url) {
                            Ok(()) => format!("Downloading {LINUX_DEB} in your browser. Open it to install the update, then restart Tide."),
                            Err(_) => format!("Could not open your browser. Download {LINUX_DEB} from the Tide {} release on GitHub.", release.version),
                        };
                        ui.set_update_status(status.into());
                        return;
                    }
                    ui.set_update_status("Automatic update works for the Tide AppImage in a folder you can write to. Download Tide-x86_64.AppImage from the latest release.".into());
                    return;
                }
                #[cfg(not(any(target_os = "macos", target_os = "linux")))]
                {
                    ui.set_update_status("Automatic update is unavailable for this copy. Install TideSetup.exe from the latest release.".into());
                    return;
                }
            }
            if let Some(path) = updater.ready.clone() {
                let Some(release) = updater.available.as_ref() else {
                    return;
                };
                #[cfg(target_os = "macos")]
                {
                    let bundle = updater
                        .executable
                        .as_deref()
                        .and_then(mac_install::current_bundle);
                    let result = bundle.ok_or_else(|| "This copy of Tide cannot be replaced in place. Move it to Applications and retry.".to_string())
                        .and_then(|bundle| mac_install::apply(&path, &bundle, &release.version.to_string()));
                    match result {
                        Ok(()) => {
                            ui.set_update_busy(true);
                            ui.set_update_phase(4);
                            ui.set_update_status("Installing the update. Tide reopens in a moment…".into());
                            let _ = slint::quit_event_loop();
                        }
                        Err(message) => updater.restart_failed(
                            &ui,
                            LaunchFailure {
                                message,
                                keep_ready: false,
                            },
                        ),
                    }
                    return;
                }
                #[allow(unreachable_code)]
                match launch(&path, release) {
                    Ok(pending) => {
                        updater.task = Task::Preparing(pending);
                        ui.set_update_busy(true);
                        ui.set_update_phase(4);
                        ui.set_update_status(
                            if cfg!(target_os = "linux") {
                                "Installing the update. Your music continues…"
                            } else {
                                "Preparing setup. Your music continues…"
                            }
                            .into(),
                        );
                        let owner = Rc::downgrade(&state);
                        let weak = ui.as_weak();
                        updater.timer.start(
                            slint::TimerMode::Repeated,
                            Duration::from_millis(100),
                            move || {
                                if let (Some(owner), Some(ui)) = (owner.upgrade(), weak.upgrade()) {
                                    owner.borrow_mut().poll(&ui);
                                }
                            },
                        );
                    }
                    Err(error) => {
                        updater.restart_failed(&ui, error);
                    }
                }
                return;
            }
            drop(updater);
            Updater::start(&state, &ui, true);
        }
    });
    let state = owner.clone();
    let weak = ui.as_weak();
    ui.on_cancel_update(move || {
        if let Some(ui) = weak.upgrade() {
            let mut updater = state.borrow_mut();
            match &updater.task {
                Task::Preparing(_) => {
                    updater.task = Task::Idle;
                    updater.timer.stop();
                    ui.set_update_busy(false);
                    ui.set_update_phase(2);
                    ui.set_update_status(
                        "Restart canceled. The verified update is ready to retry.".into(),
                    );
                }
                Task::Downloading { transfer, .. } => {
                    transfer.canceled.store(true, Ordering::Relaxed);
                    ui.set_update_phase(3);
                    ui.set_update_status("Canceling download…".into());
                }
                Task::Idle | Task::Checking(_) => {
                    if updater.ready.take().is_some() {
                        ui.set_update_phase(0);
                        ui.set_update_progress(0.0);
                        ui.set_update_status("Ready to download the update again.".into());
                    }
                }
            }
        }
    });
    if enabled
        && (cfg!(windows) || cfg!(target_os = "macos") || cfg!(target_os = "linux"))
        && ui.get_auto_update_checks()
    {
        let state = Rc::downgrade(&owner);
        let weak = ui.as_weak();
        slint::Timer::single_shot(Duration::from_secs(15), move || {
            if let (Some(state), Some(ui)) = (state.upgrade(), weak.upgrade()) {
                let updater = state.borrow();
                let due = ui.get_auto_update_checks()
                    && (updates_in_browser() || updater.installable())
                    && automatic_check_due(
                        updater
                            .base
                            .as_deref()
                            .map(automatic_check_folder)
                            .as_deref(),
                        unix_time().unwrap_or(0),
                    );
                drop(updater);
                if due {
                    Updater::start(&state, &ui, false);
                }
            }
        });
    }
    owner
}

/// Automatic checks run at most every six hours; "Check for updates" always
/// works. The time of the last automatic check is kept in Tide's own folder.
const AUTOMATIC_CHECK_INTERVAL: u64 = 6 * 60 * 60;

/// Tide's folder inside `base`, which on macOS is already Tide's own. Not the
/// update cache: that must hold nothing but update files.
fn automatic_check_folder(base: &Path) -> PathBuf {
    if cfg!(target_os = "macos") {
        base.to_owned()
    } else {
        base.join("TideMusic")
    }
}

fn automatic_check_due(base: Option<&Path>, now: u64) -> bool {
    let Some(base) = base else {
        return true;
    };
    let marker = base.join("last-automatic-check");
    let last = fs::read_to_string(&marker)
        .ok()
        .and_then(|text| text.trim().parse::<u64>().ok());
    if last.is_some_and(|last| now >= last && now - last < AUTOMATIC_CHECK_INTERVAL) {
        return false;
    }
    let _ = fs::create_dir_all(base);
    let _ = fs::write(marker, now.to_string());
    true
}

/// Release gate: inspect the actual installed player's UI eligibility, without
/// showing a window, checking the network, or touching playback/account data.
pub(super) fn verify_installed_updates() -> Result<(), String> {
    let ui =
        super::AppWindow::new().map_err(|_| "Could not initialize the updater verification")?;
    let owner = wire(&ui, false);
    if !owner.borrow().installable() || !ui.get_update_installable() {
        return Err("The installed player did not enable automatic updates".into());
    }
    println!("PASS: installed player enables automatic update actions");
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn only_a_successful_check_without_a_release_is_up_to_date() {
        assert!(up_to_date::<()>(&Ok((None, None))));
        assert!(!up_to_date(&Ok((Some(()), None))));
        assert!(!up_to_date::<()>(&Err("offline".into())));
    }
    #[cfg(windows)]
    use serde_json::json;

    #[test]
    fn release_notes_open_the_offered_version() {
        assert_eq!(
            release_notes_url(Some(&Version::parse("1.0.0").unwrap())),
            "https://github.com/yotam1001/tide-music/releases/tag/v1.0.0"
        );
        assert_eq!(
            release_notes_url(None),
            "https://github.com/yotam1001/tide-music/releases/latest"
        );
    }

    #[test]
    fn mac_image_digest_requires_one_line_for_exactly_the_expected_image() {
        let digest = "164efd12ddb48d105f13d46473cc7c4a099e3e8b4fa2c268bd5ff654bfc454f6";
        assert_eq!(
            mac_image_digest(&format!("{digest}  Tide.dmg\n"), "Tide.dmg").as_deref(),
            Some(digest)
        );
        assert_eq!(
            mac_image_digest(&format!("{}  Tide.dmg", digest.to_uppercase()), "Tide.dmg")
                .as_deref(),
            Some(digest)
        );
        for invalid in [
            format!("{digest}  Tide-Intel.dmg"),
            format!("{digest}  Tide.dmg\n{digest}  Tide.dmg"),
            format!("{}  Tide.dmg", &digest[1..]),
            format!("{}g  Tide.dmg", &digest[1..]),
            String::new(),
        ] {
            assert_eq!(mac_image_digest(&invalid, "Tide.dmg"), None, "{invalid}");
        }
    }

    #[test]
    fn mac_update_download_targets_the_offered_version_and_architecture() {
        let version = Version::parse("0.5.0").unwrap();
        assert_eq!(
            package_download_url(&version, "Tide.dmg"),
            "https://github.com/yotam1001/tide-music/releases/download/v0.5.0/Tide.dmg"
        );
        assert_eq!(
            package_download_url(&version, "Tide-Intel.dmg"),
            "https://github.com/yotam1001/tide-music/releases/download/v0.5.0/Tide-Intel.dmg"
        );
        assert_eq!(
            package_download_url(&version, LINUX_DEB),
            "https://github.com/yotam1001/tide-music/releases/download/v0.5.0/Tide-amd64.deb"
        );
    }

    #[test]
    fn only_the_packaged_player_with_a_dpkg_record_is_deb_owned() {
        let dir = tempfile::tempdir().unwrap();
        let record = dir.path().join("tide-music.list");
        let player = Some(Path::new(DEB_PLAYER));
        // Another package manager's /usr/bin/tide-music has no dpkg record.
        assert!(!deb_owned(player, &record));
        fs::write(&record, "/usr/bin/tide-music\n").unwrap();
        assert!(deb_owned(player, &record));
        assert!(!deb_owned(
            Some(Path::new("/tmp/.mount_Tide/usr/bin/tide-music")),
            &record
        ));
        assert!(!deb_owned(None, &record));
    }

    fn parse(version: &str) -> Release {
        release_for(
            Version::parse(version).unwrap(),
            &format!("{:x}", Sha256::digest(b"Tide")),
            4,
        )
        .unwrap()
    }
    #[test]
    fn unsigned_identity_never_authorizes_download_or_execution() {
        let release = parse("0.5.0");
        let base = tempfile::tempdir().unwrap();
        assert!(download(&release, base.path(), &Transfer::default())
            .unwrap_err()
            .contains("publisher signature"));
        assert!(launch(&base.path().join("missing.exe"), &release)
            .unwrap_err()
            .message
            .contains("publisher signature"));
        assert_eq!(std::fs::read_dir(base.path()).unwrap().count(), 0);
    }
    // The in-place installer updater runs only on Windows; macOS opens the DMG.
    #[cfg(windows)]
    #[test]
    fn resume_cached_download_only_after_fresh_authorization_and_hash_check() {
        let directory = tempfile::tempdir().unwrap();
        let mut release = parse("0.2.0");
        assert!(cached_installer(&release, directory.path()).is_none());
        assert_eq!(fs::read_dir(directory.path()).unwrap().count(), 0);
        let path = stage_installer(&release, directory.path(), &mut &b"Tide"[..]).unwrap();
        release.authorization = Some(publisher::test_authorization(
            "0.2.0",
            &release.digest,
            release.size,
        ));
        assert_eq!(
            cached_installer(&release, directory.path()),
            Some(path.clone())
        );
        fs::write(&path, b"TIDE").unwrap();
        assert!(cached_installer(&release, directory.path()).is_none());
        fs::write(&path, b"Tide").unwrap();
        fs::write(path.parent().unwrap().join(".tide-updater"), "foreign").unwrap();
        assert!(cached_installer(&release, directory.path()).is_none());
    }
    #[test]
    fn installed_stable_and_previews_offer_0_1_2_but_equal_versions_do_not() {
        for installed in [
            "0.1.0",
            "0.1.1",
            "0.1.0-beta.1",
            "0.1.0-preview.1",
            "0.1.0-preview.2",
        ] {
            let version = offered_version("0.1.2", installed).unwrap().unwrap();
            assert_eq!(version.to_string(), "0.1.2");
        }
        assert!(offered_version("0.1.2", "0.1.2").unwrap().is_none());
        assert!(offered_version("0.1.2", "0.1.3").unwrap().is_none());
        assert!(parse("0.1.2").url.ends_with(&format!("/v0.1.2/{PACKAGE}")));
    }
    #[test]
    fn only_strictly_newer_stable_versions_are_offered() {
        for version in ["0.1.0", "0.0.9", "0.2.0-beta.1"] {
            assert!(offered_version(version, "0.1.0").unwrap().is_none());
        }
        assert!(offered_version("0.2.0", "0.1.0").unwrap().is_some());
        for installed in ["0.1.0-beta.1", "0.1.0-preview.1", "0.1.0-preview.2"] {
            assert!(offered_version("0.1.0", installed).unwrap().is_some());
        }
        for version in ["v0.2.0", "0.2.0+build", "01.2.0", "0.2.0/../../evil", ""] {
            assert!(offered_version(version, "0.1.0").is_err(), "{version}");
        }
    }
    /// Opt-in network check: the latest release's signed manifest arrives
    /// through the download redirects (no GitHub API) and verifies.
    #[test]
    #[ignore = "network: reads the public latest release"]
    fn live_latest_manifest_verifies_without_the_api() {
        let manifest = fetch_signed(LATEST_MANIFEST).unwrap().unwrap();
        let (version, digest, size) = publisher::claimed_identity(&manifest).unwrap();
        let release = release_for(Version::parse(&version).unwrap(), &digest, size).unwrap();
        publisher::authenticate(
            &manifest,
            &version,
            &release.digest,
            size,
            unix_time().unwrap(),
        )
        .unwrap();
        println!("latest signed release {version}, {size} bytes");
    }
    #[test]
    fn automatic_checks_run_at_most_every_six_hours() {
        let base = tempfile::tempdir().unwrap();
        // Never loose in the listener's local data folder.
        if !cfg!(target_os = "macos") {
            assert_eq!(
                automatic_check_folder(base.path()),
                base.path().join("TideMusic")
            );
        }
        assert!(automatic_check_due(Some(base.path()), 1_000_000));
        assert!(!automatic_check_due(Some(base.path()), 1_000_000 + 60));
        assert!(!automatic_check_due(
            Some(base.path()),
            1_000_000 + AUTOMATIC_CHECK_INTERVAL - 1
        ));
        assert!(automatic_check_due(
            Some(base.path()),
            1_000_000 + AUTOMATIC_CHECK_INTERVAL
        ));
        // A clock moved backwards does not block checks forever.
        assert!(automatic_check_due(Some(base.path()), 10));
        assert!(automatic_check_due(None, 0));
    }
    #[test]
    fn installer_size_and_digest_must_be_well_formed() {
        let good = format!("{:x}", Sha256::digest(b"Tide"));
        let version = || Version::parse("0.2.0").unwrap();
        assert!(release_for(version(), &good, 0).is_err());
        assert!(release_for(version(), &good, MAX_INSTALLER + 1).is_err());
        assert!(release_for(version(), "unverified", 4).is_err());
        assert!(release_for(version(), &good[..63], 4).is_err());
        assert_eq!(
            release_for(version(), &good.to_uppercase(), 4)
                .unwrap()
                .digest,
            good
        );
    }
    #[test]
    fn redirects_cannot_leak_requests_to_untrusted_hosts_or_cleartext() {
        for url in [
            "http://github.com/file",
            "https://github.com.evil.example/file",
            "https://evil.example/file",
            "https://user@github.com/file",
            "https://github.com:444/file",
            "file:///TideSetup.exe",
            "https://github.com/file#fragment",
        ] {
            assert!(!allowed_download(url), "{url}");
        }
        assert!(allowed_download(
            "https://release-assets.githubusercontent.com/asset?signature=fixture"
        ));
    }
    #[test]
    fn streaming_verification_rejects_truncation_extra_bytes_and_tampering() {
        let release = parse("0.2.0");
        let mut output = Vec::new();
        copy_verified(&mut &b"Tide"[..], &mut output, &release).unwrap();
        assert_eq!(output, b"Tide");
        for bytes in [b"Tid".as_slice(), b"Tide!", b"Fake"] {
            let mut input = bytes;
            assert!(copy_verified(&mut input, &mut Vec::new(), &release).is_err());
        }
    }
    // The in-place installer updater runs only on Windows; macOS opens the DMG.
    #[cfg(windows)]
    #[test]
    fn cache_requires_ownership_and_uses_fixed_names() {
        let root = tempfile::tempdir().unwrap();
        let directory = cache_directory(root.path()).unwrap();
        assert_eq!(directory, cache_directory(root.path()).unwrap());
        fs::write(directory.join(".tide-updater"), "foreign").unwrap();
        assert!(cache_directory(root.path()).is_err());
        let foreign = tempfile::tempdir().unwrap();
        fs::create_dir_all(foreign.path().join("TideMusic/updates")).unwrap();
        let sentinel = foreign.path().join("TideMusic/updates/keep.txt");
        fs::write(&sentinel, "keep").unwrap();
        assert!(cache_directory(foreign.path()).is_err());
        assert_eq!(fs::read_to_string(sentinel).unwrap(), "keep");
    }
    // The in-place installer updater runs only on Windows; macOS opens the DMG.
    #[cfg(windows)]
    #[test]
    fn failed_download_preserves_ready_installer_and_removes_its_partial_file() {
        let base = tempfile::tempdir().unwrap();
        let release = parse("0.2.0");
        let setup = stage_installer(&release, base.path(), &mut &b"Tide"[..]).unwrap();
        assert!(stage_installer(&release, base.path(), &mut &b"Fake"[..]).is_err());
        assert_eq!(fs::read(&setup).unwrap(), b"Tide");
        assert!(!setup.with_file_name("TideSetup.part").exists());
        stage_installer(&release, base.path(), &mut &b"Tide"[..]).unwrap();
        assert_eq!(fs::read_dir(setup.parent().unwrap()).unwrap().count(), 3);
    }
    // The in-place installer updater runs only on Windows; macOS opens the DMG.
    #[cfg(windows)]
    #[test]
    fn cancel_during_read_preserves_previous_installer_and_never_reports_ready() {
        struct CancelReader<'a> {
            bytes: &'a [u8],
            transfer: Arc<Transfer>,
        }
        impl Read for CancelReader<'_> {
            fn read(&mut self, buffer: &mut [u8]) -> std::io::Result<usize> {
                let n = self.bytes.read(buffer)?;
                self.transfer.canceled.store(true, Ordering::Relaxed);
                Ok(n)
            }
        }
        let base = tempfile::tempdir().unwrap();
        let release = parse("0.2.0");
        let previous = stage_installer(&release, base.path(), &mut &b"Tide"[..]).unwrap();
        let transfer = Arc::new(Transfer::default());
        let mut reader = CancelReader {
            bytes: b"Tide",
            transfer: transfer.clone(),
        };
        assert_eq!(
            stage_installer_controlled(&release, base.path(), &mut reader, &transfer).unwrap_err(),
            CANCELED
        );
        assert_eq!(fs::read(&previous).unwrap(), b"Tide");
        assert!(!previous.with_file_name("TideSetup.part").exists());
        assert!(transfer.percent.load(Ordering::Relaxed) < 100);
        let transfer = Transfer::default();
        assert!(
            stage_installer_controlled(&release, base.path(), &mut &b"Fake"[..], &transfer)
                .is_err()
        );
        assert!(transfer.percent.load(Ordering::Relaxed) < 100);
        assert_eq!(fs::read(previous).unwrap(), b"Tide");
    }
    // The in-place installer updater runs only on Windows; macOS opens the DMG.
    #[cfg(windows)]
    #[test]
    fn completed_download_waits_for_explicit_restart_and_late_cancel_wins() {
        use slint::platform::software_renderer::{MinimalSoftwareWindow, RepaintBufferType};
        struct TestPlatform(Rc<MinimalSoftwareWindow>);
        impl slint::platform::Platform for TestPlatform {
            fn create_window_adapter(
                &self,
            ) -> Result<Rc<dyn slint::platform::WindowAdapter>, slint::PlatformError> {
                Ok(self.0.clone())
            }
        }
        slint::platform::set_platform(Box::new(TestPlatform(MinimalSoftwareWindow::new(
            RepaintBufferType::NewBuffer,
        ))))
        .unwrap();
        let ui = super::super::AppWindow::new().unwrap();
        let base = tempfile::tempdir().unwrap();
        let release = parse("0.2.0");
        let path = stage_installer(&release, base.path(), &mut &b"Tide"[..]).unwrap();
        let (sender, receiver) = mpsc::channel();
        let mut updater = Updater {
            timer: slint::Timer::default(),
            available: Some(release),
            base: Some(base.path().to_owned()),
            executable: None,
            ready: None,
            task: Task::Downloading {
                receiver,
                transfer: Arc::new(Transfer::default()),
            },
        };
        updater.poll(&ui);
        assert!(
            updater.task.busy(),
            "A pending poll must keep ownership of its operation"
        );
        sender
            .send(Completion::Downloaded(Ok(path.clone())))
            .unwrap();
        updater.poll(&ui);
        assert!(!updater.task.busy());
        assert_eq!(updater.ready.as_ref(), Some(&path));
        assert_eq!(ui.get_update_phase(), 2);
        assert_eq!(ui.get_update_progress(), 100.0);
        assert!(!ui.get_update_busy());
        updater.restart_failed(
            &ui,
            LaunchFailure {
                message: "Synthetic Windows start failure".into(),
                keep_ready: true,
            },
        );
        assert_eq!(updater.ready.as_ref(), Some(&path));
        assert_eq!(
            ui.get_update_phase(),
            2,
            "Restart must remain available after launch failure"
        );
        assert!(!ui.get_update_busy());
        // A late queued timer callback after cancellation must not panic.
        updater.task = Task::Idle;
        updater.poll(&ui);
        // No executable was launched: this fixture is deliberately not an EXE.
        let (sender, receiver) = mpsc::channel();
        let transfer = Arc::new(Transfer::default());
        transfer.canceled.store(true, Ordering::Relaxed);
        updater.task = Task::Downloading { receiver, transfer };
        sender.send(Completion::Downloaded(Ok(path))).unwrap();
        updater.poll(&ui);
        assert!(updater.ready.is_none());
        assert_eq!(ui.get_update_phase(), 0);
    }
    #[cfg(windows)]
    #[test]
    fn installation_record_can_become_ready_after_player_startup() {
        let base = tempfile::tempdir().unwrap();
        let root = base.path().join("Programs/Tide");
        let id = "abcdef0123456789abcdef0123456789";
        let executable = root.join("releases").join(id).join("tide-music.exe");
        fs::create_dir_all(executable.parent().unwrap()).unwrap();
        fs::write(&executable, b"fixture").unwrap();
        let updater = Updater {
            timer: slint::Timer::default(),
            available: None,
            base: Some(base.path().to_owned()),
            executable: Some(executable),
            ready: None,
            task: Task::Idle,
        };
        assert!(!updater.installable());
        fs::write(
            root.join(".tide-install.json"),
            json!({"Product":"org.tidemusic.windows.preview", "Release":id}).to_string(),
        )
        .unwrap();
        assert!(
            updater.installable(),
            "A startup miss must not disable updates for the life of the app"
        );
        fs::write(root.join(".tide-install.json"), json!({"Product":"org.tidemusic.windows.preview", "Release":"11111111111111111111111111111111"}).to_string()).unwrap();
        assert!(
            !updater.installable(),
            "The active release ownership guard must remain enforced"
        );
    }

    // The in-place installer updater runs only on Windows; macOS opens the DMG.
    #[cfg(windows)]
    #[test]
    fn automatic_installation_is_confined_to_the_active_owned_install() {
        let base = tempfile::tempdir().unwrap();
        let root = base.path().join("Programs/Tide");
        fs::create_dir_all(&root).unwrap();
        let id = "abcdef0123456789abcdef0123456789";
        fs::write(
            root.join(".tide-install.json"),
            json!({"Product":"org.tidemusic.windows.preview", "Release":id}).to_string(),
        )
        .unwrap();
        let exe = root.join("releases").join(id).join("tide-music.exe");
        assert!(installed_player(base.path(), &exe));
        assert!(!installed_player(
            base.path(),
            &base.path().join("development/tide-music.exe")
        ));
        fs::write(
            root.join(".tide-install.json"),
            json!({"Product":"org.tidemusic.windows.preview", "Release":"../../foreign"})
                .to_string(),
        )
        .unwrap();
        assert!(!installed_player(base.path(), &exe));
    }

    #[cfg(windows)]
    #[test]
    fn canonical_equivalence_does_not_accept_a_linked_registered_release() {
        let base = tempfile::tempdir().unwrap();
        let root = base.path().join("Programs/Tide");
        let foreign = base.path().join("foreign");
        let id = "abcdef0123456789abcdef0123456789";
        fs::create_dir_all(root.join("releases")).unwrap();
        fs::create_dir_all(&foreign).unwrap();
        let executable = foreign.join("tide-music.exe");
        fs::write(&executable, b"fixture").unwrap();
        fs::write(
            root.join(".tide-install.json"),
            json!({"Product":"org.tidemusic.windows.preview", "Release":id}).to_string(),
        )
        .unwrap();
        // Directory junctions need no symlink privilege on the Windows runner.
        let result = std::process::Command::new("powershell.exe")
            .args(["-NoProfile", "-NonInteractive", "-Command", "$ErrorActionPreference='Stop'; New-Item -ItemType Junction -Path $env:TIDE_TEST_LINK -Target $env:TIDE_TEST_TARGET | Out-Null"])
            .env("TIDE_TEST_LINK", root.join("releases").join(id))
            .env("TIDE_TEST_TARGET", &foreign)
            .status().unwrap();
        assert!(result.success());
        assert_eq!(
            fs::canonicalize(&executable).unwrap(),
            fs::canonicalize(root.join("releases").join(id).join("tide-music.exe")).unwrap()
        );
        assert!(
            !installed_player(base.path(), &executable),
            "Canonical matching must not bypass the registered path's link guard"
        );
    }

    #[cfg(windows)]
    #[test]
    fn verified_handoff_starts_only_the_expected_bytes_with_the_parent_pid() {
        let root = tempfile::tempdir().unwrap();
        let source = root.path().join("fixture.cs");
        let exe = root.path().join("TideSetup.exe");
        let receipt = root.path().join("TideSetup.exe.receipt");
        // Publish only a complete receipt so the reader cannot observe
        // File.WriteAllText's newly created, but still empty, output file.
        fs::write(
            &source,
            r#"class Fixture { static void Main(string[] args) {
            var receipt = System.Reflection.Assembly.GetExecutingAssembly().Location + ".receipt";
            var modePath = System.Reflection.Assembly.GetExecutingAssembly().Location + ".mode";
            var mode = System.IO.File.Exists(modePath) ? System.IO.File.ReadAllText(modePath) : "good";
            if (mode == "early") return;
            if (mode == "silent") { System.Console.ReadLine(); return; }
            System.Console.WriteLine(mode == "ownership" ? "TIDE_UPDATE_FAILED|ownership" : mode == "bad" ? "WRONG" : "TIDE_UPDATE_READY|" + args[1] + "|0.2.0");
            System.Console.Out.Flush();
            if (System.Console.ReadLine() != "COMMIT") return;
            System.IO.File.WriteAllText(receipt + ".tmp", System.String.Join("|", args));
            System.IO.File.Move(receipt + ".tmp", receipt);
        } }"#,
        )
        .unwrap();
        let compiler = PathBuf::from(std::env::var_os("SystemRoot").unwrap())
            .join("Microsoft.NET/Framework64/v4.0.30319/csc.exe");
        let result = std::process::Command::new(compiler)
            .arg("/nologo")
            .arg("/target:winexe")
            .arg(format!("/out:{}", exe.display()))
            .arg(source)
            .output()
            .unwrap();
        assert!(
            result.status.success(),
            "{}",
            String::from_utf8_lossy(&result.stdout)
        );
        let bytes = fs::read(&exe).unwrap();
        let release = Release {
            version: Version::parse("0.2.0").unwrap(),
            url: String::new(),
            digest: format!("{:x}", Sha256::digest(&bytes)),
            size: bytes.len() as u64,
            authorization: Some(publisher::test_authorization(
                "0.2.0",
                &format!("{:x}", Sha256::digest(&bytes)),
                bytes.len() as u64,
            )),
        };
        let mut tampered = bytes.clone();
        *tampered.last_mut().unwrap() ^= 1;
        fs::write(&exe, tampered).unwrap();
        assert!(!launch(&exe, &release).unwrap_err().keep_ready);
        assert!(!receipt.exists());
        fs::write(&exe, bytes).unwrap();
        let mut pending = launch(&exe, &release).unwrap();
        let deadline = Instant::now() + Duration::from_secs(10);
        loop {
            if let Some(result) = pending.poll() {
                result.unwrap();
                break;
            }
            assert!(Instant::now() < deadline);
            std::thread::sleep(Duration::from_millis(20));
        }
        pending.wait_for_test_exit();
        let started = Instant::now();
        let actual = loop {
            match fs::read_to_string(&receipt) {
                Ok(actual) => break actual,
                Err(error) => {
                    assert!(
                        started.elapsed() < Duration::from_secs(15)
                            && matches!(
                                error.kind(),
                                std::io::ErrorKind::NotFound | std::io::ErrorKind::PermissionDenied
                            ),
                        "Could not read updater test receipt: {error}"
                    );
                    std::thread::sleep(Duration::from_millis(20));
                }
            }
        };
        assert_eq!(
            actual,
            format!("--update-from|{}|--confirm-ready", std::process::id())
        );
        fs::remove_file(&receipt).unwrap();
        for mode in ["bad", "early", "silent", "ownership"] {
            fs::write(exe.with_extension("exe.mode"), mode).unwrap();
            let mut pending = launch(&exe, &release).unwrap();
            if mode == "silent" {
                pending.expire_for_test();
            }
            let deadline = Instant::now() + Duration::from_secs(10);
            loop {
                if let Some(result) = pending.poll() {
                    let error = result.unwrap_err();
                    if mode == "ownership" {
                        assert!(error.contains("registration conflict"));
                    }
                    break;
                }
                assert!(Instant::now() < deadline);
                std::thread::sleep(Duration::from_millis(20));
            }
            drop(pending);
            assert!(
                !receipt.exists(),
                "Failed/canceled setup must not receive COMMIT"
            );
            assert!(
                exe.exists(),
                "A restart failure must retain the verified download"
            );
        }
        fs::write(exe.with_extension("exe.mode"), "good").unwrap();
        drop(launch(&exe, &release).unwrap());
        assert!(
            !receipt.exists(),
            "Canceling preparation must not commit an update"
        );
    }

    #[cfg(windows)]
    #[test]
    fn windows_start_failure_is_retryable_without_discarding_verified_download() {
        #[link(name = "kernel32")]
        extern "system" {
            fn SetErrorMode(mode: u32) -> u32;
        }
        // Fail without the "Unsupported 16-Bit Application" dialog, which would
        // appear on the desktop of whoever runs this test.
        const SEM_FAILCRITICALERRORS: u32 = 1;
        // SAFETY: no pointers are passed; this only changes this test process.
        unsafe { SetErrorMode(SEM_FAILCRITICALERRORS) };
        let directory = tempfile::tempdir().unwrap();
        let path = directory.path().join("TideSetup.exe");
        let bytes = b"signed fixture that is not a Windows executable";
        fs::write(&path, bytes).unwrap();
        let digest = format!("{:x}", Sha256::digest(bytes));
        let release = Release {
            version: Version::parse("0.2.0").unwrap(),
            url: String::new(),
            digest: digest.clone(),
            size: bytes.len() as u64,
            authorization: Some(publisher::test_authorization(
                "0.2.0",
                &digest,
                bytes.len() as u64,
            )),
        };
        for _ in 0..2 {
            let error = launch(&path, &release).unwrap_err();
            assert!(error.keep_ready);
            assert!(error
                .message
                .contains("Windows could not start setup (code"));
            assert_eq!(fs::read(&path).unwrap(), bytes);
        }
    }
}
