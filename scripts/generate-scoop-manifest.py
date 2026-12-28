"""Generate or update Tide's Scoop manifest (`bucket/tide.json`) from a release installer.

Verifies the installer is a valid Windows PE executable and writes the exact
SHA-256 hash into the Scoop manifest.
"""
import argparse
import hashlib
import json
from pathlib import Path
import re

REPOSITORY = "https://github.com/yotam1001/tide-music"
DEFAULT_OUTPUT = Path(__file__).resolve().parent.parent / "bucket" / "tide.json"


def build_manifest(version, installer_url, digest):
    return {
        "version": version,
        "description": "Native Windows music player built for low RAM use.",
        "homepage": "https://tide-music-links.netlify.app/",
        "license": "MIT",
        "notes": [
            "Tide installs per-user under %LOCALAPPDATA%\\TideMusic and includes its own in-app updater.",
            "Run 'scoop uninstall tide' to remove Tide while keeping your saved preferences and session.",
        ],
        "architecture": {
            "64bit": {
                "url": installer_url,
                "hash": digest.lower(),
            }
        },
        "installer": {
            "script": [
                "$setup = Join-Path $dir 'TideSetup.exe'",
                "$proc = Start-Process -FilePath $setup -ArgumentList '--silent' -Wait -PassThru -NoNewWindow",
                "if ($proc.ExitCode -ne 0) { throw \"TideSetup.exe failed with exit code $($proc.ExitCode).\" }",
                "Remove-Item -LiteralPath $setup -Force -ErrorAction SilentlyContinue",
            ]
        },
        "uninstaller": {
            "script": [
                "$key = 'HKCU:\\Software\\Microsoft\\Windows\\CurrentVersion\\Uninstall\\TideMusic'",
                "if (Test-Path $key) {",
                "    $entry = Get-ItemProperty -Path $key -ErrorAction SilentlyContinue",
                "    if ($entry -and $entry.InstallLocation) {",
                "        $script = Get-ChildItem -Path $entry.InstallLocation -Filter 'install-windows.ps1' -Recurse -ErrorAction SilentlyContinue | Select-Object -First 1",
                "        if ($script) {",
                "            $proc = Start-Process -FilePath (Join-Path $env:SystemRoot 'System32\\WindowsPowerShell\\v1.0\\powershell.exe') -ArgumentList @('-NoProfile', '-ExecutionPolicy', 'Bypass', '-File', $script.FullName, '-Mode', 'Uninstall', '-InstallRoot', $entry.InstallLocation) -Wait -PassThru -NoNewWindow",
                "            if ($proc.ExitCode -ne 0) { throw \"Tide uninstaller failed with exit code $($proc.ExitCode).\" }",
                "        }",
                "    }",
                "}",
            ]
        },
        "checkver": {
            "github": REPOSITORY,
        },
        "autoupdate": {
            "architecture": {
                "64bit": {
                    "url": f"{REPOSITORY}/releases/download/v$version/TideSetup.exe",
                }
            }
        },
    }


def generate(installer, version, installer_url, destination):
    if not re.fullmatch(r"[0-9][A-Za-z0-9.+-]{0,63}", version):
        raise ValueError("Invalid package version")
    if not re.fullmatch(
        re.escape(REPOSITORY) + r"/releases/download/v" + re.escape(version) + r"/[A-Za-z0-9._-]+\.exe",
        installer_url,
    ):
        raise ValueError("Installer URL must point to this version's Tide GitHub release")
    installer = Path(installer)
    if installer.suffix.lower() != ".exe" or installer.read_bytes()[:2] != b"MZ":
        raise ValueError("Expected a Windows EXE installer")
    with installer.open("rb") as stream:
        digest = hashlib.file_digest(stream, "sha256").hexdigest().lower()
    destination = Path(destination)
    destination.parent.mkdir(parents=True, exist_ok=True)
    manifest = build_manifest(version, installer_url, digest)
    destination.write_text(json.dumps(manifest, indent=4) + "\n", encoding="utf-8", newline="\n")
    return digest


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--installer", type=Path, required=True)
    parser.add_argument("--version", required=True)
    parser.add_argument("--installer-url")
    parser.add_argument("--output", type=Path, default=DEFAULT_OUTPUT)
    args = parser.parse_args()
    url = args.installer_url or f"{REPOSITORY}/releases/download/v{args.version}/TideSetup.exe"
    digest = generate(args.installer, args.version, url, args.output)
    print(f"Updated Scoop manifest {args.output} for Tide {args.version}; SHA256 {digest}")


if __name__ == "__main__":
    main()
