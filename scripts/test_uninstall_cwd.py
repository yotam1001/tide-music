"""Run the real entry script against an empty, disposable owned-directory fixture."""
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parent.parent


@unittest.skipUnless(os.name == "nt", "requires Windows working-directory semantics")
class UninstallWorkingDirectoryTests(unittest.TestCase):
    def test_entry_leaves_legacy_working_directory_before_removing_owned_root(self):
        for shell in ("pwsh", "powershell.exe"):
            if not shutil.which(shell):
                continue
            with self.subTest(shell=shell), tempfile.TemporaryDirectory(prefix="tide-uninstall-cwd-") as temporary:
                fixture = Path(temporary).resolve()
                scripts = fixture / "package/scripts"
                scripts.mkdir(parents=True)
                entry = scripts / "install-windows.ps1"
                shutil.copyfile(ROOT / "scripts/install-windows.ps1", entry)
                (scripts / "install-common.ps1").write_text(r'''
function Uninstall-Tide($InstallRoot, $ShortcutRoot) {
    if ([Environment]::CurrentDirectory.TrimEnd('\') -eq $InstallRoot.TrimEnd('\') -or
        (Get-Location).Path.TrimEnd('\') -eq $InstallRoot.TrimEnd('\')) {
        throw 'Uninstall entry retained its owned working directory.'
    }
    # This stub removes only the empty directory created by this test. Real
    # package/registry ownership is covered by the other lifecycle probes.
    Remove-Item -LiteralPath $InstallRoot -Force -ErrorAction Stop
    Write-Output 'PASS legacy uninstall working directory'
}
''', encoding="utf-8")
                owned = fixture / "installed"
                owned.mkdir()
                self.assertEqual(owned.resolve().parent, fixture)
                environment = os.environ.copy()
                if shell == "powershell.exe":
                    environment["PSModulePath"] = str(Path(os.environ["SystemRoot"]) / "System32/WindowsPowerShell/v1.0/Modules")
                result = subprocess.run(
                    [shell, "-NoProfile", "-File", str(entry), "-Mode", "Uninstall", "-InstallRoot", str(owned)],
                    cwd=owned, env=environment, capture_output=True, timeout=25,
                )
                self.assertEqual(result.returncode, 0, result.stderr.decode(errors="replace"))
                self.assertIn(b"PASS legacy uninstall working directory", result.stdout)
                self.assertFalse(owned.exists())

    def test_install_without_version_uses_the_packaged_player_version(self):
        # Any file with a version resource works; it is read, never started.
        versioned = Path(os.environ["SystemRoot"]) / "System32/WindowsPowerShell/v1.0/powershell.exe"
        with tempfile.TemporaryDirectory(prefix="tide-install-version-") as temporary:
            package = Path(temporary).resolve() / "package"
            (package / "scripts").mkdir(parents=True)
            entry = package / "scripts/install-windows.ps1"
            shutil.copyfile(ROOT / "scripts/install-windows.ps1", entry)
            (package / "scripts/install-common.ps1").write_text(
                "function Install-Tide($Package, $Root, $Links, $Browser, $Id, $Version, [switch]$CloseRunningPlayers)"
                " { Write-Output ('VERSION|' + $Version) }\n", encoding="utf-8")
            player = package / "tide-music.exe"

            def install(*arguments):
                environment = dict(os.environ, PSModulePath=str(versioned.parent / "Modules"))
                return subprocess.run(
                    ["powershell.exe", "-NoProfile", "-ExecutionPolicy", "Bypass", "-File", str(entry),
                     "-InstallRoot", str(Path(temporary) / "installed"), *arguments],
                    env=environment, capture_output=True, text=True, timeout=25)

            shutil.copyfile(versioned, player)
            result = install()
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertRegex(result.stdout, r"VERSION\|10\.\d+\.\d+")
            self.assertIn("VERSION|1.2.3", install("-AppVersion", "1.2.3").stdout)
            player.write_bytes(b"no version resource")
            result = install()
            self.assertNotEqual(result.returncode, 0)
            self.assertNotIn("VERSION|", result.stdout)


if __name__ == "__main__":
    unittest.main()
