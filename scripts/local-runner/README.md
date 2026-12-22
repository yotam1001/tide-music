# Local CI runners

Windows and Linux jobs run on the maintainer's PC. Two repository variables
choose the runner; delete one to send its jobs back to GitHub-hosted machines:

| Variable | Value | Hosted fallback |
|---|---|---|
| `TIDE_WINDOWS_RUNNER` | `tide-windows` | `windows-latest` |
| `TIDE_LINUX_RUNNER` | `tide-linux` | `ubuntu-22.04` / `ubuntu-latest` |

Delete the variables when the PC will be off for long: jobs wait for an offline
runner instead of falling back by themselves.

Always hosted: every Mac build and test, and **Real Windows install/update/remove**,
which replaces and removes the installed app and refuses any other machine.

## Security

This repository is public, so a forked pull request must never run here.

- Workflows send forked pull requests to hosted machines.
- A fork can edit the workflow, so `job-started.*` also refuses its jobs before
  any step runs. The runner uses a copy outside the checkout.
- The repository requires approval before any outside contributor's workflow
  runs. Read workflow changes before approving.

Windows jobs run as the signed-in user. Linux jobs run in their own WSL
distribution without access to Windows drives.

## Setup

1. Put the GitHub Actions runner in `<root>\runner`, and PowerShell 7, a Python
   3.12 environment and a separate Cargo/Rustup home beside it. List them in
   `runner\.path`, with Git's `bin` before `System32` so `bash` is Git Bash.
2. Copy `job-started.ps1` and `start.ps1` to `<root>`. In `runner\.env`, set
   `CARGO_HOME`, `RUSTUP_HOME` and `ACTIONS_RUNNER_HOOK_JOB_STARTED`.
3. Install Ubuntu 22.04 as a WSL distribution named `tide-ci` and run
   `setup-linux.sh` in it as root. Install the runner in `/home/ci/runner` as a
   service, with `job-started.sh` in `/home/ci` as its hook.
4. Register them with the labels `tide-windows` and `tide-linux`.
5. Run `start.ps1` at sign-in from the Startup folder.
