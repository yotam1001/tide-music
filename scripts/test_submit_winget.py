import hashlib
import io
import json
from pathlib import Path
import tempfile
import unittest
from unittest import mock

import submit_winget
from release_tide import ReleaseError

SETUP = b"MZ tide setup"
DIGEST = hashlib.sha256(SETUP).hexdigest()


class PrepareTests(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.work = Path(temporary.name) / "winget"

    def prepare(self, draft=False, served=SETUP, releases=()):
        def gh(*args):
            if args[:2] == ("release", "view"):
                return json.dumps({"isDraft": draft, "isPrerelease": False, "assets": [
                    {"name": "TideSetup.exe", "digest": f"sha256:{DIGEST}"}]})
            return json.dumps(list(releases))

        with mock.patch.object(submit_winget, "gh", side_effect=gh), \
                mock.patch.object(submit_winget, "command") as command, \
                mock.patch.object(submit_winget.urllib.request, "urlopen",
                                  return_value=io.BytesIO(served)):
            return submit_winget.prepare("1.2.3", self.work), command

    def test_manifests_describe_the_public_installer_and_can_be_rebuilt(self):
        for _ in range(2):
            output, command = self.prepare()
            self.assertEqual(command.call_args.args[:2], ("winget", "validate"))
        self.assertEqual(len(list(output.iterdir())), 3)
        text = (output / "TideMusic.Tide.installer.yaml").read_text("utf-8")
        self.assertIn(f"InstallerSha256: {DIGEST.upper()}", text)
        self.assertIn("/releases/download/v1.2.3/TideSetup.exe", text)

    def test_drafts_changed_downloads_and_old_versions_are_rejected(self):
        with self.assertRaisesRegex(ReleaseError, "not a published"):
            self.prepare(draft=True)
        with self.assertRaisesRegex(ReleaseError, "differs from GitHub"):
            self.prepare(served=b"MZ something else")
        with self.assertRaisesRegex(ReleaseError, "older than published v1.3.0"):
            self.prepare(releases=[{"tagName": "v1.3.0", "isDraft": False, "isPrerelease": False}])
        self.assertFalse((self.work / "1.2.3").exists())


class SubmitTests(unittest.TestCase):
    def submit(self, listed=("1.2.2",), opened=(), branch_exists=False):
        calls = []

        def github(path, *args, body=None):
            calls.append((path, args, body))
            if "/contents/" in path:
                return [{"name": name} for name in listed]
            if "/matching-refs/" in path:
                # GitHub matches by prefix, so a longer version can also appear.
                names = ["tide-1.2.30"] + (["tide-1.2.3"] if branch_exists else [])
                return [{"ref": f"refs/heads/{name}"} for name in names]
            return {"sha": "new", "object": {"sha": "base"}}

        def command(*args, capture=False):
            calls.append(args)
            return json.dumps(list(opened)) if args[:3] == ("gh", "pr", "list") else "created"

        with tempfile.TemporaryDirectory() as temp:
            for suffix in ("", ".installer", ".locale.en-US"):
                (Path(temp) / f"TideMusic.Tide{suffix}.yaml").write_text("x", "utf-8")
            with mock.patch.object(submit_winget, "github", side_effect=github), \
                    mock.patch.object(submit_winget, "command", side_effect=command):
                try:
                    submit_winget.submit("1.2.3", Path(temp))
                finally:
                    self.calls = calls

    def writes(self):
        return [call for call in self.calls if call[2] and isinstance(call[2], dict)]

    def test_listed_or_pending_versions_stop_before_any_write(self):
        for options in ({"listed": ("1.2.3",)}, {"opened": ({"title": "t", "url": "u"},)}):
            with self.assertRaises(ReleaseError):
                self.submit(**options)
            self.assertEqual(self.writes(), [])

    def test_one_commit_holds_only_the_three_manifests(self):
        self.submit()
        tree = next(body for path, _, body in self.writes() if path.endswith("/git/trees"))
        self.assertEqual(tree["base_tree"], "base")
        self.assertEqual({Path(item["path"]).parent.as_posix() for item in tree["tree"]},
                         {"manifests/t/TideMusic/Tide/1.2.3"})
        self.assertEqual(len(tree["tree"]), 3)
        self.assertTrue(self.writes()[-1][0].endswith("/git/refs"))
        self.assertIn("yotam1001:tide-1.2.3", self.calls[-1])

    def test_interrupted_submission_reuses_its_branch(self):
        self.submit(branch_exists=True)
        self.assertEqual(self.writes()[-1][1], ("--method", "PATCH"))


if __name__ == "__main__":
    unittest.main()
