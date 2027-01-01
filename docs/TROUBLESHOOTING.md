# Get help with Tide

Start with the app version under **Settings → About Tide** (scroll if needed)
and the exact error message. If the app cannot open, give the installer release.
Use downloads from the [official repository](https://github.com/yotam1001/tide-music/releases).
The current public installers (`TideSetup.exe` for Windows, `Tide.dmg` / `Tide-Intel.dmg` for macOS) are in the
[latest release](https://github.com/yotam1001/tide-music/releases/latest).

## Installation and opening

| Problem | Next step |
| --- | --- |
| I cannot find a public download | Open the latest release above, expand Assets and choose **TideSetup.exe** (Windows) or **Tide.dmg** / **Tide-Intel.dmg** (macOS). Source code ZIPs are not installers. |
| I cannot find Tide after installing | Open Start and search **Tide**. Confirm setup reached its completion screen; merely downloading the EXE does not install it. |
| Windows blocked the installer | Check the repository source and record the exact message. Do not disable protections or device policies. Report the block. |
| Setup failed during downloads | Check your connection and free disk space, close Tide, and use **Try again**. Keep the error text if it fails again. |
| Setup says Tide is still running | Close its windows and finish or cancel companion imports. Setup deliberately does not kill running processes. |
| Browser helper registration conflicts | Use matching app/extension packages and the actual extension ID. Report the conflict; do not edit the registry to force it. |

### Setup is flagged by Microsoft Defender

New, unsigned releases have no download history yet, so Defender's automatic
checks sometimes flag `TideSetup.exe` even when it is the genuine file. Do not
turn off Defender or add exclusions. Instead:

1. Download only from the [latest release](https://github.com/yotam1001/tide-music/releases/latest)
   and compare the file's SHA-256 (`Get-FileHash TideSetup.exe` in PowerShell)
   with `SHA256SUMS.txt` in the same release.
2. Note the threat name under **Windows Security → Virus & threat protection →
   Protection history**, then [open an issue](https://github.com/yotam1001/tide-music/issues)
   with that name, the release version and the hash. Maintainers submit the file
   to Microsoft for review; detections are usually cleared within a few days.

## Connecting your account

Use **Sign in with Google** in Tide; the [account guide](ACCOUNT_SETUP.md) has the
steps. The [browser companion](BROWSER_COMPANION_BETA.md) and the other
[advanced imports](ACCOUNT_SETUP_ADVANCED.md) are fallbacks for when Google
refuses that window.

| Problem | Next step |
| --- | --- |
| Tide says the WebView2 Runtime is missing (Windows) | Install it from <https://developer.microsoft.com/microsoft-edge/webview2/>, then sign in again. Your default browser makes no difference. |
| The sign-in window closes or stays empty | Update Tide and try again. If it returns, report it with your Windows, macOS or Linux version. |
| Google refuses to sign in inside the window | This is common with Family Link and other supervised accounts. Follow [that section](ACCOUNT_SETUP.md#family-link-and-supervised-accounts-macos-and-windows) of the account guide. |
| Tide shows the wrong account | Sign in again, and choose the profile that owns your playlists before **Connect this profile**. |
| Account data is missing after connecting | Refresh Library, then close and reopen Tide. |
| Reconnect is requested repeatedly | Update Tide and sign in once more. If it returns, report how long the sign-in lasted and the exact message. |

With the browser companion:

| Problem | Next step |
| --- | --- |
| Extension folder is invalid | Extract the Chromium ZIP. Select the folder containing `manifest.json` directly. |
| Check local connection fails | Rerun Tide setup with the Chrome checkbox and the exact ID from `chrome://extensions`. |
| No session was imported | Open Music Home, arm **Import selected tab**, close the popup and click Library within two minutes. |

## Playback and the window

- **No sound:** check Tide's pause state, its volume, your system volume mixer
  and the selected output device under **Settings → Audio** (try switching back
  to **System default** or turning off bit-perfect output if another app holds
  the device).
- **A song will not load:** check the account state and try another song. Some
  content or formats may be unavailable through the unofficial integration.
- **Music stops when the queue ends:** open Queue and check Autoplay. Related
  recommendations require a working account connection.
- **Delay between songs:** the next address is prepared when possible, but
  network/extraction startup can still leave a gap. Record whether it happens
  on manual skips, natural transitions or both.
- **Transparent/blank window or frozen labels:** report the app version and
  whether minimizing, restoring or resizing changes it. These should be treated
  as rendering bugs, not normal behavior.
- **Media/Fn keys do not respond:** use Tide's controls and report the keyboard,
  Windows version and whether a game had focus. Hardware behavior remains a
  manual test item.

### Error codes

Some playback errors end with a short code in brackets. Include it when you
report a problem.

| Code | Meaning | What to do |
| --- | --- | --- |
| `[sign-in]` | YouTube wants your sign-in confirmed for this song. | Reconnect in **Account**, then retry. |
| `[unavailable]` | The song may be removed, private or blocked in your region. | Choose another version or song. |
| `[no-stream]` | YouTube offered no stream Tide can play. | Check for a Tide update, then retry. |
| `[extractor]` | YouTube still refused the song after two retries. | Check your connection and for a Tide update, then retry. |

## Updates and disk space

**Setup says "This directory is not an owned Tide installation":** a first
Windows install by an older setup was cut off (setup was closed or the PC lost power)
and left files behind. Newer setups clean up after themselves. To fix an old
one, check that `%LOCALAPPDATA%\Programs\Tide` holds only a `releases` folder and
an optional `.tide-install.lock` file, delete that `Tide` folder, and run setup
again. Your account and preferences are stored elsewhere and are kept.

The in-app updater checks published **stable** releases only. It is normal not
to see an update for a draft or a newer beta. Update previews with their newer
installer; update unpacked extension files separately.

Installed Tide does not create a Rust `target` folder. If you built the source,
compiler output belongs to your development checkout, not the installed player.
Use the guarded workflow in [Development](DEVELOPMENT.md). Do not delete account
folders to clear build output.

## Report a bug safely

Open an [issue](https://github.com/yotam1001/tide-music/issues/new) with:

- Tide version and operating system version.
- The exact error and the steps that caused it.
- Expected and actual behavior.
- Browser/version for connection problems; manual skip versus natural transition
  for playback problems.

Never include cookies, request headers, session files, signed media URLs or
developer-tools screenshots containing them. Review screenshots for account names
and private library information. Security reports belong in [SECURITY.md](../SECURITY.md).
