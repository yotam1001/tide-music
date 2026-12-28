import plistlib
import unittest
import json
import subprocess
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent


class MacOSPlistTests(unittest.TestCase):
    def test_ad_hoc_signatures_keep_one_identity_across_releases(self):
        import sys
        sys.path.insert(0, str(ROOT / 'scripts'))
        from package_macos import stable_identity
        app = Path('/build/Tide.app')
        macos = app / 'Contents/MacOS'
        self.assertEqual(stable_identity(app, app, '-'), [
            '--identifier', 'com.tidemusic.Tide',
            '-r=designated => identifier "com.tidemusic.Tide"'])
        self.assertEqual(stable_identity(app, macos / 'tide-login', '-'), [
            '--identifier', 'com.tidemusic.Tide.login',
            '-r=designated => identifier "com.tidemusic.Tide.login"'])
        for path in [macos / 'tide-music', app / 'Contents/Resources/bin/mpv',
                     app / 'Contents/Resources/mpv.app/Contents/MacOS/mpv']:
            self.assertEqual(stable_identity(app, path, '-'), [], path)
        self.assertEqual(stable_identity(app, app, 'Developer ID Application: Fixture'), [])

    def test_runtime_lock(self):
        lock = json.loads((ROOT / 'packaging/macos/runtime.lock.json').read_text())
        self.assertEqual(lock['schema_version'], 1)
        self.assertEqual(lock['minimum_macos'], '14.0')
        self.assertEqual(set(lock['mpv']), {'arm64', 'x86_64'})
        self.assertEqual(set(lock['python']), {'arm64', 'x86_64'})
        self.assertEqual(set(lock['deno']), {'arm64', 'x86_64'})
        entries = [*lock['mpv'].values(), lock['yt-dlp'], lock['yt-dlp']['checksums'],
                   *lock['deno'].values(),
                   *lock['python'].values(), *lock['helper_wheels']]
        for entry in entries:
            with self.subTest(url=entry['url']):
                self.assertTrue(entry['url'].startswith('https://'))
                self.assertRegex(entry['sha256'], r'^[0-9a-f]{64}$')
                self.assertTrue(entry['license'].strip())
        for entry in lock['mpv'].values():
            self.assertIn(entry['format'], ['tar', 'zip-tar'])
            self.assertTrue(entry['version'])
            self.assertEqual(entry['ffmpeg_license'], 'GPL-3.0-or-later')
        for name in ['GPL-2.0.txt', 'GPL-3.0.txt', 'LGPL-2.1.txt', 'LGPL-3.0.txt',
                     'yt-dlp-LICENSE.txt', 'mpv-Copyright.txt', 'FFmpeg-LICENSE.md', 'Deno-LICENSE.md']:
            self.assertTrue((ROOT / 'packaging/macos/licenses' / name).is_file())

    def test_notices_name_every_bundled_runtime(self):
        lock = json.loads((ROOT / 'packaging/macos/runtime.lock.json').read_text())
        notices = (ROOT / 'packaging/macos/THIRD_PARTY_NOTICES.md').read_text(encoding='utf-8')
        self.assertIn(f"Deno {lock['deno']['arm64']['version']}", notices)
        self.assertIn(f"CPython {lock['python']['arm64']['version']}", notices)
        for wheel in lock['helper_wheels']:
            name = wheel['url'].rsplit('/', 1)[1].split('-')[0]
            self.assertIn(name, notices.replace('-', '_').replace('ruamel.yaml', 'ruamel_yaml'))

    def test_helper_wheels_match_windows_pins(self):
        # The Mac bundle must ship exactly the account-helper wheels Windows trusts.
        import re
        lock = json.loads((ROOT / 'packaging/macos/runtime.lock.json').read_text())
        windows = dict(re.findall(r"'([A-Za-z0-9_.-]+\.whl)'='([0-9a-f]{64})'",
                                  (ROOT / 'scripts/setup-provider.ps1').read_text()))
        mac = {w['url'].rsplit('/', 1)[1]: w['sha256'] for w in lock['helper_wheels']}
        self.assertTrue(windows)
        self.assertEqual(mac, windows)

    def test_packaging_scripts(self):
        mode = subprocess.check_output(['git', 'ls-files', '-s', 'scripts/package-macos.sh'],
                                       cwd=ROOT, text=True).split()[0]
        self.assertEqual(mode, '100755')
        source = (ROOT / 'scripts/package_macos.py').read_text()
        self.assertIn("'--features', 'jams'", source)
        self.assertIn("'--locked'", source)

    def test_bundle_metadata(self):
        with (ROOT / 'packaging/macos/Info.plist').open('rb') as source:
            info = plistlib.load(source)
        self.assertEqual(info['CFBundleIdentifier'], 'com.tidemusic.Tide')
        self.assertEqual(info['CFBundleExecutable'], 'tide-music')
        # Packaging replaces this placeholder with the release version.
        self.assertEqual(info['CFBundleShortVersionString'], '@VERSION@')
        self.assertEqual(info['LSMinimumSystemVersion'], '14.0')
        self.assertEqual(info['NSAppTransportSecurity'], {})
        self.assertNotIn('NSMicrophoneUsageDescription', info)

    def test_entitlements_are_minimal(self):
        with (ROOT / 'packaging/macos/Tide.entitlements').open('rb') as source:
            self.assertEqual(plistlib.load(source), {})


if __name__ == '__main__':
    unittest.main()
