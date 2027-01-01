# CI and release validation

## Why it used to take longer

In the successful second attempt of [the 0.4.3 candidate](https://github.com/yotam1001/tide-music/actions/runs/40403121869), Windows checks took 16m28s, packaging took 5m23s, and installed-app validation took 2m43s. Those jobs ran serially. The installer/browser artifact uploads themselves took about four seconds. A script-fixture failure required repeating the entire Windows checks job.

Stable app defaults include `jams`, which includes `experimental-jams`. The old separate native-Jam job therefore repeated the app test suite and Clippy using the same effective features.

The generated native interface was also included separately by the player and nine integration-test executables. Those consumers now import one shared UI library, compiling the generated Rust once per build profile instead of compiling a copy into each test. Existing player unit tests and UI integration tests still run; the new bindings-only library does not create an additional empty test harness.

## Current pipeline

```mermaid
flowchart LR
  A[Feature PR: scripts, Windows and Linux tests, Clippy, Linux playback] --> B[Merge to main: native Jam probes]
  B --> R[Release PR merge: build installer]
  R --> D[Real install, update, reopen, playback, removal]
  D --> G[Release validation]
  G --> M[Release tag: build and verify both Mac DMGs and the Linux packages]
```

- Scripts, provider tests, privacy scanning and browser tests run separately from Rust. A failure can be retried without rebuilding Rust.
- Each check runs at one stage. The full workspace suite and Clippy run on the PR with native Jams enabled and are not repeated after merge. Private-input cancellation, dependency isolation and callback ownership probes run after feature merges to `main`.
- A release merge only builds the installer and runs the real installed-app test. `release_tide.py` refuses to merge the release PR until the Windows run on the current `main` commit is green.
- Pull requests do not test the Mac. Start **macOS checks** (and **macOS bundle** for packaging changes) by hand once in a while, ideally before a release. The release tag always builds and verifies both DMGs, so a Mac build failure can first appear there, while the release is still a draft. If GitHub cancels a job after 15 minutes with "not acquired by Runner", it had no free Mac: rerun it.
- PRs build the Linux packages, and install the `.deb` on clean Ubuntu and Debian systems, only when Linux packaging files change (`linux-package.yml`). The release tag always builds both packages and installs the `.deb` once.
- On Windows and Linux, Clippy and the tests are separate parallel jobs, because neither can reuse the other's build.
- After a feature merge, Clippy, the private-input probe, and the Jam isolation and ownership checks run side by side on `main`. The first two save the caches that PRs read, so they must build with the same commands as the PR jobs.
- Linux Rust and playback checks run on feature PRs, limited to code that differs on Linux. Release PRs and changes to Markdown, `docs/` or `video/` skip them. Confirm they passed on the PRs being shipped.
- Interface tests share one program, `cargo test -p tide-music --test ui`. Animations follow a clock the test moves (`tests/ui/support.rs`), never real sleeps. `lyrics_effects` stays separate because it measures the memory of its whole process.
- The Homebrew developer build and the audit of published Mac downloads run only when **macOS checks** is started manually.
- **Mobile iOS** runs when `feat/mobile` changes under `mobile/`, or by hand, never on pull requests. Side by side, it plays test tones and opens the app in a simulator, and builds an unsigned IPA.
- **Mobile Android** tests the phone app and builds its unsigned release APK on pushes to `feat/mobile` and `mobile/fixes-*`, never on pull requests. Sign the artifact locally with `mobile/scripts/sign-android.sh`.
- The standalone relay/container/native-clock jobs remain in the Jam workflow.
- PR commits run once through `pull_request`; branch pushes and tags do not trigger duplicate checks. Main pushes and explicit manual dispatch remain supported.
- New commits cancel obsolete runs of the same workflow/PR. **Windows checks** runs on `main` are never cancelled, because a release needs the run of its exact commit.
- Screenshot/evidence artifact names include the attempt number. Retrying packaging replaces only its generated CI archives, retaining their names for downstream installation checks.

Publication requires successful **Release validation**, successful applicable Jam workflow jobs, exact source/artifact matching, package/privacy checks and publisher-signature verification. Signing remains local to the maintainer; no publisher private key is placed in Actions. Published installers and tags are not overwritten by CI artifact replacement.

## Tests with a track record

Between 25 November and 25 December 2026 these caught a real mistake, and the code was changed because of them. Keep them, even when they are inconvenient:

- `native_audio_preferences_probe`: an mpv version that rejects Tide's audio filter, and a missed fade step reported as an audio error.
- `song_menu_ignores_artwork_and_closes_for_another_song`: lists rebuilt when a cover arrived, which closed the open menu.
- `test_client_sets_browser_auth_marker_and_network_timeout`, `test_lrclib_rate_limit_is_returned_for_shared_cooldown` and `test_searches_for_timed_record_when_youtube_has_no_lyrics_link`: a shared-connection speedup that broke lyrics and sign-in requests.
- The clean-system `.deb` install job: a package that could not open its window.

## Caching and disk use

A pull request can only read caches saved by itself or by `main`, so only runs on `main` save the Windows and Linux dependency caches. `linux.yml` runs on `main` when dependencies change, and weekly, for that reason alone. Copies saved by each PR would exceed GitHub's 10 GB limit and evict the shared ones.

Rust dependency caching stays on GitHub-hosted runners. Incremental builds remain disabled, and this change does not create a local `target` directory or turn on caching of workspace debug binaries. Rust dependency caches may be saved on failure so retries can reuse dependencies; every validation still runs.

## Measuring improvement

Compare successful runs at similar cache warmth. Measure the wall-clock interval from the first validation job starting to `Release validation` completing, and inspect individual step durations. The graph removes serial waiting and duplicate work; it does not guarantee a fixed runtime on shared runners. Keep queue delays and retries separate from successful validation time.
