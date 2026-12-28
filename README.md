<div align="center">

<a href="https://tide-music-links.netlify.app"><img src="docs/readme/hero.webp" alt="Tide. Your music. None of the weight. A free, native YouTube Music player for Windows, Mac and Linux." width="100%"></a>

<a href="https://github.com/yotam1001/tide-music/releases/latest/download/TideSetup.exe"><img src="docs/readme/btn-windows.webp" alt="Download for Windows" height="46"></a>&nbsp;
<a href="https://github.com/yotam1001/tide-music/releases/latest/download/Tide.dmg"><img src="docs/readme/btn-mac.webp" alt="Download for Mac, Apple chip" height="46"></a>&nbsp;
<a href="https://github.com/yotam1001/tide-music/releases/latest/download/Tide-Intel.dmg"><img src="docs/readme/btn-mac-intel.webp" alt="Download for Mac, Intel" height="46"></a>&nbsp;
<a href="#linux"><img src="docs/readme/btn-linux.webp" alt="Get Tide for Linux" height="46"></a>

[![Latest release](https://img.shields.io/github/v/release/yotam1001/tide-music?style=flat-square&label=latest&labelColor=40131c&color=b8375d)](https://github.com/yotam1001/tide-music/releases/latest)
[![License: MIT](https://img.shields.io/badge/license-MIT-b8375d?style=flat-square&labelColor=40131c)](LICENSE)
[![Built with Rust](https://img.shields.io/badge/built%20with-Rust-b8375d?style=flat-square&labelColor=40131c&logo=rust&logoColor=white)](docs/DEVELOPMENT.md)

**[Website](https://tide-music-links.netlify.app)** · **[Get started](#get-started)** · **[Using Tide](docs/USING_TIDE.md)** · **[Buy me a coffee](https://buymeacoffee.com/yotam1001)**

</div>

Tide plays your YouTube Music library in a real desktop app, with no browser
left running behind it. It stays light on memory, so your music can keep going
while you game or work.

<a href="docs/media/tide-promo.mp4"><img src="docs/readme/film.webp" alt="Watch the film: a browser takes 1,402 MiB to play a song, Tide takes 96, then covers lift off Tide's home screen." width="100%"></a>

<p align="center"><b><a href="docs/media/tide-promo.mp4">▶ Watch the 20-second film</a></b>, with sound</p>

<img src="docs/readme/app.webp" alt="Tide's home screen, with mixes, quick picks and album art" width="100%">

<a href="https://tide-music-links.netlify.app/benchmark"><img src="docs/readme/ram.webp" alt="93% less RAM. The same song used 96 MiB in Tide and 1,402 MiB in YouTube Music on Chrome." width="100%"></a>

*Tide 0.4.2 with its playback helpers, on one Windows PC with one track. Median working set, 26 October 2026. [See the full test](https://tide-music-links.netlify.app/benchmark).*

<p align="center">
<img src="docs/readme/mini.webp" alt="Stays afloat. The Mini player pinned over a game." width="49%">
<img src="docs/readme/lyrics.webp" alt="Every word, in time. Karaoke lyrics that light up as they're sung." width="49%">
<img src="docs/readme/queue.webp" alt="Up next, your way. The queue, with drag to reorder and Autoplay." width="49%">
<img src="docs/readme/jams.webp" alt="Same wave. Start a Jam and share one queue, in sync." width="49%">
</p>

## Everything it does

**Your music.** Home recommendations, playlists, Liked Songs, saved albums and
history. Search songs, albums, artists and playlists, like what you hear and
edit your own playlists.

**Always something next.** Start a radio from any song, let Autoplay carry on,
or play, shuffle and queue an artist's top songs from their page.

**Sound, your way.** Bit-perfect exclusive mode, equalizer, crossfade, even
volume, output device picker and a sleep timer.

**At home on your desktop.** Media keys, global shortcuts, trackpad swipes and
Discord status, plus the macOS menu bar and Control Center, and the Linux tray
and media controls.

**Private by design.** Your sign-in is encrypted on your own computer. There is
no Tide account, no analytics and no crash uploader.

## Get started

### Windows

1. Download **[TideSetup.exe](https://github.com/yotam1001/tide-music/releases/latest/download/TideSetup.exe)** and install it,
   run `winget install --id TideMusic.Tide -e`, or install via [Scoop](docs/SCOOP.md) (`scoop bucket add tide https://github.com/yotam1001/tide-music; scoop install tide/tide`).
2. Click the profile icon, then **Sign in with Google**. Pick your Music profile, open Library and click **Connect this profile**.
3. Press play.

Needs 64-bit Windows. If native sign-in isn't available, choose **Use browser companion instead**
([Chrome companion](https://github.com/yotam1001/tide-music/releases/latest/download/tide-browser-chromium.zip)).

### Mac

Paste this into Terminal. It installs the right build for your Mac, checks it
and opens Tide without a Gatekeeper block:

```sh
curl -fsSL https://raw.githubusercontent.com/yotam1001/tide-music/main/scripts/install-tide-macos.sh | sh
```

Or download for [Apple chip](https://github.com/yotam1001/tide-music/releases/latest/download/Tide.dmg)
or [Intel](https://github.com/yotam1001/tide-music/releases/latest/download/Tide-Intel.dmg), then follow the
[Mac install guide](docs/INSTALLATION_MACOS.md). Needs macOS 14 or later. This is a preview.

### Linux

This is a preview, for x86_64.

- **Ubuntu, Debian, Mint and similar:** download [Tide-amd64.deb](https://github.com/yotam1001/tide-music/releases/latest/download/Tide-amd64.deb) and open it to install.
- **Other distributions:** download [Tide-x86_64.AppImage](https://github.com/yotam1001/tide-music/releases/latest/download/Tide-x86_64.AppImage), make it executable, then open it.

Both carry their own playback tools. See the [Linux install guide](docs/INSTALLATION_LINUX.md).

More help: [Account setup](docs/ACCOUNT_SETUP.md) · [Installation](docs/INSTALLATION.md) · [Troubleshooting](docs/TROUBLESHOOTING.md)

## Listen together with Jams

1. Both of you install Tide and connect your own YouTube Music accounts.
2. Play a song, open **Jams**, then **Start Jam → Copy invite**.
3. Your friend pastes the invite into **Jams → Join Jam**.

Guests browse and press **+** to add songs, the host controls playback, and
everyone keeps their own volume. No browser needs to stay open. Jams use a free
shared relay by default, and **Advanced setup** lets you
[host your own](experiments/jam/README.md).

## Privacy

- Sign-in data is encrypted with Windows DPAPI, your Mac login Keychain or your Linux desktop keyring.
- Tide has no account server, no analytics and no automatic crash uploads.
- Jams contact a relay only when you host or join one.
- Never share your cookies or session files with anyone.

[Full privacy details](PRIVACY.md) · [Security policy](SECURITY.md)

## Updates & help

On Windows, open **Settings → Check for updates**. Music keeps playing while the
update downloads, and you click **Restart to update** when you're ready. Your
accounts and preferences carry over. The Linux AppImage updates the same way;
the .deb version downloads the new package for you to install.
On Mac, replace Tide in Applications with the new disk image
([details](docs/INSTALLATION_MACOS.md#updates)).

[Troubleshooting](docs/TROUBLESHOOTING.md) ·
[Report a bug](https://github.com/yotam1001/tide-music/issues/new) ·
[Remove Tide](docs/INSTALLATION.md#remove-tide)

## Contribute

Start from `main` and open your pull request against `main`. See the
[branch guide](CONTRIBUTING.md#which-branch-should-i-use) and the
[developer guide](docs/DEVELOPMENT.md). Maintainers can use the
[launch checklist](docs/BETA_RELEASE.md).

---

<div align="center">
Tide is <a href="LICENSE">MIT licensed</a>. Dependencies keep their own licenses (<a href="THIRD_PARTY_NOTICES.md">third-party notices</a>).<br>
Tide is not affiliated with Google or YouTube.
</div>
