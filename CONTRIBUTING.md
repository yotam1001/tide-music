# Contributing

## Quick start (Windows)

You need Windows x64, [stable Rust](https://rustup.rs) with the Visual Studio C++
build tools, Git and about 10 GB of free disk space. For macOS, follow the
[developer guide](docs/DEVELOPMENT.md#macos).

```powershell
git clone https://github.com/yotam1001/tide-music.git
cd tide-music
powershell -ExecutionPolicy Bypass -File scripts/setup-runtime.ps1   # pinned mpv, yt-dlp and Deno
./scripts/cargo-local.ps1 -CargoArgs @('run','-p','tide-music')      # build and open Tide
./scripts/cargo-local.ps1 -CargoArgs @('test','-p','tide-music','--test','ui')
```

To see the interface with made-up data and no account, render it to image files:

```powershell
./scripts/cargo-local.ps1 -CargoArgs @('run','-p','tide-music','--','--smoke-ui','.local/screens','--smoke-populated')
```

Then pick an issue, comment that you are taking it, and open a pull request
against `main`.

| Label | Meaning |
| --- | --- |
| [`good first issue`](https://github.com/yotam1001/tide-music/labels/good%20first%20issue) | Small, and needs little knowledge of the code. |
| [`help wanted`](https://github.com/yotam1001/tide-music/labels/help%20wanted) | Open for anyone to take. |
| [`testing`](https://github.com/yotam1001/tide-music/labels/testing) | Trying Tide on real hardware or writing tests. Often needs no code. |
| [`performance`](https://github.com/yotam1001/tide-music/labels/performance) | Speed, memory or CPU use. Needs numbers from before and after. |
| [`packaging`](https://github.com/yotam1001/tide-music/labels/packaging) | Installers, signing and distribution. |

## Which branch should I use?

`main` is Tide's integration branch for Windows, macOS, Jams and the release tools.
Start new work from the latest `origin/main` and target `main` in the pull request.
To start a fix, for example, run `git fetch origin` followed by
`git switch --no-track -c fix/short-description origin/main`.

| Branch or tag | Purpose |
| --- | --- |
| `main` | The shared development baseline. |
| `fix/…`, `feat/…`, `docs/…`, `ci/…` | A single change. Use a descriptive name such as `fix/crossfade-mute`. |
| `release/<version>` | Preparation for one release. The corresponding `v<version>` tag identifies the shipped source. |
| `release-<version>` | Legacy release branch naming, as in `origin/release-0.4.20`. |
| `mac/…`, `release-automation/…` | Scoped platform or tooling work that integrates into `main`. |
| `codex/…`, `claude…`, `t3/…` | Task branches. Check the associated PR and worktree for their subject and status. |

The [open pull requests](https://github.com/yotam1001/tide-music/pulls) show work
currently proposed for integration. After fetching, `git branch -r --no-merged origin/main`
also shows remote-tracking tips with commits outside the history of `main`.
Squash merges and cherry-picks can leave a branch on that list after its changes
have landed. Use `git worktree list` to find local checkouts before retiring branches.

Keep playback, provider access and interface code separate. Preserve the full charcoal/burgundy and compact earthy palette directions. Avoid adding continuous animations, polling or unbounded artwork caches.

Follow the guarded format, test and Clippy commands in the
[developer guide](docs/DEVELOPMENT.md) before proposing changes. Windows runtime
smoke checks are required for playback and media-control changes.

Development and test profiles disable incremental compilation and use limited
debug information by default. Slint's generated code can otherwise retain very
large compiler snapshots across repeated builds. The tradeoff is slower repeat
compilation and less debugger detail; source builds still need several GB of
disk space. Release settings are unchanged. Installed-player users do not need
Rust, a `target/` directory or these development caches.

For local compilation use `./scripts/cargo-local.ps1 -CargoArgs @('test',
'--workspace','--locked')` (substitute `build` or `clippy` as needed). The wrapper
checks the output drive for 5 GiB of free space before and after compilation and
disables incremental snapshots. Clear the current checkout's generated Cargo
output after local validation if it is no longer needed. CI runs on disposable
hosted runners so they do not accumulate on a contributor's PC.

Do not commit credentials, local toolchains, runtime binaries, personal music, logs or machine-specific paths. Explain resource impact when changing buffering, rendering or background work.

After source checks pass, Windows CI builds a preview, generates target-specific
dependency notices and validates the ZIP's exact payload, checksums and privacy
patterns before uploading it as a temporary workflow artifact. This is a preview
for review, not an automatic stable release. Runtime tools and account sessions
are not bundled. A green package build does not replace the live playback and
UI evidence required in [docs/RELEASE_READINESS.md](docs/RELEASE_READINESS.md).

GitHub's MSVC preview uses `scripts/build-preview.ps1 -StaticMsvcRuntime` and
packages `target/x86_64-pc-windows-msvc/release/tide-music.exe`. The explicit
target keeps static C-runtime flags off host build tools. The local GNU build
continues using its self-contained linker and normal output location.
