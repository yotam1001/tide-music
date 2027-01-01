# Changelog

## Unreleased

- The lyrics page has a new look in the style of Spicy Lyrics. Words wait a
  little smaller, then swell, rise and glow as they are sung, held words ripple
  letter by letter, and lines blur the further they are from the current one.
- Lyrics: breaks of three seconds or more show three large dots that light up
  one after another until the singing starts again.
- Lyrics: the highlight keeps time with the song instead of trailing it by up to
  a quarter second, and works in lines that wrap.
- Sidebar playlists past the 40th show their covers, and Tide no longer loads
  sidebar covers you have not scrolled to.
- Playlist and album pages have a button that copies their YouTube Music link.
- Skipping to a song Tide is still getting ready stops the old song at once.
  Before, it played on until the new one was ready, and Pause did nothing.
- With crossfade on, Tide no longer looks up each next song twice, so the song
  after it is ready sooner.
- Searching for a song and its artist, such as "one dance drake", puts that song
  first when it is in the results, ahead of covers and the artist's other songs.
- Search finds videos such as live sets, covers and remixes. They appear in All,
  including as the top result, and have their own Videos filter. Before, Tide
  left them out even when they were the best match.
- Show more at the end of a filtered search adds the next results, up to 200.
- In All search results, songs come right after the top result, and songs listed
  with an artist show the artist's name.

## 1.0.3 - 2026-12-29

- Windows: if the Microsoft Edge WebView2 Runtime is missing, Tide now says so
  and points to the browser companion. Before, an empty sign-in window opened
  and closed by itself.

## 1.0.2 - 2026-12-28

- Windows: sign-ins made in Tide's Google window should no longer expire within
  hours. If yours keeps expiring, sign in once more after updating.
- The song you left off on starts much faster when you press Play after opening
  Tide. Tide gets it ready once, shortly after launch.
- Linux: the browser companion and Zen can connect your account, and Settings
  lists PipeWire and PulseAudio outputs.
- Linux: a cover that arrives late no longer resets the desktop's song position.
- Windows: the tray icon brings a maximized window to the front without
  shrinking it.
- Mac: Mini player in the Dock menu shows Tide when it is hidden, and Help opens
  the guide.
- Long playlists with Hebrew, Cyrillic or Japanese titles load.
- Searching again while a search is loading no longer freezes the window.
- Tide keeps a sign-in YouTube renewed while a crossfade or a Jam was ending.
- Artists, moods, Library sections and pages you click while something else is
  loading now open instead of being ignored.
- Songs in All search results have a working menu and artist link, and the arrow
  keys reach songs you played from search before.
- Messages such as "Queue limit reached" are visible again.
- Jam guests can change their own appearance and window settings.
- If you press Play while Tide is still connecting to your account at startup,
  the song starts as soon as Tide is connected. Before, the press was lost and
  Tide showed an error.
- With many playlists, Tide is ready to play sooner after it opens. It no longer
  waits for your whole library to load first.
- Large playlists and Liked Songs show their first songs right away and add the
  rest when they have loaded. Before, the page stayed empty until every song had
  arrived. If the connection drops, the first songs stay and Tide offers a retry.
- Jams: guests hear the host's skips, seeks and pauses sooner, most of all on
  slow connections.
- Jams survive short connection drops. The host's room stays open for almost two
  minutes and guests keep their place for 30 seconds, instead of the Jam ending
  after a few failed attempts.
- Playing a song Tide had not prepared, right after one it had, starts over a
  second sooner. Its first try always failed before.
- Going back to a song you played recently, or clicking it again, starts almost
  at once. Tide used to look its stream up again unless it had prepared it.
- Covers on screen load before ones you have scrolled past, and they come back
  by themselves after the connection has been down.
- The first search suggestions, Home and Explore load sooner after Tide has been
  idle.
- Tide uses much less processor time when hidden in the tray, while the queue or
  Now Playing is open, on the lyrics page and behind other apps.
- The first time it opens, Tide offers to show what you play on Discord. This
  stays off unless you turn it on.
- Tide's list of trusted security certificates is up to date.

## 1.0.0 - 2026-12-22

- Tide has a new look. Home, Library, artist pages, Jams and Settings are
  redesigned, with larger covers and simpler controls.
- Pages, the player and Now Playing take the colour of the playing cover, and
  fade from one song's colour to the next. To colour the whole window too, turn on
  Settings > Appearance > **Colour the whole window**.
- Home opens with My Supermix beside your playlists.
- My Supermix and Liked Songs are the first covers in your Library, and
  search, sort and view controls share one row.
- Artist pages show popular songs in two columns on wide windows.
- Page headers scroll away with the page, so lists get the full height. The
  playlist header no longer jumps when you start scrolling.
- Settings is a full page with a live preview of crossfade, equalizer and colours.
- The seek bar spans the whole window and moves smoothly.
- Skipping twice in a row is faster: Tide gets the next two songs ready.
- Covers are sharper and stay in place while you scroll. Up Next on Now
  Playing always shows its covers.
- Each page shows a loading outline in its own shape, and covers that fail to
  download are tried again.
- Tide saves every sign-in renewal YouTube sends while it prepares or plays a
  song. Some were lost before, for example when you closed Tide.
- After a crash, Tide removes its temporary sign-in files the next time it starts.
- Tide for Mac is ready for everyday use:
  - Songs play on the Mac again. Signed-in playback now ships the same Deno runtime as Windows, which yt-dlp needs for YouTube's stream challenges, and audio reaches the speakers on current macOS. Before, mpv's CoreAudio output rejected YouTube's audio format.
  - Family Link and other supervised Google accounts can sign in from Tide's own sign-in window, as on Windows. The window always fits above the Dock, can be resized, and Return connects.
  - Already signed in to YouTube Music in Zen? **Account → Zen browser → Connect** uses that session in one click, even while Zen is open. This works on Windows too.
  - Install with one Terminal command, without the Gatekeeper "Not Opened" block. Tide then updates itself: it downloads, verifies and replaces itself, then reopens, without asking you to approve it again or to re-enter your Mac password for the Keychain.
  - Four-finger swipes between Spaces no longer flash a black strip at the bottom of the window.

## 0.4.43 - 2026-12-22

- Songs you are likely to play next start much sooner. As well as the
  next song in the queue, Tide now gets the top search result and the first song
  of an open playlist, album or artist ready before you press play. Other songs
  take as long as before.
- Going back to a recent song no longer looks it up again.
- The gap between songs in the queue and the wait after a skip are shorter.
- Search, Home and library pages load faster. Tide keeps its YouTube Music
  helper ready for up to three minutes instead of starting it for every request.
- Tide now runs on Linux (x86_64) as a preview, with the same player, Library, Mini player, lyrics, Jams, Discord status and in-app updates as Windows:
  - On Debian, Ubuntu, Linux Mint and similar, install the **.deb** package. On other distributions, use the **AppImage**, which needs no installation.
  - Media keys and your desktop's media controls (MPRIS) show the song and artwork and control playback.
  - The tray icon has the same menu as on Windows, and **Keep playing when I close Tide** hides Tide to it.
  - The Mini player stays on top with adjustable opacity, and global shortcuts work on X11 and through the desktop's shortcut portal on Wayland.
  - Sign-in keys are stored in your desktop keyring. **Sign in with Google** uses WebKitGTK, and the browser companion works with Chrome, Edge, Brave, Chromium and Firefox.
  - In the AppImage, **Check for updates** downloads the new version, checks its publisher signature, replaces this copy and restarts Tide. In the .deb version it downloads the new package in your browser for you to install.

## 0.4.42 - 2026-12-22

- Updates are easier to spot. When a new version is out, an **Update** button
  appears at the top of the window, next to Settings. It shows the download
  progress, then offers to restart Tide.
- The Mac version is back in step with Windows. It includes the 0.4.41 changes:
  other apps keep their sound while bit-perfect output is paused, and Tide uses
  less CPU in the background.
- The Windows installer now installs directly instead of running a hidden
  PowerShell script, a pattern that made Microsoft Defender flag some
  installers as a virus by mistake.
- The privacy policy explains in more detail what Tide stores and which
  services it connects to.

## 0.4.41 - 2026-12-18

- Bit-perfect output no longer blocks other apps while Tide is paused. Tide
  gives the speakers back as soon as you pause, so YouTube, Instagram and
  games in Chrome play sound again, and takes them back when you press play.
- Tide uses less than half as much CPU while music plays in the background.
  It checks the song's progress less often, stops redrawing the player while
  minimized or in the tray, and rests the playing-song level bars when another
  app is in front. Jams keep their precise timing.

## 0.4.40 - 2026-12-06

- In bit-perfect mode the full player's mute button is now greyed out, as in
  the mini player, because your device sets the volume.
- The seek and volume sliders show the same focus ring as the rest of Tide in
  dark mode.
- Like and Dislike sit right beside the song details when the artist name is
  longer than the title.

## 0.4.39 - 2026-12-04

- A new Tide logo: a cream disc split by a breaking wave, used for the app icon.
- You can switch to another playlist, Liked Songs or My Supermix while one is
  still loading. Tide drops the unfinished page and opens the one you picked.
- The background glow follows the song that's playing, including on playlist
  pages, so it changes colour with every new song.
- Songs you played from search come back with one press. Click the empty
  search box to see them under **Played from search**, and matching ones appear
  at the top of the search suggestions as you type. **Clear** removes them
  along with your recent searches.

## 0.4.38 - 2026-11-24

- Songs play again. YouTube changed its player on 2026-11-24 and the bundled
  yt-dlp could no longer solve its stream challenges, so Tide now ships
  yt-dlp 2026.11.23.
- Starting a Jam right after opening Tide works again. Tide now resumes the
  song it restored and shares it, instead of asking you to press play first.

## 0.4.37 - 2026-11-24

- Polished Jams, song menus, Add to playlist, the updater, the queue, the mini player and error messages:
  - Jams: the screen lines up with the narrow sidebar and stacks Start and Join in small windows. It shows song times, marks you as Host, asks before removing a listener, and has a "New listeners can join" switch. Guests in small windows now see the shared queue.
  - Song menus have their own icon per action, keep Remove apart in red, and add **Go to artist** and **Copy song link**. They open upward when they would run under the player bar.
  - **Add to playlist** is a floating card with **New playlist**, which creates the playlist and saves the song to it.
  - The update window names the version you're moving to, shows the download size and has a **What's new** link.
  - Liking or disliking a song shows a confirmation with **Undo**. An active dislike is no longer shown in red.
  - The queue has a **Queue | Related** switch, and the Autoplay switch sits on the Autoplay section.
  - A song that can't play says "Couldn't play" in the player, including the mini player, and can't be scrubbed.
  - The mini player has a one-click button back to the full window and a working mute button.

## 0.4.36 - 2026-11-23

- Refined the Settings window:
  - Narrow windows show the categories as a compact icon rail on the left, like the main window, instead of a scrolling tab strip. All six fit at the smallest window size.
  - Setting groups stand out more clearly from the page in both themes, rows highlight under the pointer, and long pages show a slim scrollbar, a soft fade while more is below and a line under the title once you scroll.
  - Keyboard shortcuts appear as separate keys (Ctrl, Alt, P). Recording shows a clear prompt with a Cancel button, and a set shortcut has a Clear button.
  - About lists what's new in your version, Report a problem, Source code, Privacy and Third-party notices. They open in your browser only when you click them.
  - Theme previews are larger and drawn with Tide's real colours, and the mini player opacity setting shows a live preview.
  - A connected account shows your playlists, Liked Songs, recommendations and listening history, each a click away.
  - The sidebar shows your Tide version and whether an update is waiting; clicking it opens About.
  - Keyboard: Tab stays inside Settings while it is open, and the Up and Down arrows move between categories.

## 0.4.35 - 2026-11-23

- Redesigned Settings as one centred window in place of the separate Settings and Account drawers. A sidebar shows your account at the top, then Playback, Audio, Appearance, Controls and About, each with its own coloured icon. Narrow windows show the categories as tabs.
  - Settings are grouped into cards with clearer descriptions, and nothing is hidden under **Advanced** any more.
  - Choose Dark, Light or your system theme from preview cards, pick crossfade length and volume step with segmented controls, and see each equalizer preset's curve.
  - Keyboard shortcuts appear inline on the Controls page. Version, update checks and the crash log are on the About page.

## 0.4.34 - 2026-11-23

- Browse playlists and Liked Songs beyond 2,000 entries. Shuffle draws from the entire collection and keeps up to 2,000 playable tracks in the queue.
- Fixed crossfade edge cases (#150, #151):
  - Volume changes and muting during a crossfade now apply to the incoming track as well and persist after handoff.
  - Clearing the queue or pressing Stop during a crossfade now stops and retires the incoming track immediately and restores normal gain for the next session.
- Fixed an audio settings error when enabling bit-perfect playback with song fades enabled.
- Start Radio keeps the existing queue when no usable recommendations are available.
- Improved queue filtering, shuffle availability, and now-playing indicators.
- Fixed Windows mini-player pinning so it preserves the main window stacking order.

## 0.4.33 - 2026-11-20

- Fixed search results overlapping under the Top result card in the **All** search view.
- Fixed playback handoff edge cases (#170):
  - Expired sleep timers now clear while idle instead of pausing the next playback session.
  - Removing the currently playing song from the queue now stops it cleanly when the next song fails to load.
  - Crossfade now validates the planned target and standby track before every promotion.

## 0.4.32 - 2026-11-19

- Improved YouTube Music sign-in on Mac, including accounts managed by Google
  Family Link (#168):
  - Tide detects when Google blocks sign-in in the embedded Mac sign-in window
    and automatically opens the built-in **Browser Companion** setup so you can
    connect directly from Chrome, Edge, Brave, Arc, Firefox or Zen.
  - Hardened the Mac sign-in window's navigation, popup, cookie scoping and
    cancel cleanup behavior.
  - **Import headers file** now accepts **Copy as cURL** from Safari, Chrome,
    Edge, Brave, Arc, Firefox and Zen, and verifies the imported session before
    replacing an existing account.
  - Fixed Zen browser profile detection on Mac.
- Audio settings now show **System default** as the default output label on both
  Windows and Mac (#166).
- Failed release checks now leave the checkout ready for retry. Thanks to
  @jay23606 for the fix and regression test (#164).

## 0.4.31 - 2026-11-18

- Jams are back. A packaging mistake in 0.4.26 left Jams out of the Windows
  app, so the **Jams** button below **Library** disappeared for 0.4.26 to
  0.4.30. Update to get it back. Jams are now in the Mac app as well.

## 0.4.30 - 2026-11-18

- The song menu ("…" or right-click) no longer closes by itself when a
  song's cover finishes loading. It still closes when the row switches to a
  different song, including on Home shelves. Thanks to @bfs2021 for the fix
  (#140).

## 0.4.29 - 2026-11-17

- Earbud buttons, keyboard media keys and four-finger touchpad swipes now skip
  songs while Tide is minimized or in the background on Windows. Tide's audio
  helper had been registering a second Windows media session that took those
  presses and could not skip.
- A smaller mini player: click the size button in the mini player once for a
  one-row player about half as wide, and again to return to the full window.
- Fix "Tide is damaged and can't be opened" on Mac. Packaging wrote files
  into the app after signing it, which broke its signature. CI now checks both DMGs the way a
  browser download opens them.
- Restore automatic Mac update checks and open the matching disk image for
  the offered version. Updates still replace Tide in Applications.
- Let Tide own the Mac Now Playing session and keep the menu bar item
  available between track and playback changes. AirPods, physical media
  keys and the Finder first-launch flow still need hardware validation.
- Verify the standalone Mac developer build and both stable bundles in CI.
  Stable Mac bundles exclude the experimental Jam client.

## 0.4.28 - macOS preview

- Open the Intel disk image when checking for a stable update in the Intel build.
- Host or join Jams from both Mac builds using the same invite and shared queue
  as Windows. Jams only connect when you host or join.
- Clarify which Mac installer to use and how to open the preview for the first time.

## 0.4.27 - 2026-11-17

- **Tide for Mac (preview).** A native Mac build for macOS 14 Sonoma and
  later, on Apple Silicon and Intel. Download Tide.dmg and drag Tide into
  Applications. It is not signed by Apple yet, so the first launch needs
  Control-click → Open (or Open Anyway in Privacy & Security on macOS 15+).
  This first Mac build has only been tested on GitHub's Mac build machines,
  not on a physical Mac, so please report anything that breaks.
  - Control Center, the lock screen, media keys and AirPods show and control
    the playing song.
  - A native menu bar with ⌘ shortcuts, a Dock menu, and an optional menu bar
    icon (Settings → Advanced → Show Tide in the menu bar).
  - Closing the window keeps the music playing; click the Dock icon to come
    back and press ⌘Q to quit.
  - Native Google sign-in, with the session encrypted and its key kept in your
    login Keychain.
  - Optional banners when the song changes, and a pinned Mini player that
    floats over every Space and full-screen app.
- **Trackpad swipes.** Swipe two fingers right on the player bar or Mini
  player for the next song, or left for the previous one. Each swipe skips
  once. On Windows 11, Settings → Advanced → Set up four-finger swipes… opens
  touchpad settings so four-finger swipes can skip songs from anywhere.

## 0.4.26 - 2026-11-16

- Library lists now hold up to 1,000 saved albums, artists, history items
  and playlists instead of stopping at 200.
- If Tide closed unexpectedly, the next launch shows a small notice with an
  Open crash log button. The log can also be opened any time from
  Settings → Advanced, and the bug report form now asks for it.
- A one-time note asking you to star Tide on GitHub, shown after a few
  launches. It never comes back once dismissed.

## 0.4.25 - 2026-11-14

- Songs start faster when they weren't ready in advance: skipping twice
  quickly now plays in about 3.6 s instead of about 4.4 s. Tide installs
  yt-dlp's unpacked build, which starts about 0.7 s sooner on every song, and a
  song that was already being prepared is no longer prepared a second time.
- Fix playlist and album covers on Home jittering: the sharper covers no
  longer push each other out of memory several times a second.
- Opening a page while another one is still loading now opens it next
  instead of ignoring the click.
- Home loads its "Based on your recent listening" shelf alongside the rest of
  Home, and covers download three at a time.

## 0.4.24 - 2026-11-13

- A redesigned full-screen interface. Home has mood chips that open YouTube
  Music's own mood pages, a Jump back in row, square Quick picks and
  sideways-paging shelves; Search opens on recent searches and genres; playlist
  and album pages have a large header with total running time.
- Save someone else's playlist, or any album, to your library.
- Library sections can be searched and sorted, and say whether they are
  loading, empty, or not loaded yet.
- Now Playing shows the cover, details, lyrics and Up next side by side, with
  Like and Dislike, on a still background (no more blocky moving backdrop).
- Reorder the queue from the keyboard with Move up and Move down.
- Tide opens maximized; compact mode and the mini player return to the window
  you had. Fixed the window drawing in only its top half for accounts with no
  saved playlists.
- Fix playback failing for every song on free accounts.
- Fix a crash when scrolling recaps and YouTube-generated mixes, and stop
  artwork flickering while lists refresh. Crashes are now logged locally.

## 0.4.23 - 2026-11-12

- Fix songs failing to play for signed-in accounts without YouTube Premium:
  Tide now ships yt-dlp 2026.10.26, which replaces a YouTube client that
  stopped returning playable audio.
- When a song can't play, the message now says why (sign-in needed,
  unavailable, no playable stream) with a short code to quote in bug reports.
- Search suggestions and recent searches open directly under the search field
  instead of floating mid-window, with left-aligned rows.

## 0.4.22 - 2026-11-12

- Update checks no longer use the GitHub API, so "GitHub's update limit was
  reached" stops appearing: Tide reads the latest release's signed update file
  directly and verifies it before offering anything.
- The automatic check on startup runs at most once every six hours; Check for
  updates still works any time.

## 0.4.21 - 2026-11-11

- Add Bit-perfect output in Settings → Audio: exclusive device access with no
  processing and Tide's volume at 100%, so the decoded stream reaches your
  device or DAC unchanged.
- Add true crossfade (3–12 s) in Settings → Audio: the next song starts under
  the end of the current one, using a second short-lived player while they
  overlap.
- Autoplay after a playlist or Liked Songs blends that playlist's radio with the
  last song's Up next, like YouTube Music continuing a playlist.
- Home's recent-listening shelf mixes three recent songs, at most two songs per
  artist, and sits below YouTube Music's first two shelves.
- Home scrolls as one page; playlist headers collapse to a compact bar while
  you scroll.
- The sidebar shows your own playlists first, with covers, and leaves Blends,
  mixes and system lists to the Library page.
- A new update dialog, sharper Now Playing artwork and generated covers for
  songs and playlists without artwork.
- Smoother karaoke that glides through each word, breathing dots during
  instrumental breaks, and a lighter lyrics background.

- Add equalizer presets in Settings → Audio: Bass boost, Bass reducer, Treble
  boost, Vocal and Loudness. Boosting presets lower the level first to avoid
  distortion, and work together with Even volume.
- Add Fade between songs in Settings → Audio: each song eases in over 2.5 s and
  out over its last 4 s instead of cutting. Off by default.
- Add a sleep timer to Now Playing: 15, 30, 45 or 60 minutes, or the end of the
  current song.

## 0.4.19 - 2026-11-11

- Autoplay continues with YouTube Music's personalized Up next from the last song
  you picked, skipping songs already queued or played, instead of song radio.
- Home reads more shelves, rotates each one on refresh, moves Listen again below
  discovery shelves and adds a "Because you played" shelf from recent listening.
- Search opens on All, YouTube Music's mixed results by section, with a Top result.
- Playlists and albums get a numbered track table with an album column and round
  Play and Shuffle buttons.
- Sidebar with your playlists, a time-of-day greeting and quick tiles on Home,
  pill filters, sliding Settings and Account sheets and an Animations switch.
- Now Playing shows a live lyrics preview over a slowly drifting blurred cover.
- Like and Dislike sit beside the song title; larger Home and library tiles.
- Right-to-left titles stay inside the player bar; restore recent searches.

## 0.4.18 - 2026-11-11

- Give the interface depth: one theme palette, a raised content panel and a glow
  tinted by the current artwork, also behind the player.
- Show gradient art for songs without covers and level bars on the playing song.
- Lift tile covers and reveal a play badge on hover; right-click a song for its menu.
- Add a rounded search field with recent searches, large headers for Liked Songs
  and song radio, a Now Playing view from the player cover, and page fades.
- Remove the Open audio file action.

## 0.4.14 - 2026-11-05

- Refresh Home and playlist layouts with larger covers and more legible track rows.
- Improve discovery and playlist management.
- Add full-screen karaoke with word timing where available and improve timed lyric lookup.
- Seed autoplay from the last manually queued song and filter disliked radio tracks.

## 0.4.13 — 2026-11-04

- Redesign navigation and the player bar while retaining Tide's logo and colors.
- Add temporary native Google sign-in with explicit Music profile selection,
  encrypted session storage and browser-companion fallback.
- Browse saved albums, artists and listening history directly in Library.
- Search songs, albums, artists and playlists using YouTube Music results.
- Add taskbar preview transport, tray controls and memory-only Windows media artwork.
- Keep the queue vertical and move secondary footer actions into More.

## 0.3.0 — 2026-10-22

- Add Like/Dislike controls, including clearing a rating, for the selected account.
- Save songs to owned playlists and remove exact entries without changing the queue.
- Match the playlist chooser to Library rows, with viewport-loaded covers using
  the existing bounded memory cache.
- Add optional listening-history feedback based on actual playback, off by default.
- Move Jams below Library in the left navigation.
- Keep feedback requests bounded and account-bound; uncertain writes are not retried.

## 0.2.0 — 2026-10-22

- Include synchronized Jams in the normal Windows installer with guest queue requests.
- Add a shared free relay and Advanced setup for self-hosted relays.
- Clarify Jam controls and preserve local playback when the host ends a room.
- Validate the installed player, clean Windows install/update/removal, native UI
  and queue continuation before publishing the stable installer.

## 0.1.3 — 2026-10-19

- Match the setup executable's Windows file/product versions to the app release.
- Reduce transient RAM allocations when loading account results, generating
  album thumbnails and replacing playlists, preserving queue rollback and art quality.

## 0.1.2 — 2026-10-19

- Open artist names from the player, queue, search and Home to browse YouTube
  Music top songs, with Play, Shuffle, queue actions and Back navigation.
- Show loading, buffering and bounded retry feedback in the player, along with
  the observed audio codec, approximate bitrate and sample rate when available.
- Preserve specific audio-output recovery guidance and position/pause intent
  when retrying playback.
- Check muted local transitions, skips, process-tree memory and observed helper
  cleanup in the hosted Windows installer test.

## 0.1.1 — 2026-10-18

- Add opt-in Windows global shortcuts for play/pause, next and previous in
  Settings, with conflict detection, transactional changes and no keyboard hooks.
- Allow Windows media controls to be disabled independently of custom shortcuts.
- Follow the shared Windows default audio output and retry the current song after
  an audio-output failure when a default output returns, preserving position and
  pause intent. Hardware/game-focus checks remain pending.

- Publish matching app and installer version 0.1.1 on the stable update channel.

## 0.1.0 — 2026-10-17

- Publish the preview 2 feature set on the stable update channel at the
  maintainer's request, allowing installed previews to test Install and restart.
- Match the Cargo, app, installer and GitHub release version as 0.1.0.
- Keep the existing updater validation, audio engine and account handling.
  Outstanding device and long-term checks remain in the release-readiness notes.

## 0.1.0-preview.2 — 2026-10-17

- Pin My Supermix beside Liked Songs in Library, resolving the connected
  account's mix on demand even when it is absent from Home's displayed cards.
- Restore the leading YouTube Music Home rows and their original order, instead
  of balancing unrelated shelves and forcing equal song/playlist exposure.
- Keep refresh variety close to the leading recommendations, with a bounded
  repeat penalty rather than exhausting every unseen suggestion first.

## 0.1.0-preview.1 — 2026-10-17

Tide is a Windows preview. A stable release is pending the checks in
[release readiness](docs/RELEASE_READINESS.md).

- Native audio playback with playlist queues, drag reordering, shuffle, and
  recommendation continuation.
- Full, compact, and mini interfaces with separate appearance settings.
- Locally encrypted account imports and persistence of updated playback cookies.
- Prepared next-song handoffs and retries for temporary content failures.
- Windows media controls and asynchronous file selection that keeps playback
  and queue processing running.
- Account help opens in the Windows default browser; automatic cross-browser
  session transfer remains pending.
- Application shutdown explicitly joins the playback worker before returning.
- Window fitting for changes in display scale and player mode.
- Automated Windows preview packaging with checksums and dependency notices.
- Theme-matched song menus, a visible Account entry, a direct theme switch,
  and removal of the routine Playing status strip.
- Published-stable update checks and verified install/restart, with optional
  startup checking. Preview releases still need manual installer updates.
- Smaller development compiler output and guarded local builds; build caches
  and toolchains are rejected by the installer package gate.
- User-first installation, Chrome connection, everyday-use and troubleshooting
  guides, with contributor and release instructions kept separately.

Known limitations and the scope of completed tests are documented in
[validation](docs/VALIDATION.md). Session longevity, game-focused physical media
keys, and remaining release gates must be verified before a stable release.
