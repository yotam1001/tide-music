# Tide privacy notice

Last updated: 2026-12-28

This notice covers the Tide desktop player (Windows, macOS and Linux), its optional
session companion extension, and its local native helpers in this repository.
Tide is an unofficial YouTube Music client. The companion's single purpose is to
transfer a session from a YouTube Music tab you explicitly select to your local
Tide installation, so Tide can access your library and play music using that
account.

**Tide handles authentication information.** A session can grant account access;
local processing does not make it nonsensitive. There is no Tide account service,
advertising SDK, analytics service or automatic crash-report uploader in this
version. Tide does not send your session to the project maintainers or a Tide
server, sell it, or use it for advertisements, profiling or unrelated purposes.
Google/YouTube and download providers have their own data practices.

## Summary

### Who receives data, and why

Tide runs on your computer and connects directly to the services below. Each one
also receives your IP address and ordinary connection details.

| Service | What Tide sends | When | Your control |
|---|---|---|---|
| Google / YouTube / YouTube Music ([privacy](https://policies.google.com/privacy)) | Your session cookies and account identifiers, searches, requested songs, playlists and artwork, ratings and playlist edits. Artwork requests carry no account data. | Sign-in, browsing and playback | Do not connect an account, or use **Disconnect**. Sending listening history is off by default. |
| LRCLIB ([website](https://lrclib.net)), a public lyrics database | Song title, artist and duration, and a Tide app identifier. No account data or cookies. | When Lyrics or Now Playing is open during a YouTube Music song while an account is connected | Keep Lyrics and Now Playing closed. There is no separate off switch. |
| GitHub ([privacy](https://docs.github.com/en/site-policy/privacy-policies/github-general-privacy-statement)) | Tide's version in update requests. No account data. | Setup, update checks and update downloads | Turn off **Check for updates on startup** in Settings |
| Python.org ([privacy](https://policies.python.org/python.org/Privacy-Notice/)) and PyPI ([privacy](https://policies.python.org/pypi.org/Privacy-Notice/)) | Requests for public files. No account data. | Setup and updates that need these files | Only contacted for installation |
| Default Jam relay, run by the Tide maintainer on Render ([privacy](https://render.com/privacy)) | YouTube video IDs, queue order, playback position and state, room credentials. No account data or audio. | Only when you host or join a Jam that uses it | Do not use Jams, or host your own relay |
| Discord ([privacy](https://discord.com/privacy)) | Playing song title and artist, passed to the Discord app on your computer, which shows them on your profile | Only after you turn on **Discord activity**; off by default | Turn off **Discord activity** in Settings |

These services process data under their own policies. Apart from the default Jam
relay, Tide's maintainers do not operate them and do not receive your data from
Tide.

### Credentials

Tide never asks for your Google password itself: you type it on Google's own
page. Tide keeps the resulting session cookies on your computer, encrypted with
Windows DPAPI, a key in your Mac login Keychain, or a key in your Linux desktop
keyring, and sends them only to Google/YouTube services. On a Linux desktop
without a keyring, the key is a file next to the encrypted session. Playback also uses a short-lived unencrypted cookie file
in Tide's private account folder. See
[Local storage and security boundaries](#local-storage-and-security-boundaries).

### Retention and deletion

| Data | Kept until | How to delete it |
|---|---|---|
| Encrypted session | You disconnect or replace it; uninstalling does not remove it | **Settings > Account > Disconnect** |
| Preferences and queue details | Replaced or deleted; uninstalling does not remove them | Close Tide and delete `settings.json` and `settings.json.bak` in the `TideMusic` folder |
| Crash log | The next crash replaces it | Delete `crash.log` in the same folder |
| Lyrics and decoded artwork | Held in memory only | Close Tide |
| Jam room on the default relay | Held in the relay's memory; removed after about two minutes without host updates, and after eight hours at most | Leave or end the Jam |
| Data already sent to another service | That service's own policy | Use that service's controls, for example your Google account's history settings |

Tide's maintainers hold no user accounts or user database, so there is normally
nothing for them to look up or delete. For privacy questions or requests, see
[Diagnostics, questions and reports](#diagnostics-questions-and-reports).

The sections below give the details.

## Sign-in and updates

Native sign-in opens Google's pages in a separate helper (`tide-login.exe` using
WebView2 on Windows, `tide-login` using a non-persistent `WKWebView` on macOS, or
`tide-login` using WebKitGTK on Linux) with a fresh, private temporary session. Google receives the information
you enter; Tide does not spoof browser User-Agents, capture password fields or
expose a general page-to-native bridge. After you select **Connect this
profile**, the helper reads scoped Music session cookies and allowlisted
account-selection metadata, verifies them, and commits the verified session to
the encrypted local store. The helper's browser processes are stopped and its
temporary profile is removed after normal completion. Failed cleanup after a
crash is retried by the ownership-checked stale-profile sweep. The player does
not keep the login WebView running during ordinary playback.

Installed desktop players check the public Tide GitHub release endpoint once
after startup for newer stable versions. Disable startup checks in Settings;
manual checks are also available. GitHub receives normal network metadata such
as the IP address and Tide's app version in its User-Agent, without Google
credentials, account names, listening history or a GitHub token. On Windows,
installer downloads start only after you choose to update and can
contact GitHub's release-asset hosts, keeping one installer and one partial
download in `TideMusic/updates` (each capped at 96 MiB). The Mac app and the
Linux AppImage also download an update only after you choose it. The Debian
package, and a Mac copy that Tide cannot replace, open the download in your
browser instead. No telemetry or
crash reporting is included in the updater.

## Optional listening rooms

Jams are available in the normal installer. No room is contacted until you host
or join. The default shared relay is hosted on Render; Advanced setup supports
your own relay. The relay and its TLS proxy can see video IDs, queue order, position,
pause/loading state and room capabilities. They receive no Google cookies,
account headers or audio from Tide. HTTPS protects transport to that operator;
room metadata is not end-to-end encrypted against the operator.

The default relay is run by the Tide maintainer on Render. It keeps rooms in
memory only and has application access and request-body logging turned off. A room
is removed after about two minutes without host updates, after eight hours at
most, or when the relay restarts. Render operates the surrounding network and may
keep its own connection records under its privacy policy.

Invites contact their specified server, so use only trusted invites/operators.
Operator keys allow room creation and must not be sent to guests. Invite/key files
remain in the private folders chosen by the user; Tide does not automatically
erase them. Capabilities remain in memory during a session. The original guest
queue is restored paused on leave, and the temporary Jam queue is not saved to
preferences. See the [experimental Jam guide](experiments/jam/README.md).


Code-based Jam invitations contain a relay endpoint, room identifier and guest
capability. They never include a host/operator key or Google account data. Codes
are kept in memory rather than saved automatically. Choosing **Copy invite**
puts that guest capability on the system clipboard; OS clipboard history/sync
and other local applications may retain it. Tide does not clear unrelated
clipboard contents when a room ends. Share the code only with intended guests.
The explicit shared-server mode uses temporary per-process keyed network-address
fingerprints to limit room creation; the server's TLS proxy still sees raw IPs.
Hosts can see anonymous room-local Listener IDs and remove listeners, lock the
room or replace its invite. Removing a listener also replaces the invite; no
Google account names, session headers or network addresses are exposed in that
participant list.

## What the browser companion processes

Opening its popup does not authorize import. **Import selected tab** arms a
capture for up to two minutes in the selected tab at
`https://music.youtube.com`. The companion observes a matching Music browse
request and waits for a successful response before sending one local transfer.
The browser may suspend its background worker earlier, requiring an explicit
retry.

The allowed request headers are:

- `cookie`: the selected request's Cookie header, including authentication and
  other cookies sent to YouTube Music;
- `x-goog-authuser` and optional `x-goog-pageid`: selected Google account and
  Music identity identifiers;
- optional `x-goog-visitor-id` and `user-agent`: visitor and browser information;
- `origin`: the YouTube Music origin (`https://music.youtube.com`).

The extension uses request URL, tab, method and response status to select and
validate that transfer. It does not send the URL query string to the helper.
`Authorization` and headers outside the allowlist are discarded. It does not
read passwords, page contents, unrelated browsing history or your browser's
cookie database. It has no content scripts, browser storage, remote scripts,
telemetry or independent network fetches. Its Music-site access and `webRequest`
permission observe requests; `activeTab` identifies your chosen tab and
`nativeMessaging` communicates with the local helper.

Session headers are held temporarily in memory and transferred through your
browser's native-messaging channel to the registered Tide host on the same
computer. The popup receives status codes, not the session headers. References
are released after sending, cancellation, expiry or other termination conditions;
JavaScript garbage collection and browser buffers do not guarantee secure memory
erasure. **Cancel** after the helper has committed cannot undo a completed
import. Use **Disconnect** in Tide to remove its saved session.

## What the native player and helper process

The native helper independently verifies a candidate session with YouTube before
saving it. A successful explicit import replaces Tide's previous saved session.
The player uses the session to request account identity, playlists, liked songs,
personalized recommendations and related track information, and to authenticate
native audio extraction/playback. These requests can include account identifiers,
cookies, visitor/browser information and the requested music identifiers. Native
playback contacts YouTube and its media infrastructure, including Google video
servers. Those services receive network information such as your IP address.
To start songs sooner, Tide can also request the audio address of a song you
have not played yet: the next song in the queue, the top search result, or the
first song of an open playlist, album or artist.

Public cover art is downloaded from allowed HTTPS hosts under `ytimg.com`,
`ggpht.com` and `googleusercontent.com`. These artwork requests do not include
Tide's account cookies, authorization headers or Referer. Artwork URLs still
identify a requested image, and the remote service receives ordinary network
metadata. Decoded artwork is cached in bounded application memory.

When Lyrics or Now Playing is open during a YouTube Music song and an account is
connected, Tide asks YouTube Music for lyrics and also looks the song up on
[LRCLIB](https://lrclib.net), an independent public lyrics database. LRCLIB
receives the song title, artist, duration and a Tide app identifier over HTTPS,
plus your IP address. This separate request carries no Google cookies, account
identifiers or video ID. Tide keeps the returned lyrics in memory, not on disk.
There is currently no separate setting to turn off LRCLIB lookups.

Discord activity is off by default. If you turn it on in Settings, Tide passes the
playing song's title and artist to the Discord app running on your computer, and
Discord can show them to other people according to your Discord settings. Turning
it off stops new updates and clears the activity. Tide sends Discord no Google
account data.

The app stores local preferences and queue metadata, including track titles,
artists, albums, durations, artwork/source URLs and any selected local audio
paths. This metadata is not encrypted by Tide. A chosen audio output identifier
and volume-normalization preference are also stored locally; neither is sent
to the Jam relay or other listeners.

Explicit Like/Dislike and playlist menu actions send the selected rating, video
ID and, for playlist edits, playlist/entry IDs to your selected YouTube Music
account. Tide verifies playlist ownership and does not automatically retry an
uncertain write. These operations do not alter the shared Jam queue or another
listener's account. The relay receives no rating or playlist-edit requests.

Listening-history feedback is off by default. Enabling it in Settings permits
new qualified listening to be submitted to YouTube using that account's playback
tracking data. Only observed actual playback counts, once per playback run;
seeking, paused/buffering time and automated probes do not count. Tracking URLs
stay within the local helper and are restricted to YouTube's HTTPS playback
endpoint; redirects are disabled. They are not sent to the relay or maintainers.
Turning the setting off stops new submissions but does not delete history
already sent. Ordinary upstream playback requests remain visible to YouTube
regardless of this optional history setting.

Manual connection alternatives process the local authentication file (Copy as
cURL, raw request headers, or browser JSON, verified online before replacing a
saved session) or YouTube cookies from the Zen browser. Nothing is read from Zen
until you choose one of these:

- **Connect** on the **Zen browser** row: Tide looks in Zen's own profiles folder,
  opens `cookies.sqlite` in each profile it finds there (up to 64), and uses the
  most recently written one that is signed in to YouTube.
- **Import** on the **Zen profile** row: Tide opens only the `cookies.sqlite` you
  select.

Both read only unexpired cookies for `youtube.com` and `music.youtube.com`, open
the database read-only and do not copy the profile. Original manual import files remain under your control;
delete any temporary cURL or header files after import. Those alternatives do
not make the companion collect browser profiles or passwords.

## Local storage and security boundaries

- **Windows:** the persistent session is stored at
  `%APPDATA%\TideMusic\account\session.dpapi`, encrypted using Windows DPAPI for
  your Windows user. Tide restricts its account directory to its owner and
  SYSTEM.
- **macOS:** the persistent session is stored at
  `~/Library/Application Support/TideMusic/account/session.sealed`, encrypted
  with AES-GCM using a 256-bit key stored in your macOS login Keychain
  (`com.tidemusic.Tide.session`), with `0700` directory and `0600` file
  permissions. The browser companion allowlist policy lives at
  `~/Library/Application Support/TideMusic/tide-session-host-policy.json`
  outside the signed `Tide.app` bundle.
- **Linux:** the persistent session is stored at
  `~/.local/share/TideMusic/account/session.sealed`, encrypted with AES-GCM using
  a 256-bit key, with `0700` directory and `0600` file permissions. The key is
  kept in your desktop keyring through the Secret Service (GNOME Keyring, KWallet
  or KeePassXC). Without a keyring, Tide stores the key unencrypted in
  `session.key` (`0600`) in the same account folder, so any program running as
  you, or anyone with a copy of that folder, can decrypt the session. The browser
  companion allowlist policy lives at
  `~/.local/share/TideMusic/tide-session-host-policy.json`.

This does not protect against every program running as your user, a compromised
computer, privileged access or all backup/recovery scenarios.

Playback creates a temporary **plaintext** Netscape cookie file in that private
account directory, scoped for YouTube extraction. Normal cleanup removes its
owned file after playback processes finish. Startup and disconnect try to remove
leases whose owning process has exited. Inaccessible processes or reused process
IDs can conservatively leave a lease behind. Persistent session encryption does
not mean these temporary files or in-memory credentials are encrypted.

Preferences and queue metadata normally live in
`%APPDATA%\TideMusic\settings.json` on Windows,
`~/Library/Application Support/TideMusic/settings.json` on macOS or
`~/.config/TideMusic/settings.json` on Linux, with a durable local/user-directory
fallback on Windows when needed. On Linux, `XDG_DATA_HOME` and `XDG_CONFIG_HOME`
move the account and settings folders if you set them. Runtime executables, installation
ownership records, the exact allowed extension ID and native-host registration
are separate installation data. The extension ID is not a session credential.

Installation downloads public playback/helper dependencies from GitHub, Python's
download service and PyPI/file hosting. These services receive download request
metadata; Tide does not attach the imported Music session to those downloads.
Opening setup/account help or repository pages also contacts their hosting
services through your browser. Your browser extensions, history and sign-in
state are governed separately by your browser and those services.

## Disconnect, removal and retention

- **Disconnect** removes Tide's persistent encrypted session and clears the
  displayed account library. It reconfigures playback and performs the stale
  lease cleanup described above. It does not erase saved queue metadata,
  preferences, your original import files or copies held by other running Tide
  instances, backups or external tools.
- Removing the companion in Chrome stops that installed extension from future
  captures. It does not delete Tide's saved session or helper registration.
- Uninstalling Tide removes its owned installation files, shortcuts and matching
  native-host registration. It intentionally preserves preferences and saved
  sessions. Disconnect before uninstalling if you want the saved session removed.
- Session removal does not sign you out of Google in your browser or revoke the
  upstream Google session. For an exposed session, use Google's account/session
  security controls as well; deleting local files cannot recall shared copies.

There is no fixed automatic expiry for retained preferences or a saved session:
they remain until replaced or removed, although YouTube can invalidate a session.
Deletion is ordinary file removal, not a guarantee of forensic secure erasure.

## Diagnostics, questions and reports

The companion displays fixed status messages, and its native host returns bounded
status replies rather than raw headers or browser exceptions. Session credentials
are passed to local helpers through stdin, not command-line arguments. Developer
tests, smoke tools or manually captured diagnostic output can produce local logs
and screenshots. Review those files before sharing: track information, account
names, local paths, URLs and developer-tools captures can reveal private data.
No report is uploaded automatically by Tide.

If Tide crashes, it writes the error message, code location and technical trace to
`crash.log` beside its settings file. Each new crash replaces the previous log. It
stays on your computer unless you choose to share it; review it first, because it
can contain local paths.

For a non-sensitive question, open an issue in the
[official repository](https://github.com/yotam1001/tide-music/issues). For a security
issue, follow [SECURITY.md](SECURITY.md) and use private vulnerability reporting
where available. **Never send cookies, request headers, authentication files or
credentials in public issues, chat or screenshots.** This notice describes the
current implementation; it is not a claim of Chrome Web Store approval or a
guarantee of security.
