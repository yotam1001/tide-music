# Runs before every job on the maintainer's Windows runner (outside the checkout).
$ErrorActionPreference = 'Stop'
# The runner writes this file. Never run another repository's pull request here.
$taskEvent = Get-Content -LiteralPath $env:GITHUB_EVENT_PATH -Raw -Encoding utf8 | ConvertFrom-Json
if ($taskEvent.pull_request -and $taskEvent.pull_request.head.repo.full_name -cne $env:GITHUB_REPOSITORY) {
    throw 'Refusing a forked pull request on the local runner.'
}
if ([IO.DriveInfo]::new([IO.Path]::GetPathRoot($env:GITHUB_WORKSPACE)).AvailableFreeSpace -lt 15GB) {
    throw 'The local runner needs 15 GB of free disk space. Nothing was deleted.'
}
