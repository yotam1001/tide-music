"""Exercise the iPhone renewal and updates with stand-ins for Apple's tools: no phone, account or signing key needed."""
from datetime import datetime, timedelta, timezone
import json
import os
from pathlib import Path
import plistlib
import subprocess
import sys
import tempfile
import unittest

SCRIPT = Path(__file__).resolve().parent.parent / "mobile/scripts/renew-iphone.sh"
PROFILES = "Library/Developer/Xcode/UserData/Provisioning Profiles"

# One program stands in for every tool; what it should answer is in $FAKE/state.json.
FAKE = r'''#!/usr/bin/env python3
import json, os, pathlib, plistlib, shutil, sys
from datetime import datetime, timedelta
root = pathlib.Path(os.environ["FAKE"]); state = json.loads((root / "state.json").read_text())
name, args = pathlib.Path(sys.argv[0]).name, sys.argv[1:]
with open(root / "calls", "a") as calls: calls.write(" ".join([name] + args) + "\n")
def out(): return pathlib.Path(args[args.index("--json-output") + 1])
if name == "security": sys.stdout.buffer.write(pathlib.Path(args[-1]).read_bytes())
elif name == "pmset": print("Now drawing from '%s Power'" % state["power"])
elif name == "df": print("Filesystem 1024-blocks Used Available\n/dev/x 1 1 %d" % state["free"])
elif name == "openssl": print("sha1 Fingerprint=AA:BB")
elif name == "xcodegen": pathlib.Path("Stub.xcodeproj").mkdir(exist_ok=True)
elif name == "codesign":
    if "--extract-certificates" in args: pathlib.Path("codesign0").write_text("x")
    elif "--entitlements" in args and "-d" in args:
        sys.stdout.buffer.write(plistlib.dumps({state["entitlement"]: True}))
elif name == "xcodebuild":
    if state["build_error"]: print("error: " + state["build_error"]); sys.exit(65)
    cached = pathlib.Path(os.environ["HOME"], "PROFILES", "x.mobileprovision")
    scheme = args[args.index("-scheme") + 1]
    app = pathlib.Path(args[args.index("-derivedDataPath") + 1], "Build/Products/Release-iphoneos", scheme + ".app"); app.mkdir(parents=True)
    if scheme == "Tide":
        (app / "Tide").write_text(pathlib.Path(os.environ["HOME"], "Library/Caches/com.tidemusic.renew-iphone/source/HEAD").read_text())
        (app / "Info.plist").write_bytes(plistlib.dumps({"CFBundleIdentifier": "app.tide", "CFBundleShortVersionString": "0.2"}))
    if not cached.exists():
        cached.write_bytes(plistlib.dumps({"ExpirationDate": datetime.utcnow().replace(microsecond=0) + timedelta(days=state["new_days"]),
            "TeamIdentifier": ["TEAM"], "Entitlements": {"application-identifier": "TEAM.app.tide"}}))
    shutil.copy(cached, app / "embedded.mobileprovision")
elif name == "curl":
    if state["offline"]: sys.exit(6)
    pathlib.Path(args[args.index("-o") + 1]).write_text(json.dumps({"workflow_runs": [
        {"head_sha": sha, "conclusion": end} for sha, end in state["runs"]]}))
elif name == "git":
    here, args = pathlib.Path(args[1]), args[2:]
    if args[0] == "merge-base":
        old, new = args[2:]; line = state["branch"]
        sys.exit(0 if old in line and (new.startswith("refs/") or new in line and line.index(old) <= line.index(new)) else 1)
    if args[0] == "show": print(state["script"])
    if args[0] == "checkout": (here / "mobile/iosApp").mkdir(parents=True, exist_ok=True); (here / "HEAD").write_text(args[-1])
elif name == "xcrun" and args[0] == "python3": os.execv(sys.executable, [sys.executable] + args[1:])
elif name == "xcrun" and args[0] == "xctrace":
    if args[1] == "export":
        print("<r><mnemonic>process</mnemonic><mnemonic>cpu-total-user</mnemonic><mnemonic>cpu-total-system</mnemonic>")
        for i in range(12): print('<row><p fmt="Tide (77)"/><u>%d</u><s>5</s></row>' % (i if state["playing"] else 1))
        print("</r>")
elif name == "xcrun":
    if "devices" in args: out().write_text(json.dumps({"result": {"devices": [
        {"identifier": "other", "hardwareProperties": {}, "connectionProperties": {"tunnelState": "connected"}},
        {"identifier": "a", "hardwareProperties": {"udid": "PHONE"}, "connectionProperties": {"tunnelState": state["tunnel"]}}]}}))
    elif "apps" in args: out().write_text(json.dumps({"result": {"apps": [{"bundleIdentifier": "app.tide"}] if state["installed"] else []}}))
    elif "processes" in args and "--json-output" not in args: print("1 /sbin/launchd" + ("\n77 /x/Tide.app/Tide" if state["running"] else ""))
    elif "processes" in args: out().write_text("/x/Tide.app/Tide" if state["running"] else "{}")
    elif "install" in args: sys.exit(0 if state["accepts"] else 1)
'''.replace("PROFILES", PROFILES)


@unittest.skipUnless(sys.platform == "darwin", "uses the tools of macOS")
class RenewIphoneTests(unittest.TestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.root = Path(folder.name)
        self.home = self.root / "home"
        self.kept = self.home / "Library/Application Support/Tide iPhone renewal"
        self.cached = self.home / PROFILES / "x.mobileprovision"
        self.cached.parent.mkdir(parents=True)
        tools = self.root / "bin"
        tools.mkdir()
        for name in "security pmset df openssl xcodegen codesign xcodebuild xcrun osascript launchctl curl git".split():
            (tools / name).write_text(FAKE)
            (tools / name).chmod(0o755)
        self.env = dict(os.environ, HOME=str(self.home), FAKE=str(self.root), TMPDIR=str(self.root),
                        PATH=f"{tools}:{os.environ['PATH']}")
        self.state = dict(power="AC", free=9_000_000, entitlement="get-task-allow", build_error="", new_days=7,
                          tunnel="connected", installed=True, running=False, accepts=True,
                          playing=False, offline=False, script="echo the next script", branch=["aaa", "bbb", "ccc"], runs=[["bbb", "success"], ["aaa", "success"]])

    def run_script(self, *args, **state):
        (self.root / "state.json").write_text(json.dumps({**self.state, **state}))
        (self.root / "calls").write_text("")
        result = subprocess.run(["/bin/bash", str(SCRIPT), *args], env=self.env, text=True, capture_output=True, timeout=60)
        self.calls = (self.root / "calls").read_text()
        self.assertFalse((self.kept / "lock").exists())
        self.assertEqual([], list(self.root.glob("tide-renew.*")))
        self.assertNotIn("uninstall", self.calls)
        return result

    def keep(self, days, commit=None, **state):
        app = self.root / "Tide.app"
        app.mkdir(exist_ok=True)
        (app / "Info.plist").write_bytes(plistlib.dumps({"CFBundleIdentifier": "app.tide"}))
        (app / "Tide").write_text("the program")
        when = datetime.now(timezone.utc).replace(tzinfo=None, microsecond=0) + timedelta(days=days)
        profile = plistlib.dumps({"ExpirationDate": when, "TeamIdentifier": ["TEAM"],
                                  "Entitlements": {"application-identifier": "TEAM.app.tide"}})
        (app / "embedded.mobileprovision").write_bytes(profile)
        self.cached.write_bytes(profile)
        return self.run_script("--setup", str(app), "PHONE", *([commit] if commit else []), **state)

    def days_left(self):
        profile = plistlib.loads((self.kept / "Tide.app/embedded.mobileprovision").read_bytes())
        return (profile["ExpirationDate"] - datetime.now(timezone.utc).replace(tzinfo=None)).total_seconds() / 86400

    def installed(self):
        return "device install app" in self.calls

    def test_nothing_happens_with_time_left(self):
        self.keep(5)
        self.assertEqual(0, self.run_script().returncode)
        self.assertNotIn("xcrun", self.calls)
        self.assertFalse((self.kept / "renew.log").exists())

    def test_renews_the_same_app_with_a_new_profile(self):
        self.keep(3)
        result = self.run_script()
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        self.assertTrue(self.installed())
        self.assertGreater(self.days_left(), 6.9)
        self.assertEqual("the program", (self.kept / "Tide.app/Tide").read_text())
        self.assertIn("Renewed until", (self.kept / "renew.log").read_text())
        self.run_script()
        self.assertFalse(self.installed())

    def test_waits_without_touching_the_phone(self):
        self.keep(3)
        for reason in (dict(power="Battery"), dict(free=100), dict(tunnel="unavailable"), dict(installed=False), dict(running=True)):
            with self.subTest(reason):
                self.assertEqual(0, self.run_script(**reason).returncode)
                self.assertFalse(self.installed())
                self.assertNotIn("xcodebuild", self.calls)
                self.assertNotIn("osascript", self.calls)

    def test_same_reason_is_logged_once(self):
        self.keep(3)
        for _ in range(3):
            self.run_script(tunnel="unavailable")
        self.assertEqual(1, len((self.kept / "renew.log").read_text().splitlines()))

    def test_notifies_once_when_time_is_nearly_up(self):
        self.keep(1.5)
        self.run_script(tunnel="unavailable")
        self.assertEqual(1, self.calls.count("osascript"))
        self.run_script(tunnel="unavailable")
        self.assertNotIn("osascript", self.calls)

    def test_battery_stops_mattering_then_an_open_tide(self):
        self.keep(1.5)
        self.run_script(power="Battery", running=True)
        self.assertFalse(self.installed())
        self.run_script(power="Battery")
        self.assertTrue(self.installed())
        self.keep(0.5)
        self.run_script(running=True)
        self.assertTrue(self.installed())

    def test_failure_keeps_the_old_copy_and_profile(self):
        self.keep(3)
        before = self.cached.read_bytes()
        for reason in (dict(build_error="No Account for Team"), dict(new_days=3)):
            with self.subTest(reason):
                self.assertEqual(1, self.run_script(**reason).returncode)
                self.assertFalse(self.installed())
                self.assertEqual(before, self.cached.read_bytes())
        self.assertEqual(1, self.run_script(accepts=False).returncode)
        self.assertLess(self.days_left(), 3.1)
        self.assertEqual(before, self.cached.read_bytes())

    def test_locked_mac_is_not_a_missing_account(self):
        self.keep(3)
        before = self.cached.read_bytes()
        self.assertEqual(0, self.run_script(build_error="No Accounts: User interaction is not allowed.").returncode)
        self.assertFalse(self.installed())
        self.assertEqual(before, self.cached.read_bytes())
        self.assertIn("until this Mac is unlocked", (self.kept / "renew.log").read_text())

    def test_carplay_build_is_refused(self):
        self.assertEqual(1, self.keep(7, entitlement="com.apple.developer.carplay-audio").returncode)
        self.assertFalse(self.kept.exists())

    def test_stop_removes_everything(self):
        self.keep(3)
        agent = self.home / "Library/LaunchAgents/com.tidemusic.renew-iphone.plist"
        self.assertEqual(1800, plistlib.loads(agent.read_bytes())["StartInterval"])
        self.assertEqual(0, self.run_script("--kept", "PHONE").returncode)
        self.assertNotEqual(0, self.run_script("--kept", "ANOTHER").returncode)
        self.run_script("--stop")
        self.assertFalse(agent.exists() or self.kept.exists())

    def updating(self, days=6, commit="aaa"):
        self.keep(days, commit)
        self.run_script("--updates")

    def kept_program(self):
        return (self.kept / "Tide.app/Tide").read_text()

    def assert_untouched(self):
        self.assertFalse(self.installed())
        self.assertEqual("the program", self.kept_program())
        self.assertEqual("aaa", (self.kept / "commit").read_text().strip())
        self.assertNotIn("osascript", self.calls)

    def test_no_updates_unless_asked_for(self):
        self.keep(6, "aaa")
        self.run_script()
        self.assertNotIn("curl", self.calls)
        self.assertIn("Updates are off", self.run_script("--status").stdout)

    def test_installs_a_newer_version_once_and_keeps_it(self):
        self.updating()
        result = self.run_script()
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        self.assertTrue(self.installed())
        self.assertEqual("bbb", self.kept_program())
        status = self.run_script("--status").stdout
        self.assertIn("Tide 0.2 (bbb)", status)
        self.assertIn("Updated to Tide 0.2 (bbb)", status)
        self.run_script()
        self.assertNotIn("xcodebuild", self.calls)
        self.assertFalse(self.installed())

    def test_only_newer_passing_merged_commits(self):
        self.updating()
        for runs in ([["aaa", "success"]], [["bbb", "failure"]], [["bbb", None], ["aaa", "success"]], [["bbb", "cancelled"]],
                     [["bbb", "failure"], ["bbb", "success"]], [["fork", "success"]], []):
            with self.subTest(runs):
                self.assertEqual(0, self.run_script(runs=runs).returncode)
                self.assertNotIn("xcodebuild", self.calls)
                self.assert_untouched()
        self.run_script(runs=[["aaa", "success"], ["bbb", "success"], ["ccc", "success"]])
        self.assertEqual("ccc", self.kept_program())

    def test_a_build_from_elsewhere_is_left_alone(self):
        self.updating(commit="mine")
        self.run_script()
        self.assertNotIn("xcodebuild", self.calls)
        self.assertIn("not in feat/mobile", self.run_script("--status").stdout)

    def test_update_waits_for_the_phone_without_building_again(self):
        self.updating()
        self.run_script(tunnel="unavailable")
        self.assertIn("xcodebuild", self.calls)
        self.assert_untouched()
        for reason, words in ((dict(tunnel="unavailable"), "not reachable"), (dict(installed=False), "removed"),
                              (dict(running=True, playing=True), "isn't playing"), (dict(accepts=False), "refused")):
            with self.subTest(reason):
                self.assertEqual(0, self.run_script(**reason).returncode)
                self.assertNotIn("xcodebuild", self.calls)
                if "accepts" not in reason:
                    self.assertFalse(self.installed())
                self.assertEqual("the program", self.kept_program())
                self.assertIn(words, self.run_script("--status").stdout)
        self.assertFalse((self.kept / "renew.log").exists())
        self.run_script(running=True, offline=True)
        self.assertEqual("bbb", self.kept_program())

    def test_failed_build_changes_nothing_and_rests(self):
        self.updating(3)
        self.run_script(build_error="it does not compile", tunnel="unavailable")
        self.assert_untouched()
        self.run_script(build_error="it does not compile", tunnel="unavailable")
        self.assertNotIn("xcodebuild", self.calls)
        self.assertEqual(1, (self.kept / "renew.log").read_text().count("Could not build"))
        self.run_script(runs=[], tunnel="connected")
        self.assertIn("Renewed until", (self.kept / "renew.log").read_text())
        self.assertEqual("the program", self.kept_program())
        self.run_script(runs=[["ccc", "success"], ["bbb", "success"]])
        self.assertEqual("ccc", self.kept_program())

    def test_locked_mac_is_no_failed_build(self):
        self.updating()
        self.run_script(build_error="No Accounts: User interaction is not allowed.")
        self.assertIn("until this Mac is unlocked", self.run_script("--status").stdout)
        self.run_script()
        self.assertEqual("bbb", self.kept_program())

    def test_update_never_shortens_the_time_left(self):
        self.updating(3)
        self.run_script(tunnel="unavailable")
        self.run_script("--now")
        self.run_script()
        self.assertEqual("bbb", self.kept_program())
        self.assertGreater(self.days_left(), 6.9)

    def test_an_update_brings_its_own_script(self):
        script = self.kept / "renew.sh"
        for text, taken in (("#!/bin/bash\nif then", False), ("", False), ("#!/bin/bash\necho the next script", True)):
            with self.subTest(text):
                self.updating()
                before = script.read_text()
                self.run_script(script=text)
                self.assertEqual("bbb", self.kept_program())
                self.assertEqual(text + "\n" if taken else before, script.read_text())
                self.assertTrue(os.access(script, os.X_OK))
                self.assertFalse((self.kept / "renew.sh.new").exists())

    def test_status_says_since_when_updates_fail(self):
        self.updating()
        self.assertNotIn("failing", self.run_script("--status").stdout)
        self.run_script(build_error="it does not compile")
        (self.kept / "failing").write_text("2027-01-01 10:00")
        self.run_script(build_error="it does not compile", runs=[["ccc", "success"]])
        self.assertIn("failing since 2027-01-01 10:00", self.run_script("--status").stdout)
        (self.kept / "failed").unlink()
        self.run_script()
        self.assertNotIn("failing", self.run_script("--status").stdout)

    def test_updates_can_be_turned_off(self):
        self.updating()
        self.run_script(tunnel="unavailable")
        self.run_script("--no-updates")
        self.run_script()
        self.assertNotIn("curl", self.calls)
        self.assert_untouched()
        self.assertFalse((self.home / "Library/Caches/com.tidemusic.renew-iphone").exists())


if __name__ == "__main__":
    unittest.main()
