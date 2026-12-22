"""Prepare Tide's WinGet update from a published release, and optionally submit it.

Without --submit this only downloads the public installer, writes the manifests
under .local/ and validates them. --submit opens a public pull request against
microsoft/winget-pkgs and needs the owner's approval for that version.
"""
import argparse
import importlib.util
import json
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile
import urllib.request

from release_tide import (GITHUB, ROOT, SETUP, VERSION, ReleaseError, command, gh,
                          newer_public_releases, require, sha256)

UPSTREAM = "microsoft/winget-pkgs"
FORK = "yotam1001/winget-pkgs"
PACKAGE = "TideMusic.Tide"
FOLDER = "manifests/t/TideMusic/Tide"

_spec = importlib.util.spec_from_file_location(
    "generate_winget_manifests", Path(__file__).with_name("generate-winget-manifests.py"))
manifests = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(manifests)


def github(*args, body=None):
    """Call the GitHub API, sending `body` as JSON when given."""
    if body is None:
        return json.loads(command("gh", "api", *args, capture=True))
    with tempfile.TemporaryDirectory() as temp:
        request = Path(temp) / "body.json"
        request.write_text(json.dumps(body), encoding="utf-8")
        return json.loads(command("gh", "api", *args, "--input", request, capture=True))


def published_digest(version):
    """SHA-256 GitHub reports for the public setup of the newest stable release."""
    tag = f"v{version}"
    release = json.loads(gh("release", "view", tag, "--json", "assets,isDraft,isPrerelease"))
    require(not release["isDraft"] and not release["isPrerelease"],
            f"{tag} is not a published stable release.")
    newer = newer_public_releases(json.loads(gh(
        "release", "list", "--limit", "100", "--json", "tagName,isDraft,isPrerelease")), tag)
    require(not newer, f"{tag} is older than published {', '.join(sorted(newer))}.")
    digests = [asset["digest"] or "" for asset in release["assets"] if asset["name"] == SETUP]
    require(len(digests) == 1 and re.fullmatch(r"sha256:[a-f0-9]{64}", digests[0]),
            f"GitHub lacks a verified digest for {SETUP}.")
    return digests[0].removeprefix("sha256:")


def prepare(version, work):
    """Write and validate manifests for the exact installer the public can download."""
    digest = published_digest(version)
    url = f"{GITHUB}/releases/download/v{version}/{SETUP}"
    output = work / version
    work.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=work) as temp:
        installer = Path(temp) / SETUP
        request = urllib.request.Request(url, headers={"User-Agent": "Tide release verification"})
        with urllib.request.urlopen(request, timeout=60) as reply, installer.open("wb") as stream:
            shutil.copyfileobj(reply, stream)
        require(sha256(installer) == digest, "The public installer differs from GitHub's digest.")
        fresh = Path(temp) / "manifest"
        manifests.generate(installer, version, url, fresh)
        command("winget", "validate", "--manifest", fresh, "--disable-interactivity")
        output.mkdir(exist_ok=True)
        for path in fresh.iterdir():
            path.replace(output / path.name)
    return output


def submit(version, directory):
    """Open the WinGet pull request from the owner's fork, as a single commit."""
    listed = {item["name"] for item in github(f"repos/{UPSTREAM}/contents/{FOLDER}")}
    require(version not in listed, f"{PACKAGE} {version} is already in the WinGet repository.")
    opened = json.loads(command(
        "gh", "pr", "list", "--repo", UPSTREAM, "--state", "open",
        "--search", f"{PACKAGE} in:title", "--json", "title,url", capture=True))
    # An older pending update should be dealt with first, not raced.
    require(not opened, "A Tide WinGet pull request is already open: "
            + ", ".join(item["url"] for item in opened))

    names = [f"{PACKAGE}{suffix}.yaml" for suffix in ("", ".installer", ".locale.en-US")]
    require(sorted(path.name for path in directory.iterdir()) == sorted(names),
            f"Expected only Tide's three manifests in {directory}.")
    title = f"Update: {PACKAGE} to {version}"
    branch = f"tide-{version}"
    github(f"repos/{FORK}/merge-upstream", body={"branch": "master"})
    base = github(f"repos/{FORK}/git/ref/heads/master")["object"]["sha"]
    tree = github(f"repos/{FORK}/git/trees", body={"base_tree": base, "tree": [
        {"path": f"{FOLDER}/{version}/{name}", "mode": "100644", "type": "blob",
         "content": (directory / name).read_text("utf-8")} for name in names]})["sha"]
    commit = github(f"repos/{FORK}/git/commits",
                    body={"message": title, "tree": tree, "parents": [base]})["sha"]
    # No pull request is open, so an existing branch is left from an interrupted run.
    refs = github(f"repos/{FORK}/git/matching-refs/heads/{branch}")
    if any(ref["ref"] == f"refs/heads/{branch}" for ref in refs):
        github(f"repos/{FORK}/git/refs/heads/{branch}", "--method", "PATCH",
               body={"sha": commit, "force": True})
    else:
        github(f"repos/{FORK}/git/refs", body={"ref": f"refs/heads/{branch}", "sha": commit})
    body = f"""## Description

Updates {PACKAGE} to {version}. Release notes: {GITHUB}/releases/tag/v{version}

`InstallerSha256` was computed from the public `{SETUP}` download and matches the
SHA-256 GitHub reports for the release asset.

## Manifest checklist

- [x] Checked that there aren't other open pull requests for this package
- [x] This PR only modifies one (1) manifest
- [x] Validated with `winget validate --manifest <path>`
- [ ] Tested with `winget install --manifest <path>`
- [x] Manifest conforms to the {manifests.SCHEMA} schema
"""
    return command("gh", "pr", "create", "--repo", UPSTREAM, "--base", "master",
                   "--head", f"{FORK.split('/')[0]}:{branch}", "--title", title, "--body", body,
                   capture=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("version", help="Published numeric version without the v prefix")
    parser.add_argument("--submit", action="store_true",
                        help="Open the public pull request after the owner approves it")
    args = parser.parse_args()
    if not re.fullmatch(VERSION, args.version):
        parser.error("Use a numeric major.minor.patch version.")
    try:
        directory = prepare(args.version, ROOT / ".local" / "winget")
        print(f"Validated manifests: {directory}")
        if args.submit:
            print(submit(args.version, directory))
        else:
            print("Not submitted. Add --submit once the owner approves the pull request.")
        return 0
    except (ReleaseError, OSError, ValueError, subprocess.CalledProcessError) as error:
        print(error, file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main())
