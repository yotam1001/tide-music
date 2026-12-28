# Tide 1.0 Launch Posts (Spaced, Non-Spam Schedule)

Three posts across **three different platforms** (only one subreddit), spaced out
across a week so nothing feels spammy. Review and tweak each draft in your own
voice before posting, and double-check community rules right before submitting.

---

## Post 1 — `r/YoutubeMusic`

- **Scheduled reminder:** Tuesday, 2026-12-29 at **16:00 (UTC+2)** *(9:00 AM EST / 2:00 PM UTC — peak US morning + EU afternoon)*
- **Post type:** Image gallery (carousel) + text body
- **Images to attach (in order):**
  1. `docs/readme/app.webp` — Tide 1.0 Home screen
  2. `docs/readme/ram.webp` — 93% less RAM (96 MiB vs. 1,402 MiB in Chrome)
  3. `docs/readme/jams.webp` — Free synced Jams
  4. `docs/readme/mini.webp` — Translucent pinned Mini player over a game
  5. `docs/readme/lyrics.webp` — Word-by-word karaoke lyrics

### Title

> I built Tide 1.0 — a free, native YouTube Music desktop app (~96 MB RAM, free Jams, karaoke lyrics, bit-perfect audio)

### Body

> Got tired of Chrome eating over a gigabyte of RAM just to play YouTube Music in the background, and I really missed having Spotify-style Jams on desktop — so I built **Tide**.
>
> It's a free, open-source, native desktop app (written in Rust, no Electron or hidden browser running behind it) for Windows, Mac, and Linux.
>
> **What it does:**
> - **Lightweight:** Uses ~96 MB RAM during playback (vs. ~1.4 GB for YTM in Chrome on the same PC/track — full test is on the site).
> - **Free Jams:** Start a Jam, copy an invite code, and listen in sync with friends on their own YTM accounts. Everyone keeps their own volume and can queue songs. Free shared relay by default, or self-host your own.
> - **Audio controls:** Bit-perfect exclusive mode (releases your DAC automatically when paused so other apps keep sound), equalizer, crossfade, even volume, output device picker, and sleep timer.
> - **Desktop-first:** Synced word-by-word karaoke lyrics, pinned translucent Mini player (great over games), opt-in Discord activity, global hotkeys, media keys, and dynamic album-art colors.
> - **Private:** No Tide account, no analytics, no telemetry. Your Google sign-in stays encrypted locally on your machine.
>
> Install on Windows via `winget install --id TideMusic.Tide -e` (or Scoop / installer):
> - Website & benchmark: https://tide-music-links.netlify.app
> - GitHub (MIT): https://github.com/yotam1001/tide-music
>
> Happy to answer questions or take feedback — especially on sign-in, song transitions, or anything you'd want added next!

---

## Post 2 — X / YouTube Shorts / Gaming Discord

- **Scheduled reminder:** Thursday, 2026-12-31 at **19:00 (UTC+2)** *(12:00 PM EST — midday gaming/social peak)*
- **Media to attach:**
  - Primary video: `docs/media/tide-promo.mp4` (20-second promo film with sound)
  - Optional follow-up reply images (X thread): `docs/readme/mini.webp` and `docs/readme/ram.webp`

### Caption

> Stop leaving a 1.4 GB Chrome tab open just to listen to music while gaming.
>
> I built **Tide** — a free, native YouTube Music app for Windows, Mac & Linux:
> • **96 MB RAM** (93% less than Chrome)
> • **Pinned translucent Mini player** that floats over borderless games
> • **Free synced Jams** with friends
> • **Karaoke lyrics, EQ & bit-perfect audio**
> • 100% free & open source (no account, no telemetry)
>
> `winget install --id TideMusic.Tide -e`
> https://tide-music-links.netlify.app

---

## Post 3 — Hacker News (`Show HN`)

- **Scheduled reminder:** Monday, 2027-01-04 at **15:30 (UTC+2)** *(8:30 AM EST — peak Monday morning Show HN window, avoiding Jan 1 holiday traffic)*
- **URL to submit:** `https://tide-music-links.netlify.app` (or `https://github.com/yotam1001/tide-music`)
- **Title:** `Show HN: Tide 1.0 – Native YouTube Music desktop player in Rust (~96 MB RAM, free Jams)`

### First Comment (post immediately after submitting)

> Hi HN, I built Tide, a free and open-source (MIT) native desktop client for YouTube Music written in Rust and Slint for Windows, macOS, and Linux.
>
> Most YouTube Music desktop clients wrap the web app in Electron. On my Windows machine, playing a single track in Chrome/YTM took ~1,402 MiB median working set; Tide takes ~96 MiB including its playback helpers, with bounded in-memory thumbnail caching (48 entries, 160px) and no embedded browser kept alive during playback.
>
> A few engineering pieces from getting to 1.0:
> - **Sign-in without keeping a browser running:** Native login spawns an isolated, short-lived WebView helper (WebView2 on Windows, non-persistent WKWebView on macOS, WebKitGTK on Linux), verifies the selected Music profile, seals the session with DPAPI / macOS Keychain / Linux keyring, and tears down the browser process tree immediately.
> - **Audio:** Native mpv playback with bit-perfect exclusive mode that releases the audio device on pause so other apps don't lose sound, plus EQ, crossfade, and real-time FFmpeg `dynaudnorm` normalization.
> - **Latency:** Prefetches the next two queue items, top search result, and first track of an open playlist/album so skips and starts feel snappy despite stream extraction.
> - **Jams:** Free synchronized listening rooms over a lightweight relay (or self-hosted) with capability-based invite codes and no Google credentials touching the relay.
>
> Repo: https://github.com/yotam1001/tide-music
>
> Would love feedback on the architecture, macOS/Linux builds, or edge cases you hit.
