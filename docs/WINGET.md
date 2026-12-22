# WinGet

Tide is in the Windows Package Manager community catalog as `TideMusic.Tide`
since 2026-12-22 ([first submission](https://github.com/microsoft/winget-pkgs/pull/463557)):

```powershell
winget install --id TideMusic.Tide -e
```

Always give the full ID. An unrelated app, `Tide.Tide`, has the same name.

WinGet does not pick up GitHub releases by itself. Each version needs a pull
request to [microsoft/winget-pkgs](https://github.com/microsoft/winget-pkgs), which
Microsoft validates and a moderator may review. Until it merges, WinGet installs
the previous version, and Tide's own updater can bring it up to date.

## Update WinGet after a release

Run this on Windows once the release is public, so the manifests describe the
exact installer people download:

```powershell
python scripts/submit_winget.py x.y.z
```

It downloads the public `TideSetup.exe`, compares it with the SHA-256 GitHub
reports, writes the three manifests to `.local/winget/x.y.z` and runs
`winget validate`. It refuses drafts, prereleases and versions older than the
newest release. Nothing is submitted.

After the owner approves the public contribution, submit it:

```powershell
python scripts/submit_winget.py x.y.z --submit
```

This syncs the `yotam1001/winget-pkgs` fork and opens one pull request with the
three files. It stops if that version is already listed or another Tide pull
request is open. Watch the pull request until it merges, and answer any
validation failure or moderator question there. Then check it:

```powershell
winget source update --name winget
winget show --id TideMusic.Tide -e
```

The pull request leaves the local `winget install --manifest` box unticked. Tick
it only if that install was actually tested. `scripts/test-winget-release.ps1` is
the original v0.4.5 smoke test, kept with its manifests in `packaging/winget/0.4.5`.

## Manifest rules

`scripts/generate-winget-manifests.py` holds the manifest text.

- Keep `PrivacyUrl`, which WinGet policy 1.5.1 requires. It points to
  [PRIVACY.md](../PRIVACY.md) on `main`. Update that notice in the same change
  whenever Tide contacts a new service or stores new data.
- Keep the `TideMusic` product code and the `Tide` / `Tide contributors` Apps
  entry in step with the installer. WinGet uses them to recognise installed copies,
  including those installed or updated outside WinGet.
- Do not list the app-only `tide-windows-preview.zip` as a portable app. It omits
  the managed playback dependencies.
- Never replace a published `TideSetup.exe`. Its hash is pinned in the catalog,
  so WinGet installs of that version would fail.

## Installer behaviour WinGet relies on

`TideSetup.exe --silent` runs the same installer core without opening setup UI. It
exits with 0 (installed), 1 (failed) or 2 (invalid arguments) and prints
`TIDE_PROGRESS|…` and `TIDE_RESULT|…` lines. It installs per user, downloads
checksum-pinned playback dependencies and registers a noninteractive uninstall
command. Neither operation requires elevation. The original v0.4.5 `TideSetup.exe`
has no silent mode, and the manifest generator rejects it.
