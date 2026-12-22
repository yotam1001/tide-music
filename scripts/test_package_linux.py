import configparser
import json
import subprocess
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
PACK = ROOT / 'packaging/linux'


class LinuxPackagingTests(unittest.TestCase):
    def test_runtime_lock(self):
        lock = json.loads((PACK / 'runtime.lock.json').read_text())
        self.assertEqual(lock['schema_version'], 1)
        self.assertEqual(set(lock['mpv']), {'x86_64'})
        entries = [lock['appimage_runtime']['x86_64'], lock['mpv']['x86_64'], lock['yt-dlp'],
                   lock['yt-dlp']['checksums'], lock['deno'], lock['python']['x86_64']]
        for entry in entries:
            with self.subTest(url=entry['url']):
                self.assertTrue(entry['url'].startswith('https://github.com/'))
                self.assertRegex(entry['sha256'], r'^[0-9a-f]{64}$')
                self.assertTrue(entry['license'].strip())
        # Same mpv as the macOS arm64 bundle: 0.42 rejects a Tide audio filter.
        mac = json.loads((ROOT / 'packaging/macos/runtime.lock.json').read_text())
        self.assertEqual(lock['mpv']['x86_64']['version'], mac['mpv']['arm64']['version'])
        self.assertEqual(lock['mpv']['x86_64']['format'], 'appimage')
        self.assertEqual(lock['yt-dlp']['version'], mac['yt-dlp']['version'])
        self.assertEqual(lock['yt-dlp']['checksums'], mac['yt-dlp']['checksums'])
        # Same Deno as Windows: yt-dlp needs it for signed-in songs.
        windows = (ROOT / 'scripts/setup-runtime.ps1').read_text(encoding='utf-8')
        self.assertIn(f"'v{lock['deno']['version']}'", windows)
        self.assertEqual(lock['python']['x86_64']['version'], mac['python']['arm64']['version'])

    def test_packaging_scripts(self):
        for script in ('scripts/package-linux.sh', 'packaging/linux/AppRun'):
            mode = subprocess.check_output(['git', 'ls-files', '-s', script],
                                           cwd=ROOT, text=True).split()[0]
            self.assertEqual(mode, '100755', script)
        source = (ROOT / 'scripts/package_linux.py').read_text()
        self.assertIn("'--locked'", source)
        # Stable packages always include Jams: never build without default features.
        self.assertNotIn('--no-default-features', source)
        self.assertIn("STABLE_NAME = 'Tide-x86_64.AppImage'", source)

    def test_desktop_entry(self):
        entry = configparser.ConfigParser(interpolation=None)
        entry.optionxform = str
        entry.read(PACK / 'tide-music.desktop')
        desktop = entry['Desktop Entry']
        self.assertEqual(desktop['Exec'], 'tide-music')
        self.assertEqual(desktop['Icon'], 'tide-music')
        self.assertEqual(desktop['StartupWMClass'], 'tide-music')
        self.assertEqual(desktop['X-AppImage-Version'], '@VERSION@')
        self.assertIn('AudioVideo', desktop['Categories'])

    def test_debian_control(self):
        control = (PACK / 'debian/control').read_text()
        fields = dict(line.split(': ', 1) for line in control.splitlines()
                      if not line.startswith(' '))
        self.assertEqual(fields['Package'], 'tide-music')
        self.assertEqual(fields['Architecture'], 'amd64')
        self.assertEqual(fields['Version'], '@VERSION@')
        depends = fields['Depends'].split(', ')
        lock = json.loads((PACK / 'runtime.lock.json').read_text())
        self.assertIn(f"libc6 (>= {lock['minimum_glibc']})", depends)
        # The sign-in window needs the system's WebKitGTK.
        self.assertIn('libwebkit2gtk-4.1-0', depends)
        # mpv, yt-dlp and Python are bundled and must stay the pinned builds.
        for name in ('mpv', 'yt-dlp', 'python3'):
            self.assertFalse(any(item.split()[0] == name for item in depends), name)

    def test_deb_name_matches_the_player_and_release_script(self):
        for path in ('scripts/package_linux.py', 'crates/app/src/updater.rs',
                     'scripts/release_tide.py'):
            self.assertIn('Tide-amd64.deb', (ROOT / path).read_text(encoding='utf-8'), path)

    def test_apprun_starts_the_player_and_keeps_host_paths(self):
        apprun = (PACK / 'AppRun').read_text()
        self.assertTrue(apprun.startswith('#!/bin/sh\n'))
        self.assertIn('exec "$HERE/usr/bin/tide-music" "$@"', apprun)
        self.assertIn('TIDE_HOST_', apprun)

    def test_update_package_name_matches_the_player(self):
        updater = (ROOT / 'crates/app/src/updater.rs').read_text()
        self.assertIn('"Tide-x86_64.AppImage"', updater)
        self.assertIn('TideUpdate-linux.json', updater)
        signer = (ROOT / 'scripts/sign-update.py').read_text()
        self.assertIn('Tide-x86_64.AppImage', signer)
        self.assertIn('linux-x86_64', signer)


if __name__ == '__main__':
    unittest.main()
