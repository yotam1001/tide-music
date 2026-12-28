"""Check that a failed release preparation leaves no tracked edits behind for retry."""
from datetime import date
from pathlib import Path
import json
import os
import subprocess
import sys
import tempfile
import unittest
from unittest import mock

import release_tide


def run_git(cwd, *args):
    return subprocess.run(["git", *args], cwd=cwd, check=True, capture_output=True, text=True).stdout


class PrepareRollbackTests(unittest.TestCase):
    def make_checkout(self, root):
        origin = root / "origin.git"
        work = root / "work"
        run_git(root, "init", "--bare", "--initial-branch=main", str(origin))
        work.mkdir()
        run_git(work, "init", "--initial-branch=main")
        run_git(work, "config", "user.email", "test@example.invalid")
        run_git(work, "config", "user.name", "Test")
        (work / "Cargo.toml").write_text('[workspace.package]\nversion = "0.1.0"\n', "utf-8")
        (work / "Cargo.lock").write_text('[[package]]\nname = "tide-core"\nversion = "0.1.0"\n', "utf-8")
        (work / "experiments/jam").mkdir(parents=True)
        (work / "experiments/jam/Cargo.lock").write_text('[[package]]\nname = "tide-jam"\nversion = "0.1.0"\n', "utf-8")
        (work / "CHANGELOG.md").write_text("# Changelog\n\n## Unreleased\n\n- Change.\n", "utf-8")
        run_git(work, "add", "--", ".")
        run_git(work, "commit", "-m", "initial")
        run_git(work, "remote", "add", "origin", str(origin))
        run_git(work, "push", "-u", "origin", "main")
        return work

    def prepare(self, work, when, keep=(), **python):
        args = mock.Mock(version="0.2.0", date=when, pin=[], keep=list(keep))
        with mock.patch.object(release_tide, "ROOT", work), \
                mock.patch.object(release_tide, "gh", return_value="[]"), \
                mock.patch.object(release_tide, "python", **python):
            release_tide.Release(args).prepare()

    def test_failed_check_leaves_clean_tree_for_retry(self):
        with tempfile.TemporaryDirectory(prefix="tide-release-test-") as temporary:
            work = self.make_checkout(Path(temporary).resolve())
            with self.assertRaises(release_tide.ReleaseError):
                self.prepare(work, date(2026, 11, 18),
                             side_effect=release_tide.ReleaseError("injected check failure"))
            status = run_git(work, "status", "--porcelain", "--untracked-files=no")
            self.assertEqual(status, "", "Tracked edits left behind for retry")
            self.assertEqual(run_git(work, "rev-parse", "--abbrev-ref", "HEAD").strip(), "release/0.2.0")

            self.prepare(work, date(2026, 11, 18), return_value=None)
            self.assertEqual(run_git(work, "show", "-s", "--format=%s", "HEAD").strip(), "Release 0.2.0")

    def test_other_mentions_of_the_old_version_are_reviewed_and_left_alone(self):
        with tempfile.TemporaryDirectory(prefix="tide-release-test-") as temporary:
            work = self.make_checkout(Path(temporary).resolve())
            manifest = work / "bucket.json"
            manifest.write_text('{"url": "v0.1.0/TideSetup.exe"}\n', "utf-8")
            run_git(work, "add", "bucket.json")
            run_git(work, "commit", "-m", "manifest of the published version")
            run_git(work, "push", "origin", "main")
            with self.assertRaisesRegex(release_tide.ReleaseError, "bucket.json"):
                self.prepare(work, date(2026, 11, 18), return_value=None)
            self.prepare(work, date(2026, 11, 18), keep=["bucket.json"], return_value=None)
            self.assertIn("v0.1.0", manifest.read_text("utf-8"))
            self.assertIn("0.2.0", (work / "Cargo.toml").read_text("utf-8"))

    def test_concurrent_edits_survive_validation(self):
        with tempfile.TemporaryDirectory() as temporary:
            work = self.make_checkout(Path(temporary).resolve())
            changelog = work / "CHANGELOG.md"

            def edit_during_check(*args, cwd):
                self.assertNotEqual(cwd, work)
                changelog.write_bytes(b"staged by user\n")
                run_git(work, "add", "CHANGELOG.md")
                changelog.write_bytes(b"edited again\n")

            with self.assertRaisesRegex(release_tide.ReleaseError, "CHANGELOG.md"):
                self.prepare(work, date(2026, 11, 18), side_effect=edit_during_check)
            self.assertEqual(run_git(work, "show", ":CHANGELOG.md"), "staged by user\n")
            self.assertEqual(changelog.read_bytes(), b"edited again\n")
            self.assertEqual(run_git(work, "rev-parse", "HEAD"), run_git(work, "rev-parse", "origin/main"))

    def test_retry_after_process_exits_during_validation(self):
        with tempfile.TemporaryDirectory() as temporary:
            work = self.make_checkout(Path(temporary).resolve())
            child = """
import os, sys
from datetime import date
from pathlib import Path
from types import SimpleNamespace
import release_tide as tide

tide.ROOT = Path(sys.argv[1])
tide.gh = lambda *args: "[]"
tide.python = lambda *args, **kwargs: os._exit(27)
tide.Release(SimpleNamespace(version="0.2.0", date=date.today(), pin=[], keep=[])).prepare()
"""
            result = subprocess.run([sys.executable, "-c", child, str(work)],
                                    cwd=Path(__file__).resolve().parent,
                                    env={**os.environ, "TMPDIR": temporary, "TEMP": temporary, "TMP": temporary})
            self.assertEqual(result.returncode, 27)
            self.assertEqual(run_git(work, "status", "--porcelain"), "")
            self.prepare(work, date.today())
            self.assertEqual(run_git(work, "show", "-s", "--format=%s", "HEAD").strip(), "Release 0.2.0")


class LatestOrderTests(unittest.TestCase):
    """A stale draft must never be promoted over a newer public Latest."""

    RELEASES = [
        {"tagName": "v0.5.0", "isDraft": False, "isPrerelease": False, "isLatest": True},
        {"tagName": "v0.4.9", "isDraft": True, "isPrerelease": False, "isLatest": False},
        {"tagName": "v0.4.8", "isDraft": False, "isPrerelease": False, "isLatest": False},
        {"tagName": "v0.6.0", "isDraft": False, "isPrerelease": True, "isLatest": False},
    ]

    def release(self, version, view):
        args = mock.Mock(version=version)
        release = release_tide.Release(args)
        listing = json.dumps(self.RELEASES)
        calls = []

        def gh(*command):
            calls.append(command)
            if command[:2] == ("release", "list"):
                return listing
            if command[:2] == ("release", "edit"):
                return "edited"
            raise AssertionError(f"unexpected gh call {command}")

        for patch in (
            mock.patch.object(release_tide, "gh", side_effect=gh),
            mock.patch.object(release, "verify_release_assets", return_value=(view, {"x": "y"})),
            mock.patch.object(release, "windows_dir", return_value=Path(self.temp)),
            mock.patch.object(release, "merge_sha", return_value="abc"),
            mock.patch.object(release_tide, "git", return_value="abc	refs/tags/v" + version),
        ):
            patch.start()
            self.addCleanup(patch.stop)
        (Path(self.temp) / "verified-release-digests.json").write_text(json.dumps({"x": "y"}), "ascii")
        return release, calls

    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.temp = temporary.name

    def test_older_draft_is_rejected_before_editing_the_release(self):
        release, calls = self.release("0.4.9", {"isDraft": True})
        with self.assertRaisesRegex(release_tide.ReleaseError, "older than published v0.5.0"):
            release.publish()
        self.assertFalse([call for call in calls if call[:2] == ("release", "edit")],
                         "The stale draft was edited before the Latest check")

    def test_newer_draft_is_promoted(self):
        release, calls = self.release("0.5.1", {"isDraft": True})
        release.publish()
        self.assertEqual(len([call for call in calls if call[:2] == ("release", "edit")]), 1)

    def test_prereleases_and_drafts_do_not_block_and_odd_tags_do(self):
        self.assertEqual(release_tide.newer_public_releases(self.RELEASES, "v0.5.1"), [])
        self.assertEqual(release_tide.newer_public_releases(self.RELEASES, "v0.4.9"), ["v0.5.0"])
        odd = [{"tagName": "nightly", "isDraft": False, "isPrerelease": False, "isLatest": True}]
        self.assertEqual(release_tide.newer_public_releases(odd, "v0.5.1"), ["nightly"])

    def test_verify_rejects_a_downgraded_latest(self):
        release, _ = self.release("0.4.9", {"isDraft": False})
        with self.assertRaisesRegex(release_tide.ReleaseError, "backward"):
            release.verify()


class LinuxReleaseRunTests(unittest.TestCase):
    """A manual rebuild counts only if it built the release tag's own commit."""

    SHA, OTHER = "a" * 40, "b" * 40

    def push(self, conclusion="failure", status="completed"):
        return {"databaseId": 1, "url": "push", "headSha": self.SHA, "headBranch": "v1.0.0",
                "event": "push", "status": status, "conclusion": conclusion}

    def rebuild(self, **changes):
        return {"databaseId": 2, "url": "rebuild", "displayTitle": "Linux release v1.0.0",
                "headBranch": "main", "event": "workflow_dispatch", "status": "completed",
                "conclusion": "success", **changes}

    def find(self, push, rebuilds, built=SHA):
        def gh(*command):
            if command[:2] == ("run", "view"):
                return ("build\tConfirm\techo \"Tagged source: $head\"\n"
                        f"build\tConfirm\t2026-12-22T00:00:00Z Tagged source: {built}\n")
            return json.dumps(rebuilds if "workflow_dispatch" in command else [push])

        with mock.patch.object(release_tide, "gh", side_effect=gh):
            return release_tide.linux_release_run(self.SHA, "v1.0.0")["databaseId"]

    def refuses(self, message, *args, **kwargs):
        with self.assertRaisesRegex(release_tide.ReleaseError, message):
            self.find(*args, **kwargs)

    def test_successful_tag_run_is_preferred(self):
        self.assertEqual(self.find(self.push("success"), [self.rebuild()]), 1)

    def test_rebuild_of_the_same_commit_is_accepted(self):
        self.assertEqual(self.find(self.push(), [self.rebuild()]), 2)

    def test_rebuild_of_another_commit_is_refused(self):
        self.refuses("did not build", self.push(), [self.rebuild()], built=self.OTHER)

    def test_rebuild_without_a_recorded_commit_is_refused(self):
        self.refuses("did not build", self.push(), [self.rebuild()], built="")

    def test_other_titles_and_branches_are_ignored(self):
        for changes in ({"displayTitle": "Linux release v0.4.4"}, {"headBranch": "feature"}):
            self.refuses("linux-release.yml failed", self.push(), [self.rebuild(**changes)])

    def test_newest_rebuild_must_have_passed(self):
        self.refuses("rebuild of v1.0.0 failed", self.push(),
                     [self.rebuild(conclusion="failure"), self.rebuild(databaseId=3)])

    def test_running_builds_are_pending(self):
        with self.assertRaises(release_tide.Pending):
            self.find(self.push(status="in_progress"), [self.rebuild()])
        with self.assertRaises(release_tide.Pending):
            self.find(self.push(), [self.rebuild(status="in_progress")])


if __name__ == "__main__":
    unittest.main()
