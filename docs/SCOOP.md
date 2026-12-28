# Scoop

This repository doubles as a Scoop bucket via [bucket/tide.json](../bucket/tide.json).
Once pushed to `main`, Windows users with Scoop can install Tide with:

```powershell
scoop bucket add tide https://github.com/yotam1001/tide-music
scoop install tide/tide
```

## Updating after a release

After publishing a new stable GitHub release, update `bucket/tide.json` from the
exact published `TideSetup.exe`:

```powershell
python scripts/generate-scoop-manifest.py --installer path\to\TideSetup.exe --version x.y.z
```

## Submitting to `ScoopInstaller/Extras` (optional)

Once Tide meets Scoop Extras' eligibility criteria (notable/popular app), you can
copy `bucket/tide.json` into a fork of
[ScoopInstaller/Extras](https://github.com/ScoopInstaller/Extras) under
`bucket/tide.json` and open a pull request. The included `checkver` and
`autoupdate` blocks allow Scoop's bot to keep it up to date automatically.
