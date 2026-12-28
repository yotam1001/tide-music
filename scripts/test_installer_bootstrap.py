"""Compile the Windows setup; verify payload gates and engine parity without installing."""
import os
import hashlib
import json
from pathlib import Path
import re
import shutil
import subprocess
import tempfile
import unittest
import zipfile

ROOT = Path(__file__).resolve().parent.parent
COMPILER = Path(os.environ.get("SystemRoot", "C:/Windows")) / "Microsoft.NET/Framework64/v4.0.30319/csc.exe"
POWERSHELL = Path(os.environ.get("SystemRoot", "C:/Windows")) / "System32/WindowsPowerShell/v1.0/powershell.exe"
SOURCES = [str(ROOT / "installer/TideSetup.cs"), str(ROOT / "installer/InstallEngine.cs")]
REFERENCES = [
    "/reference:System.Windows.Forms.dll", "/reference:System.Drawing.dll",
    "/reference:System.IO.Compression.dll", "/reference:System.IO.Compression.FileSystem.dll",
    "/reference:System.Web.Extensions.dll",
]


def compile_tests(directory: Path) -> Path:
    output = directory / "payload-tests.exe"
    version = directory / "version.txt"
    version.write_text("0.1.0-preview.1", encoding="utf-8")
    result = subprocess.run([
        str(COMPILER), "/nologo", "/target:exe", "/main:PayloadTests", "/warnaserror+",
        "/out:" + str(output), *REFERENCES, "/resource:" + str(version) + ",Tide.Version",
        *SOURCES, str(ROOT / "installer/PayloadTests.cs")
    ], capture_output=True, timeout=60)
    if result.returncode != 0:
        raise AssertionError(result.stdout.decode(errors="replace"))
    return output


@unittest.skipUnless(os.name == "nt" and COMPILER.is_file(), "requires Windows .NET Framework compiler")
class InstallerBootstrapTests(unittest.TestCase):
    def test_command_line_modes_never_touch_the_machine_on_a_bad_payload(self):
        from scripts.test_windows_install import PAYLOAD
        with tempfile.TemporaryDirectory(prefix="tide-cli-test-") as temporary:
            root = Path(temporary)
            archive = root / "payload.zip"
            checksums = []
            with zipfile.ZipFile(archive, "w") as package:
                for name in PAYLOAD:
                    data = b"fixture, never executed"
                    package.writestr(name, data)
                    checksums.append(hashlib.sha256(data).hexdigest() + "  " + name)
                package.writestr("SHA256SUMS.txt", "\n".join(checksums) + "\n")
            version = root / "version.txt"
            version.write_text("0.4.5", encoding="utf-8")
            # Setup never starts a script host; it installs in-process. The
            # local app data root is redirected so no real install is reachable.
            local = root / "local"
            local.mkdir()
            environment = dict(os.environ, TEMP=str(root), TMP=str(root), LOCALAPPDATA=str(local))
            for label, digest_text in (("good", hashlib.sha256(archive.read_bytes()).hexdigest()), ("bad", "0" * 64)):
                with self.subTest(payload=label):
                    digest = root / f"digest-{label}.txt"
                    digest.write_text(digest_text, encoding="utf-8")
                    output = root / f"setup-{label}.exe"
                    result = subprocess.run([
                        str(COMPILER), "/nologo", "/target:winexe", "/warnaserror+", "/out:" + str(output), *REFERENCES,
                        f"/resource:{archive},Tide.Payload", f"/resource:{digest},Tide.Payload.sha256",
                        f"/resource:{version},Tide.Version", *SOURCES
                    ], capture_output=True, timeout=60)
                    self.assertEqual(result.returncode, 0, result.stdout.decode(errors="replace"))
                    verify = 0 if label == "good" else 1
                    cases = [(["--verify-payload"], verify), (["--help"], 0), (["--bad"], 2), (["--silent", "--preview"], 2)]
                    if label == "bad":
                        cases.append((["--silent"], 1))
                    for args, expected in cases:
                        result = subprocess.run([str(output), *args], env=environment, capture_output=True, timeout=30)
                        self.assertEqual(result.returncode, expected, result.stderr.decode(errors="replace"))
                    self.assertEqual(list(root.glob("TideSetup-*")), [], "Setup unpacked its payload to TEMP")
                    self.assertEqual(list(local.iterdir()), [], "A rejected payload changed the install root")

    def test_failed_build_leaves_no_staging_files(self):
        with tempfile.TemporaryDirectory(prefix="tide-build-test-") as temporary:
            root = Path(temporary).resolve()
            for name in ("scripts/build-installer.ps1", "scripts/install-common.ps1", "Cargo.toml",
                         "ui/assets/tide.ico", "installer/app.manifest", "installer/InstallEngine.cs"):
                (root / name).parent.mkdir(parents=True, exist_ok=True)
                shutil.copyfile(ROOT / name, root / name)
            (root / "installer/TideSetup.cs").write_text("not C#", encoding="utf-8")
            (root / "scripts/check-preview-package.py").write_text("", encoding="utf-8")
            package = root / "package.zip"
            package.write_bytes(b"fixture, never opened")
            for _ in range(2):  # The second build used to stop at the first one's leftovers.
                result = subprocess.run(
                    [str(POWERSHELL), "-NoProfile", "-ExecutionPolicy", "Bypass", "-File",
                     str(root / "scripts/build-installer.ps1"), "-Package", str(package)],
                    capture_output=True, text=True, timeout=60,
                    env=dict(os.environ, PSModulePath=str(POWERSHELL.parent / "Modules")))
                self.assertNotEqual(result.returncode, 0)
                self.assertIn("Installer compilation failed", result.stderr)
                self.assertEqual(list((root / "dist").iterdir()), [])

    def test_payload_gate_and_engine(self):
        with tempfile.TemporaryDirectory(prefix="tide-bootstrap-test-") as temporary:
            output = compile_tests(Path(temporary))
            # Leave headroom beyond the isolated child's bounded startup deadline.
            result = subprocess.run([str(output)], capture_output=True, timeout=90)
            self.assertEqual(result.returncode, 0, result.stderr.decode(errors="replace"))
            self.assertIn(b"PASS: payload", result.stdout)
            self.assertIn(b"PASS: native install engine", result.stdout)
            self.assertIn(b"PASS: silent setup", result.stdout)

    @unittest.skipUnless(POWERSHELL.is_file(), "requires Windows PowerShell")
    def test_engine_registration_matches_powershell_uninstaller(self):
        # The installed PowerShell uninstaller and later setups validate these
        # exact strings, so both implementations must produce the same values.
        # The probe drive must exist: PowerShell Join-Path resolves the drive.
        release = r"C:\Tide Probe\Programs\Tide\releases" + "\\" + "a" * 32
        install_root = r"C:\Tide Probe\Programs\Tide"
        with tempfile.TemporaryDirectory(prefix="tide-parity-test-") as temporary:
            output = compile_tests(Path(temporary))
            native = json.loads(subprocess.run([str(output), "--print-registration", release, install_root, "1.2.3"],
                                               capture_output=True, check=True, timeout=30).stdout)
        script = (
            f". '{ROOT / 'scripts/install-common.ps1'}'\n"
            f"$links = Get-TideShortcuts '{release}' '{install_root}'\n"
            f"@{{ registration = Get-TideUninstallRegistration '{release}' '{install_root}' '1.2.3'; links = $links;"
            " payload = @(Get-TidePayloadNames -BrowserHost -NativeLogin) } | ConvertTo-Json -Depth 5 -Compress\n"
        )
        result = subprocess.run([str(POWERSHELL), "-NoLogo", "-NoProfile", "-NonInteractive", "-Command", "-"],
                                input=script.encode(), capture_output=True, timeout=60)
        self.assertEqual(result.returncode, 0, result.stderr.decode(errors="replace"))
        powershell = json.loads(result.stdout)
        self.maxDiff = None
        self.assertEqual(native["registration"], powershell["registration"])
        self.assertEqual(native["links"], powershell["links"])
        self.assertEqual(native["payload"], powershell["payload"])

    def test_engine_download_pins_match_scripts(self):
        engine = (ROOT / "installer/InstallEngine.cs").read_text(encoding="utf-8")
        runtime = (ROOT / "scripts/setup-runtime.ps1").read_text(encoding="utf-8")
        assets = re.findall(r"Get-VerifiedAsset '([^']+)' '([^']+)' '([^']+)' \(.*?\) '([0-9a-f]{64})'", runtime)
        self.assertEqual(len(assets), 3)
        for repo, tag, name, sha in assets:
            self.assertIn(f'Repo = "{repo}", Tag = "{tag}", Name = "{name}", Sha256 = "{sha}"', engine)
        provider = (ROOT / "scripts/setup-provider.ps1").read_text(encoding="utf-8")
        python = re.search(r"Get-TideDownload '(https://www\.python\.org/[^']+)' '([0-9a-f]{64})'", provider)
        self.assertIsNotNone(python)
        self.assertIn(f'PythonUrl = "{python.group(1)}"', engine)
        self.assertIn(f'PythonSha256 = "{python.group(2)}"', engine)
        wheels = re.findall(r"'([A-Za-z0-9_.-]+\.whl)'='([0-9a-f]{64})'", provider)
        self.assertEqual(len(wheels), 7)
        for wheel, sha in wheels:
            self.assertIn(f'{{ "{wheel}", "{sha}" }}', engine)
        self.assertEqual(len(re.findall(r'\{ "[A-Za-z0-9_.-]+\.whl", "[0-9a-f]{64}" \}', engine)), len(wheels))
        # Setup refuses any other version, so changing only the requirements
        # would break every new installation and update.
        requirements = (ROOT / "helpers/requirements.txt").read_text(encoding="utf-8").split()
        self.assertEqual(sorted(wheel.removesuffix("-py3-none-any.whl") for wheel, _ in wheels),
                         sorted(re.sub(r"[-.]", "_", name) + "-" + version
                                for name, version in (line.split("==") for line in requirements)))
        probe = (ROOT / "scripts/verify-managed-runtime.py").read_text(encoding="utf-8")
        for name, version in (line.split("==") for line in requirements):
            self.assertIn(f"'{name}':'{version}'", probe)


if __name__ == "__main__":
    unittest.main()
