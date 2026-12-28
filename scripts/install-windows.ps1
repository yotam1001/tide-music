#requires -Version 5.1
[CmdletBinding()]
param(
    [ValidateSet('Install','Uninstall')][string]$Mode = 'Install',
    [string]$InstallRoot = (Join-Path $env:LOCALAPPDATA 'Programs/Tide'),
    [ValidateSet('None','Firefox','Chrome','Edge')][string]$Browser = 'None',
    [string]$ChromiumExtensionId,
    [ValidatePattern('^[0-9][A-Za-z0-9.+-]{0,63}$')][string]$AppVersion,
    [switch]$Interactive,
    [switch]$PreflightOnly,
    [switch]$CloseRunningPlayers
)
$ErrorActionPreference = 'Stop'
[Console]::OutputEncoding = [Text.UTF8Encoding]::new($false)
$ProgressPreference = 'SilentlyContinue'
. (Join-Path $PSScriptRoot 'install-common.ps1')
$taskInstallRoot = [IO.Path]::GetFullPath($InstallRoot).TrimEnd('\')
$taskShortcuts = Join-Path ([Environment]::GetFolderPath('Programs')) 'Tide'
if ($CloseRunningPlayers -and ($Mode -ne 'Install' -or $PreflightOnly -or $Interactive)) { throw 'Closing player windows is allowed only for a committed non-interactive update.' }
if ($PreflightOnly -and ($Mode -ne 'Install' -or $Interactive)) { throw 'PreflightOnly supports non-interactive installation checks only.' }
if (!$env:PROCESSOR_ARCHITEW6432 -and $env:PROCESSOR_ARCHITECTURE -ne 'AMD64') { throw 'This preview supports Windows x64.' }
if ($Mode -eq 'Uninstall') {
    # Windows keeps the process working directory open. Leave the owned install
    # tree before deleting it, including when invoked by an older shortcut.
    [Environment]::CurrentDirectory = $env:SystemRoot
    Set-Location -LiteralPath $env:SystemRoot
    Uninstall-Tide $taskInstallRoot $taskShortcuts
    exit
}
$taskPackage = Split-Path -Parent $PSScriptRoot
$taskVersion = $AppVersion
if (!$taskVersion) {
    # The ZIP launcher passes no version, so register the packaged player's own.
    $taskVersion = [Diagnostics.FileVersionInfo]::GetVersionInfo((Join-Path $taskPackage 'tide-music.exe')).ProductVersion
    if ($taskVersion -notmatch '^[0-9][A-Za-z0-9.+-]{0,63}$') { throw 'The packaged Tide player has no valid version. Download the package again.' }
}
if ($Interactive) {
    Write-Host 'Tide preview setup (per user; internet required; no administrator access).'
    Write-Host 'Playback tools and a private Python runtime will be downloaded. Saved sessions are preserved.'
    Write-Host 'Optional browser helper: install the companion extension separately first. Firefox/Zen public onboarding remains unverified.'
    $taskAnswer = Read-Host 'Browser helper [None / Chrome / Edge / Firefox] (Enter keeps the existing choice on update)'
    if ($taskAnswer) {
        if ($taskAnswer -notin @('None','Chrome','Edge','Firefox')) { throw 'Unrecognised browser choice.' }
        $Browser = $taskAnswer
    }
    if ($Browser -in @('Chrome','Edge')) { $ChromiumExtensionId = Read-Host 'Paste the exact 32-letter ID shown for the installed Tide companion extension' }
}
if ($PreflightOnly) {
    Test-TideInstall $taskPackage $taskInstallRoot $taskShortcuts $Browser $ChromiumExtensionId $taskVersion
} else {
    Install-Tide $taskPackage $taskInstallRoot $taskShortcuts $Browser $ChromiumExtensionId $taskVersion -CloseRunningPlayers:$CloseRunningPlayers
}
