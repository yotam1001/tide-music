# Release readiness

## Stable release automation

Use [the release script](../scripts/release_tide.py) on the signing PC after
the owner approves the version and the shipping changes are on `main`. See
the [release signing guide](RELEASE_SIGNING.md) for invocation and resume steps.

The release PR checks cover Windows and the Jam lab. Mac and Linux Rust and
playback checks run on the feature PRs instead; confirm they passed there. The
script also requires a green Windows run on the current `main` commit before it
merges. Both Mac bundles and the Linux packages are built once, from the release tag.
See [CI](CI.md) for what runs at each stage.
Keep the bundled mpv pin in `packaging/macos/runtime.lock.json` aligned with
the playback smoke job. Stable Windows and Mac packages include Jams.

After merge, the script requires the Windows Release validation job and the
tag's macOS release workflow. It checks the DMG signature gate on both
architectures, compares the uploaded assets to the CI artifacts and verifies
the signed Windows installer. It then checks the public Latest downloads
anonymously. Check the website's Mac buttons separately. They should use
`releases/latest/download/Tide.dmg` and `Tide-Intel.dmg`. Then
[update WinGet](WINGET.md#update-winget-after-a-release).

## Stable 0.1.3 update (2026-10-19)

Version 0.1.3 packages PR #23's reductions in temporary account-response,
thumbnail and playlist rollback allocations. The implementation passed
[Windows CI](https://github.com/yotam1001/tide-music/actions/runs/39199969922),
including source tests, native UI, packaging and actual install/update/remove.
The final versioned candidate must pass the same checks before publication.
Jams remain a separate private experimental preview and are excluded here.

## Stable 0.1.2 update (2026-10-19)

The maintainer requested publication after PR #21 merged. Version 0.1.2 adds
canonical artist pages/top songs and bounded Back navigation, playback loading,
buffering and retry feedback, observed audio format, and retained retry intent.
[PR #21 CI](https://github.com/yotam1001/tide-music/actions/runs/39168100534)
passed source, UI, package and installed lifecycle checks. A live unauthenticated
artist lookup returned 50 top songs and resolved a seed to the same artist ID.
The final versioned candidate must pass its matching CI before publication.

The installed synthetic local benchmark passed six natural transitions and
three skips, with a 75.76 MiB observed process-tree working-set peak. It uses an
explicit null audio output and cannot establish YouTube latency, WASAPI device
compatibility or gaming impact. See [performance scope](PERFORMANCE.md).
Personal-account artist browsing, physical device/game tests and longer session
checks remain distinct. Jams stay excluded; the Chrome companion is unchanged.

## Stable 0.1.1 update (2026-10-18)

The maintainer requested a new stable installer after merging PR #19. Version
0.1.1 adds opt-in background shortcuts, an independent Windows media-key switch,
and recovery when a default audio output returns after output initialization
failure. Existing source, native UI, Windows registration/recovery policy,
packaging and clean install/update/remove checks passed in
[PR #19 CI](https://github.com/yotam1001/tide-music/actions/runs/39143328948).
The final versioned 0.1.1 candidate must pass the same CI and package checks
before publication. This channel decision does not mark physical headset/game
checks, fresh-user onboarding or long-term account continuity as passed. Jams
remain excluded. The Chrome companion is unchanged and remains compatible.

## Stable 0.1.0 history

The maintainer requested stable-channel **0.1.0** on 2026-10-17 so installed
previews can test the public Install and restart flow. It contains the preview 2
feature set with matching stable app/installer metadata. The channel decision
does not mark the outstanding playback, account, device or onboarding checks
below as passed. A short test cannot establish long-term service reliability.

## Latest verified runtime (2026-10-17)

Source `e02e99e`, merged through PR #13 (`ce0d142`), passed both
[push CI](https://github.com/yotam1001/tide-music/actions/runs/39041897082) and
[PR CI](https://github.com/yotam1001/tide-music/actions/runs/39041899612).
This includes workspace/updater/UI tests, strict Clippy, package/privacy checks
and the real Windows installation lifecycle. Actual graphical setup waited for
an installed Tide process to close, updated the owned release, retained the
synthetic Chrome registration, reopened the new player and preserved saved
settings. Installed local-audio UI and registered removal also passed.

Exact-head menu, Account, Settings and updater renders were reviewed in both
themes. The downloaded installer/ZIP passed checksum, allowlist and privacy
validation, and its embedded ZIP matched the separately validated package.
No personal browser, saved account or user installation was used by these tests.
Live updating through the public stable release is the next maintainer test;
the automated graphical update/restart evidence above uses controlled fixtures.

## Public preview decision (2026-10-17)

The maintainer reported a successful installer test and authorized publication of
[v0.1.0-preview.1](https://github.com/yotam1001/tide-music/releases/tag/v0.1.0-preview.1).
This is an unsigned public prerelease, not a stable-release sign-off. The report
does not independently verify every Chrome onboarding or playback step. Broader
fresh-user coverage, physical media keys in games, monitor migration and longer
session life remain separate test items. See the [launch checklist](BETA_RELEASE.md).

The old `v0.1.0-beta.1` draft still contains `f026915` binaries. They lack later UI
and updater work and must not be presented as the latest candidate. Historical
candidate evidence remains in [VALIDATION.md](VALIDATION.md).

## Home relevance correction in preview 2

The maintainer confirmed that Tide uses the intended account profile. The
reported Home regression follows client selection changes: eight shelves,
global unseen-first ranking and shelf/type balancing displaced leading
upstream cards. Preview 2 restores the first three rows and provider order,
then applies only bounded repeat penalties within the leading 48 playable
cards. Regression tests cover original ordering, playlist displacement,
repeated refreshes, new leading cards, malformed inputs and memory bounds.
Provider order is a relevance baseline, not a numeric taste score. The
maintainer still needs to judge the result while listening. This does not
change song-radio generation or send playback-history updates to YouTube.

My Supermix is independently pinned beside Liked Songs in Library. Its on-demand
lookup is bounded, uses the selected account and does not depend on displayed
Home cards. Provider tests cover current mix resolution, malformed/unavailable
responses, wrong-mix rejection, safe track bounds and failure classification.
Native UI coverage checks its click target with no saved playlists/Home cards,
at full/compact/minimum sizes, and disabled behavior while disconnected.

## Broader stable-release gates

The rows below retain their scoped historical live-test evidence; they do not
claim a new authenticated test for every later UI/documentation revision.

On this experimental branch, native Jams are available only in an optional
`experimental-jams` developer build, excluded from the normal package.
Host/join/leave, callback ownership, local volume and paused-queue restoration
have isolated tests. Real two-computer authenticated playback, deployed-relay
and long-session/resource validation remain open. See the
[Jam lab](../experiments/jam/README.md).

| Gate | Required evidence | Current evidence |
| --- | --- | --- |
| Continuous playback | Sustained live playback with natural transitions and repeated skip/pause/seek, without unexplained stops | The e777f29 one-hour run passed 17 natural transitions, radio refills and pause/resume/skip/seek. App and sampler exited zero; all 156 observed helpers ended, with zero sampling races. Playback source is unchanged through 369f8a1. Historical six-hour app behavior passed, but its enclosing supervisor failed; preserve that failure |
| Recovery | Helper loss, stream interruption, bounded stall/retry handling, retained position and pause/seek intent, cancellation | Native fault injection passes these paths. Real service outage recovery and longer live behavior remain to be verified |
| Recommendations | Radio appends and repeatedly refills, advances at EOF, and retries temporary failures without false reconnect | Repeated signed-in refills and a live queue-depletion/EOF probe pass. Temporary content retries preserve request identity; real outage verification remains |
| Resource bounds | Process-tree memory across playback/transitions; helpers end; artwork/metadata/queue remain bounded; acceptable gaming impact | Latest one-hour tree working-set median/p95 70.20/76.81 MiB, transient peak 408.52 MiB; private bytes median/p95 52.54/58.89 MiB, peak 348.70 MiB. Helper cleanup passed. Historical six-hour peak was 457.54 MiB. Gaming impact and extraction peaks remain open |
| UI controls | Actual sliders, volume display, queue drag, modal focus, Escape, media keys and normal close during playback | Eleven focused native checks, queue drag/autoscroll, production broker transport, async-picker EOF/control/close, and fifty Mini/Expand pairs pass. Normal packaged authenticated GUI playback and title-bar close passed with exit zero and nine observed helpers ended. Physical Fn keys with game focus remain unverified |
| Rendered layouts | Full/compact/mini, dark/light, panels, minima, resizing and high DPI all usable | Rendered layouts and new 650 by 420 minimum reviewed. Native synthetic 150%/200% DPI messages, maximize/DPI-change/restore and Mini/Expand fit the monitor work area with audio continuing. Account settings remain reachable by scrolling. Physical monitor migration remains unverified |
| Accounts | Identity changes isolate private state; expiry is actionable; temporary failures do not falsely invalidate verified login; reconnect rarely needed | The completed latest one-hour run and a subsequent current-provider Library check passed with the saved session and no new import. Historical private-Zen sessions passed shorter checks and six-hour playback. Weekly session longevity and direct profile reconnect remain unproven |
| Public login setup | Simple connection using the user's browser, exact selected account, verified native handoff and documented distribution/removal | Both companion packages and native host pass synthetic protocol/package/adoption tests. Actual Zen lookup fails with both GNU and downloaded MSVC hosts despite matching registration and successful direct framing. Actual Chrome local-host check and selected-tab session import passed, followed by an authenticated Tide Library check. Fresh-user Chrome onboarding, Zen lookup and store/signed distribution remain pending |
| Open-source package | Documented fresh installation, license/security/privacy/dependencies, current CI, fresh remote audit and portable validation | Latest e02e99e CI and fresh public-clone privacy audit pass; see the current evidence above. Real clean hosted Windows install/update/remove and downloaded installer/ZIP/companion verification pass. The five historical f026915 draft assets were downloaded back with matching hashes. Interactive GUI setup, signed distribution and the other stable-release gates remain open |

See [VALIDATION.md](VALIDATION.md) for revisions, scope and measurements. Validation
uses transient settings and generic diagnostics. Never publish session values,
signed stream URLs, private library contents or local machine paths. Service
failures must remain actionable, without endless hidden retries.
