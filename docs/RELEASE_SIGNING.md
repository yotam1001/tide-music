# Maintainer release signing

Users install Tide normally. This document is for maintainers publishing updates.
The application verifies Ed25519 signatures using ring, which is already part of
its TLS dependency tree. Python cryptography is a maintainer/CI test dependency,
not an extra process or dependency added to the music player's listening path.

## Key custody

The public key is `crates/app/update-public-key.hex`. The private key is outside
the checkout in `%LOCALAPPDATA%/TideReleaseSigning/ed25519.dpapi`, encrypted by
Windows DPAPI CurrentUser in a directory restricted to its owner. It is not a
GitHub Actions secret. Never upload it, print it, attach it to issues, or put it
in a package. Normal uninstall does not touch this separate maintainer store.

The one-time `python scripts/sign-update.py --init-key` command refuses to
overwrite either an existing store or a pinned public key. It is not a routine
release command or a recovery mechanism. Keep an encrypted Windows user-profile
backup: copying the DPAPI blob alone to another Windows account is not sufficient
for recovery. A lost key requires a separately planned trust migration; silently
generating a new key would strand existing clients. A compromised signing PC is
outside the protection offered against a release-account-only compromise.

## Publish

After the owner approves a stable release, use the release script from a clean
Tide checkout on the signing PC. Prepare a public Markdown notes file outside
tracked source. Include the Mac first-launch instructions when relevant.

```powershell
$tideVersion = 'x.y.z' # Replace with the approved numeric version.
python scripts/release_tide.py $tideVersion --notes notes.md --dry-run
python scripts/release_tide.py $tideVersion --notes notes.md --through-stage prepare
python scripts/release_tide.py $tideVersion --notes notes.md --from-stage merge
```

The last command merges after the checks pass and publishes the verified
release as Latest. Link the PR in your harness if it supports PR tracking.
Use `--wait` where the harness can wait in-process, or resume using the stage
printed when CI is pending. Use `--date YYYY-MM-DD` to set the changelog date
explicitly and `--pin <tracked-file>` for additional active version pins. Use
`--keep <tracked-file>` for reviewed mentions of the previous version that must
not change, such as the Scoop manifest of the published installer.

The signing subprocess uses the existing DPAPI key under `LOCALAPPDATA`.
Override that environment variable for the invocation if the key store lives
in a different local app data directory. The script keeps CI artifacts and
verification results in the ignored `.local/tide-release/` directory. It
never initializes a key or builds an installer locally.

Once the release is public, [update WinGet](WINGET.md#update-winget-after-a-release).

For manual publication or recovery, use these steps.

1. Review the exact source revision, successful hosted tests, installer checks,
   browser packages and fresh-clone privacy scan. Download the tested artifacts.
2. Independently inspect the installer payload, version and source correspondence.
   Do not automatically sign whatever the latest CI job supplies.
   Once [Authenticode signing](#windows-authenticode-signing) is configured, the
   CI artifact is already signed; confirm `Get-AuthenticodeSignature` reports
   `Valid` before signing the Tide update manifest, which covers the exact
   (signed) installer bytes. Never re-sign or modify setup after the manifest.
   For an antivirus detection, follow [Antivirus detections](#antivirus-detections).
3. On the signing PC, install `cryptography` for this maintainer tool if necessary,
   then run:

   ```powershell
   python scripts/sign-update.py --installer <reviewed-folder>/TideSetup.exe --version 0.4.1 --output <publish-folder>/TideUpdate.json
   python scripts/sign-update.py --installer <reviewed-folder>/TideSetup.exe --version 0.4.1 --verify <publish-folder>/TideUpdate.json
   ```

4. Run the packaged verifier against the same files. This checks the actual key
   embedded in the built app without executing setup or reading any account:

   ```powershell
   tide-music.exe --verify-update-files <publish-folder>/TideUpdate.json <reviewed-folder>/TideSetup.exe
   ```

5. Upload `TideUpdate.json`, `TideSetup.exe`, packages and checksums to a draft
   stable release at the matching `v<version>` tag. Verify every uploaded digest
   and size before publishing. After publication, anonymously download and verify
   the manifest and installer again using the packaged verifier.

The signed identity expires in 90 days. Renew it only after reviewing the same
installer again, using a new output path and replacing only the public manifest,
or publish a newer reviewed release. The signing tool never overwrites an output
file implicitly. Version, platform, filename, size, SHA-256 and validity times are
all signed. The server cannot select a new verification key. Version checks stop
an older release being offered to a newer app; withholding updates can still
deny availability. This is a focused signed-update scheme, not a full TUF client.

The first upgrade from clients through 0.4.0 still uses their previous trust
model; code in a future release cannot retroactively protect an older executable.
Manual installer downloads still use Windows' existing publisher/SmartScreen
checks: the update signature does not provide Authenticode signing.

## Windows Authenticode signing

Tide applies to [SignPath Foundation](https://signpath.org/), which provides free
code signing for open-source projects (certificate issued to SignPath Foundation,
signing run by SignPath.io). No paid certificate or hosting is used. Until the
project is approved and configured, CI builds unsigned setups and every signing
step in `.github/workflows/ci.yml` is skipped.

The `preview` job signs only when both of these exist in the repository settings:

| Setting | Kind | Value |
| --- | --- | --- |
| `SIGNPATH_API_TOKEN` | Actions secret | API token of the SignPath CI user that submits requests |
| `SIGNPATH_ORGANIZATION_ID` | Actions variable | SignPath organization ID |
| `SIGNPATH_PROJECT_SLUG` | Actions variable, optional | Defaults to `tide-music` |
| `SIGNPATH_SIGNING_POLICY_SLUG` | Actions variable, optional | Defaults to `release-signing` |

With them, the job uploads an unsigned copy, submits it with SignPath's GitHub
Action (pinned to a commit), waits up to an hour for the owner's manual approval in
SignPath, checks the returned file has a valid timestamped signature, the same
product name and version, and a valid embedded payload, then replaces
`dist/TideSetup.exe` before the release artifact is uploaded. The clean-install
job and `release_tide.py` therefore test and publish the signed bytes. Fork pull
requests never receive the secret and stay unsigned.

SignPath's artifact configuration must enforce file metadata: product name
`Tide Music` and the release's product version (both set by
`scripts/build-installer.ps1`). Only `TideSetup.exe` is signed. The executables
inside its payload are covered by the payload checksums, not by Authenticode;
signing them would need signing before `scripts/package-preview.ps1` builds the
checksum list.

SignPath Foundation also requires a **Code signing policy** section on the
project home page and release pages. Add it only after approval, with this text:

> **Code signing policy.** Free code signing provided by [SignPath.io](https://about.signpath.io/),
> certificate by [SignPath Foundation](https://signpath.org/).
> Committers, reviewers and approvers: [repository owner](https://github.com/yotam1001).
> Privacy: this program will not transfer any information to other networked
> systems unless specifically requested by the user or the person installing or
> operating it. Tide connects to YouTube Music, GitHub release downloads and the
> playback tools' upstream hosts only for features the user starts.

## Antivirus detections

Unsigned, newly released setups can be flagged by Microsoft Defender's cloud
heuristics. Ask the reporter for the exact threat name from Windows Security →
Protection history. Then, signed in with the maintainer's Microsoft account,
submit the exact affected `TideSetup.exe` through the
[Microsoft software developer submission portal](https://www.microsoft.com/en-us/wdsi/filesubmission/?persona=SoftwareDeveloper)
as **Incorrect detection (false positive)**, with the release URL, the SHA-256
from `SHA256SUMS.txt` and the threat name. Record the submission ID in the issue.
Never ask users to disable Defender or add exclusions.

