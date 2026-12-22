# CI and release validation

## Why it used to take longer

In the successful second attempt of [the 0.4.3 candidate](https://github.com/yotam1001/tide-music/actions/runs/40403121869), Windows checks took 16m28s, packaging took 5m23s, and installed-app validation took 2m43s. Those jobs ran serially. The installer/browser artifact uploads themselves took about four seconds. A script-fixture failure required repeating the entire Windows checks job.

Stable app defaults include `jams`, which includes `experimental-jams`. The old separate native-Jam job therefore repeated the app test suite and Clippy using the same effective features.

The generated native interface was also included separately by the player and nine integration-test executables. Those consumers now import one shared UI library, compiling the generated Rust once per build profile instead of compiling a copy into each test. Existing player unit tests and UI integration tests still run; the new bindings-only library does not create an additional empty test harness.

## Current pipeline

```mermaid
flowchart LR
  A[Feature PR: scripts, tests, Clippy, Mac and Linux Rust and playback] --> B[Merge to main: native Jam probes]
  B --> R[Release PR merge: build installer]
  R --> D[Real install, update, reopen, playback, removal]
  D --> G[Release validation]
  G --> M[Release tag: build and verify both Mac DMGs and the Linux packages]
```

- Scripts, provider tests, privacy scanning and browser tests run separately from Rust. A failure can be retried without rebuilding Rust.
- Each check runs at one stage. The full workspace suite and Clippy run on the PR with native Jams enabled and are not repeated after merge. Private-input cancellation, dependency isolation and callback ownership probes run after feature merges to `main`.
- A release merge only builds the installer and runs the real installed-app test. `release_tide.py` refuses to merge the release PR until the Windows run on the current `main` commit is green.
- PRs build a Mac bundle only when Mac packaging files change (`macos-bundle.yml`). The release tag always builds and verifies both DMGs, so a Mac release-build failure can first appear there, while the release is still a draft.
- PRs build the Linux packages, and install the `.deb` on clean Ubuntu and Debian systems, only when Linux packaging files change (`linux-package.yml`). The release tag always builds both packages and installs the `.deb` once.
- Mac and Linux Rust and playback checks run on feature PRs, limited to code relevant to each system. Release PRs skip them because they only change the version and changelog. Confirm they passed on the PRs being shipped.
- The Homebrew developer build and the audit of published Mac downloads run only when **macOS checks** is started manually.
- The standalone relay/container/native-clock jobs remain in the Jam workflow.
- PR commits run once through `pull_request`; branch pushes and tags do not trigger duplicate checks. Main pushes and explicit manual dispatch remain supported.
- New commits cancel obsolete runs of the same workflow/PR.
- Screenshot/evidence artifact names include the attempt number. Retrying packaging replaces only its generated CI archives, retaining their names for downstream installation checks.

Publication requires successful **Release validation**, successful applicable Jam workflow jobs, exact source/artifact matching, package/privacy checks and publisher-signature verification. Signing remains local to the maintainer; no publisher private key is placed in Actions. Published installers and tags are not overwritten by CI artifact replacement.

## Where jobs run

Windows and Linux jobs run on the maintainer's PC when the repository variables
`TIDE_WINDOWS_RUNNER` and `TIDE_LINUX_RUNNER` are set. Mac jobs, the real
installer test and forked pull requests always use GitHub-hosted machines. See
[the runner guide](../scripts/local-runner/README.md).

## Caching and disk use

Rust dependency caching stays on GitHub-hosted runners. The local runners keep downloaded crates, and each checkout clears the previous build output. Incremental builds remain disabled, and this change does not create a local `target` directory or turn on caching of workspace debug binaries. Rust dependency caches may be saved on failure so retries can reuse dependencies; every validation still runs.

## Measuring improvement

Compare successful runs at similar cache warmth. Measure the wall-clock interval from the first validation job starting to `Release validation` completing, and inspect individual step durations. The graph removes serial waiting and duplicate work; it does not guarantee a fixed runtime on shared runners. Keep queue delays and retries separate from successful validation time.
