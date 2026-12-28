#requires -Version 7.0
<#
.SYNOPSIS
Opt-in real installation probe for a disposable GitHub-hosted Windows runner.
.DESCRIPTION
Installs, updates, launches and uninstalls the supplied verified preview package.
Uses real current-user Windows integration with a synthetic Chrome extension ID;
it never opens a browser or imports an account. This does not test Chrome
extension installation or authenticated session transfer. Evidence remains
in RUNNER_TEMP even after a failure. Never run this on a personal Windows machine.
#>
[CmdletBinding()]
param([Parameter(Mandatory = $true)][string]$PackageRoot,
      [Parameter(Mandatory = $true)][string]$SetupExecutable,
      [string]$PreviousPackageRoot)
Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

# All device mutations, including scratch creation, must follow these checks.
if ($env:GITHUB_ACTIONS -cne 'true' -or $env:RUNNER_ENVIRONMENT -cne 'github-hosted') {
    throw 'This opt-in probe requires a disposable GitHub-hosted Actions runner.'
}
if (![OperatingSystem]::IsWindows() -or ![Environment]::Is64BitProcess -or
    [Runtime.InteropServices.RuntimeInformation]::OSArchitecture -ne [Runtime.InteropServices.Architecture]::X64) {
    throw 'This probe requires a Windows x64 process and operating system.'
}
if (!$env:RUNNER_TEMP -or !$env:LOCALAPPDATA) { throw 'Required hosted-runner directories are unavailable.' }

$taskPackage = [IO.Path]::GetFullPath($PackageRoot)
$taskSetup = [IO.Path]::GetFullPath($SetupExecutable)
if (!(Test-Path -LiteralPath $taskSetup -PathType Leaf)) { throw 'The verified graphical setup is required.' }
$taskInstaller = Join-Path $taskPackage 'scripts/install-windows.ps1'
$taskCommon = Join-Path $taskPackage 'scripts/install-common.ps1'
foreach ($required in @($taskInstaller, $taskCommon, (Join-Path $taskPackage 'tide-session-host.exe'))) {
    if (!(Test-Path -LiteralPath $required -PathType Leaf)) { throw 'A current preview package including its native host is required.' }
}
. $taskCommon
Assert-TidePlainPath $taskPackage
Get-TideVerifiedPayload $taskPackage | Out-Null

$taskInstallRoot = [IO.Path]::GetFullPath((Join-Path $env:LOCALAPPDATA 'Programs/Tide'))
$taskShortcutRoot = Join-Path ([Environment]::GetFolderPath('Programs')) 'Tide'
$taskHostSuffixes = @(
    'Software\Mozilla\NativeMessagingHosts\org.tidemusic.session',
    'Software\Google\Chrome\NativeMessagingHosts\org.tidemusic.session',
    'Software\Chromium\NativeMessagingHosts\org.tidemusic.session',
    'Software\Microsoft\Edge\NativeMessagingHosts\org.tidemusic.session'
)
$taskUninstallSuffix = 'Software\Microsoft\Windows\CurrentVersion\Uninstall\TideMusic'
function Test-CleanRegistryKey([Microsoft.Win32.RegistryHive]$Hive, [Microsoft.Win32.RegistryView]$View, [string]$Subkey) {
    $base = [Microsoft.Win32.RegistryKey]::OpenBaseKey($Hive, $View)
    try {
        $key = $base.OpenSubKey($Subkey)
        if ($null -eq $key) { return $false }
        $key.Dispose()
        return $true
    } finally { $base.Dispose() }
}
foreach ($path in @($taskInstallRoot, $taskShortcutRoot)) {
    Assert-TidePlainPath $path
    if (Test-Path -LiteralPath $path) { throw 'Existing Tide installation or Start-menu folder detected; no changes made.' }
}
foreach ($hive in @([Microsoft.Win32.RegistryHive]::CurrentUser, [Microsoft.Win32.RegistryHive]::LocalMachine)) {
    foreach ($view in @([Microsoft.Win32.RegistryView]::Registry64, [Microsoft.Win32.RegistryView]::Registry32)) {
        foreach ($subkey in @($taskUninstallSuffix) + $taskHostSuffixes) {
            if (Test-CleanRegistryKey $hive $view $subkey) {
                throw 'Existing Tide uninstall or native-host registration detected; no changes made.'
            }
        }
    }
}

# Retain only synthetic account-free fixtures and diagnostic evidence. No recursive
# deletion is performed by this probe; removal uses the package ownership logic.
Assert-TidePlainPath $env:RUNNER_TEMP
$taskEvidence = Join-Path ([IO.Path]::GetFullPath($env:RUNNER_TEMP)) ('tide-clean-windows-' + [Guid]::NewGuid().ToString('N'))
if (Test-Path -LiteralPath $taskEvidence) { throw 'Probe evidence destination already exists.' }
[IO.Directory]::CreateDirectory($taskEvidence) | Out-Null
$taskIsolatedProfile = Join-Path $taskEvidence 'appdata'
$taskSentinelDirectory = Join-Path $taskIsolatedProfile 'TideMusic'
[IO.Directory]::CreateDirectory($taskSentinelDirectory) | Out-Null
$taskSettings = Join-Path $taskSentinelDirectory 'settings.json'
$taskSentinel = '{"queue":{"tracks":[],"current":null},"light_mode":false,"compact_mode":false,"autoplay":false,"check_updates":false,"history_feedback":true,"discord_presence":true,"volume":0,"repeat":false}'
[IO.File]::WriteAllText($taskSettings, $taskSentinel, [Text.UTF8Encoding]::new($false))
$taskExtensionId = 'abcdefghijklmnopabcdefghijklmnop' # Deliberately synthetic: not a browser installation.
$taskExpectedOrigin = 'chrome-extension://' + $taskExtensionId + '/'
$taskPowerShell = Join-Path $env:SystemRoot 'System32/WindowsPowerShell/v1.0/powershell.exe'

function Invoke-CleanChild([string]$Executable, [string[]]$Arguments, [string]$Label, [int]$TimeoutSeconds = 1800, [string]$RawArguments = '', [string]$WorkingDirectory = $taskPackage, [int]$ExpectedExitCode = 0) {
    if ($Label -notmatch '^[a-z0-9-]+$') { throw 'Invalid diagnostic label.' }
    $info = [Diagnostics.ProcessStartInfo]::new()
    $info.FileName = $Executable
    $info.WorkingDirectory = $WorkingDirectory
    $info.UseShellExecute = $false
    $info.CreateNoWindow = $true
    $info.RedirectStandardOutput = $true
    $info.RedirectStandardError = $true
    if ($RawArguments) {
        if ($Arguments.Count) { throw 'Choose either structured or registered arguments.' }
        $info.Arguments = $RawArguments
    } else { foreach ($argument in $Arguments) { $info.ArgumentList.Add($argument) } }
    foreach ($name in @($info.Environment.Keys)) {
        if ($name -like 'TIDE_*' -or $name -like 'PYTHON*' -or $name -like 'SLINT_*') { $info.Environment.Remove($name) | Out-Null }
    }
    $info.Environment['APPDATA'] = $taskIsolatedProfile
    if ([IO.Path]::GetFileName($Executable) -ieq 'powershell.exe') {
        $info.Environment['PSModulePath'] = Join-Path $env:SystemRoot 'System32/WindowsPowerShell/v1.0/Modules'
    }
    $process = [Diagnostics.Process]::new()
    $process.StartInfo = $info
    try {
        if (!$process.Start()) { throw 'Probe child could not start.' }
        $outTask = $process.StandardOutput.ReadToEndAsync()
        $errTask = $process.StandardError.ReadToEndAsync()
        $finished = $process.WaitForExit($TimeoutSeconds * 1000)
        if (!$finished) {
            # Only the exact child created above and its descendants are stopped.
            $process.Kill($true)
            if (!$process.WaitForExit(15000)) { throw 'Timed-out probe child could not be stopped.' }
        }
        if (![Threading.Tasks.Task]::WaitAll([Threading.Tasks.Task[]]@($outTask, $errTask), 15000)) {
            throw 'Probe child output did not finish within its bound.'
        }
        $stdout = $outTask.GetAwaiter().GetResult()
        $stderr = $errTask.GetAwaiter().GetResult()
        [IO.File]::WriteAllText((Join-Path $taskEvidence ($Label + '.stdout.log')), $stdout)
        [IO.File]::WriteAllText((Join-Path $taskEvidence ($Label + '.stderr.log')), $stderr)
        if (!$finished) { throw 'Probe child exceeded its time limit; evidence preserved.' }
        if ($process.ExitCode -ne $ExpectedExitCode) { throw 'Probe child returned an unexpected exit code; evidence preserved.' }
        Write-Host ('PASS ' + $Label)
        return $stdout
    } finally { $process.Dispose() }
}
function Assert-CleanSentinel {
    if (!(Test-Path -LiteralPath $taskSettings -PathType Leaf)) {
        throw 'Installation, update or removal deleted the synthetic saved settings.'
    }
    # A normal startup records launch/prompt state and serializes default fields.
    # Compare every original preference, allowing those additive application fields.
    $expected = $taskSentinel | ConvertFrom-Json
    $actual = Get-Content -LiteralPath $taskSettings -Raw | ConvertFrom-Json
    foreach ($property in $expected.PSObject.Properties) {
        $value = $actual.PSObject.Properties[$property.Name]
        if (!$value) { throw ('Saved preference disappeared: ' + $property.Name) }
        if ($property.Name -eq 'queue') {
            if (($value.Value | ConvertTo-Json -Depth 20 -Compress) -cne
                ($property.Value | ConvertTo-Json -Depth 20 -Compress)) {
                throw 'Synthetic saved queue changed.'
            }
        } elseif ($value.Value -ne $property.Value) {
            throw ('Synthetic saved preference changed: ' + $property.Name)
        }
    }
}
function Assert-CleanInstallation([string]$Version, [string]$Browser = 'Chrome') {
    $state = Get-TideInstallState $taskInstallRoot
    if (!$state -or $state.AppVersion -ne $Version -or $state.Browser -ne $Browser -or
        [string]$state.ExtensionId -ne $(if ($Browser -eq 'Chrome') { $taskExtensionId } else { '' })) {
        throw 'Installed ownership record differs from the requested probe installation.'
    }
    $release = Get-TideChild $taskInstallRoot ('releases/' + $state.Release)
    foreach ($relative in @('tide-music.exe', 'tide-session-host.exe', 'tools/mpv.exe', 'tools/yt-dlp.exe',
        'tools/deno.exe', '.tools/provider-venv/Scripts/python.exe', 'helpers/youtube_music.py', '.tide-release.json')) {
        if (!(Test-Path -LiteralPath (Get-TideChild $release $relative) -PathType Leaf)) { throw 'Installed runtime payload is incomplete.' }
    }
    $entry = Get-TideUninstallEntry
    if (!(Test-TideUninstallEntryMatch $entry (Get-TideUninstallRegistration $release $taskInstallRoot $Version))) {
        throw 'Real Windows uninstall registration does not match the installed release.'
    }
    $expectedLinks = Get-TideShortcuts $release $taskInstallRoot
    foreach ($name in $expectedLinks.Keys) {
        if (!(Test-TideShortcutMatch (Get-TideShortcut (Join-Path $taskShortcutRoot $name)) $expectedLinks[$name])) {
            throw 'Real Start-menu shortcut does not match the installed release.'
        }
    }
    if ($Browser -eq 'None') {
        foreach ($subkey in $taskHostSuffixes) {
            if (Test-CleanRegistryKey CurrentUser Registry64 $subkey) { throw 'Setup registered a browser nobody chose.' }
        }
        Assert-CleanSentinel
        return $release
    }
    $chromeKey = Get-Item -LiteralPath ('HKCU:\' + $taskHostSuffixes[1])
    try { $manifestPath = $chromeKey.GetValue('') } finally { $chromeKey.Dispose() }
    $expectedManifestPath = Get-TideChild $release 'native-host/chromium-host.json'
    if ($manifestPath -ne $expectedManifestPath) { throw 'Chrome registration does not point to the owned manifest.' }
    $manifest = Read-TideJson $expectedManifestPath
    if ($manifest.name -ne 'org.tidemusic.session' -or $manifest.type -ne 'stdio' -or
        $manifest.path -ne (Join-Path $release 'tide-session-host.exe') -or
        @($manifest.allowed_origins).Count -ne 1 -or $manifest.allowed_origins[0] -cne $taskExpectedOrigin) {
        throw 'Chrome manifest does not strictly allow the synthetic probe extension.'
    }
    $policy = Read-TideJson (Join-Path $release 'tide-session-host-policy.json')
    if (@($policy.allowed_origins).Count -ne 1 -or $policy.allowed_origins[0] -cne $taskExpectedOrigin) {
        throw 'Installed receiver policy differs from the synthetic probe origin.'
    }
    foreach ($subkey in @($taskHostSuffixes[0], $taskHostSuffixes[2], $taskHostSuffixes[3])) {
        if (Test-CleanRegistryKey CurrentUser Registry64 $subkey) { throw 'Setup registered a browser other than Chrome.' }
    }
    Assert-CleanSentinel
    return $release
}

function Invoke-CleanUninstall([string]$Label) {
    $taskUninstallCommand = (Get-TideUninstallEntry).UninstallString
    if ($taskUninstallCommand -notmatch '^"([^"]+)" (.+)$') { throw 'Registered uninstall command cannot be parsed.' }
    $taskUninstallExecutable = $Matches[1]; $taskUninstallArguments = $Matches[2]
    if ($taskUninstallExecutable -ne $taskPowerShell) { throw 'Registered uninstaller is not the expected Windows PowerShell.' }
    Invoke-CleanChild -Executable $taskUninstallExecutable -Arguments @() -RawArguments $taskUninstallArguments `
        -WorkingDirectory $taskInstallRoot -Label $Label -TimeoutSeconds 120 | Out-Null
    foreach ($path in @($taskInstallRoot, $taskShortcutRoot)) {
        if (Test-Path -LiteralPath $path) { throw 'Uninstall left owned installation or Start-menu files.' }
    }
    foreach ($hive in @([Microsoft.Win32.RegistryHive]::CurrentUser, [Microsoft.Win32.RegistryHive]::LocalMachine)) {
        foreach ($view in @([Microsoft.Win32.RegistryView]::Registry64, [Microsoft.Win32.RegistryView]::Registry32)) {
            foreach ($subkey in @($taskUninstallSuffix) + $taskHostSuffixes) {
                if (Test-CleanRegistryKey $hive $view $subkey) { throw 'Uninstall left a Tide registry integration entry.' }
            }
        }
    }
}
# Click the real setup window's buttons through window messages, as a first-time
# user would, then return the release directory of the player it opened.
function Invoke-CleanSetupWindow {
    Add-Type -Namespace TideProbe -Name Window -MemberDefinition @'
[DllImport("user32.dll", CharSet = CharSet.Unicode)] public static extern IntPtr FindWindowEx(IntPtr parent, IntPtr after, string type, string text);
[DllImport("user32.dll")] public static extern bool PostMessage(IntPtr window, uint message, IntPtr first, IntPtr second);
'@
    $previousAppdata = $env:APPDATA
    try {
        $env:APPDATA = $taskIsolatedProfile
        $setup = Start-Process -FilePath $taskSetup -WorkingDirectory $env:RUNNER_TEMP -PassThru
    } finally { $env:APPDATA = $previousAppdata }
    foreach ($step in @(@('Install Tide', 60), @('Open Tide', 600))) {
        $button = [IntPtr]::Zero
        $deadline = [DateTime]::UtcNow.AddSeconds($step[1])
        while ($button -eq [IntPtr]::Zero) {
            if ($setup.HasExited) { throw 'Setup window closed early.' }
            if ([DateTime]::UtcNow -gt $deadline) { throw ('Setup window never offered: ' + $step[0]) }
            Start-Sleep -Milliseconds 250
            $setup.Refresh()
            if ($setup.MainWindowHandle -eq [IntPtr]::Zero) { continue }
            if ([TideProbe.Window]::FindWindowEx($setup.MainWindowHandle, [IntPtr]::Zero, [NullString]::Value, 'Try again') -ne [IntPtr]::Zero) {
                throw 'Setup window reported a failed installation.'
            }
            $button = [TideProbe.Window]::FindWindowEx($setup.MainWindowHandle, [IntPtr]::Zero, [NullString]::Value, $step[0])
        }
        if (![TideProbe.Window]::PostMessage($button, 0x00F5, [IntPtr]::Zero, [IntPtr]::Zero)) { throw 'Setup button could not be clicked.' }
    }
    if (!$setup.WaitForExit(60000) -or $setup.ExitCode -ne 0) { throw 'Setup did not close after opening Tide.' }
    $players = @(Get-Process -Name tide-music -ErrorAction SilentlyContinue)
    if ($players.Count -ne 1) { throw 'Setup did not open exactly one player.' }
    $path = $players[0].Path
    $deadline = [DateTime]::UtcNow.AddSeconds(30)
    while (!$players[0].HasExited -and $players[0].MainWindowHandle -eq 0 -and [DateTime]::UtcNow -lt $deadline) {
        Start-Sleep -Milliseconds 200; $players[0].Refresh()
    }
    if ($players[0].HasExited -or !$players[0].CloseMainWindow() -or !$players[0].WaitForExit(15000)) {
        throw 'The newly installed player did not show and close normally.'
    }
    return [IO.Path]::GetDirectoryName($path)
}

try {
    $taskBaselineInstaller = $taskInstaller
    $taskBaselineVersion = '0.1.0-clean-probe'
    if ($PreviousPackageRoot) {
        $taskBaselinePackage = [IO.Path]::GetFullPath($PreviousPackageRoot)
        Assert-TidePlainPath $taskBaselinePackage
        Get-TideVerifiedPayload $taskBaselinePackage | Out-Null
        $taskBaselineInstaller = Join-Path $taskBaselinePackage 'scripts/install-windows.ps1'
        $taskBaselineVersion = [Diagnostics.FileVersionInfo]::GetVersionInfo((Join-Path $taskBaselinePackage 'tide-music.exe')).ProductVersion
        if ($taskBaselineVersion -notmatch '^\d+\.\d+\.\d+$') { throw 'Baseline has no stable product version.' }
    }
    $installArgs = @('-NoLogo', '-NoProfile', '-NonInteractive', '-ExecutionPolicy', 'Bypass', '-File', $taskBaselineInstaller,
        '-Mode', 'Install', '-InstallRoot', $taskInstallRoot, '-Browser', 'Chrome', '-ChromiumExtensionId', $taskExtensionId,
        '-AppVersion', $taskBaselineVersion)
    Invoke-CleanChild $taskPowerShell $installArgs 'fresh-install' | Out-Null
    $taskFirstRelease = Assert-CleanInstallation $taskBaselineVersion
    Invoke-CleanChild (Join-Path $taskFirstRelease 'tools/mpv.exe') @('--version') 'mpv-version' 30 | Out-Null
    Invoke-CleanChild (Join-Path $taskFirstRelease 'tools/yt-dlp.exe') @('--version') 'yt-dlp-version' 30 | Out-Null
    Invoke-CleanChild (Join-Path $taskFirstRelease 'tools/deno.exe') @('--version') 'deno-version' 30 | Out-Null
    $taskPythonArgs = @('-I', '-c', 'import ytmusicapi, requests, certifi; assert callable(ytmusicapi.YTMusic)')
    Invoke-CleanChild (Join-Path $taskFirstRelease '.tools/provider-venv/Scripts/python.exe') $taskPythonArgs 'private-python' 30 | Out-Null

    # Exercise the actual graphical setup's automatic update handoff. The old
    # synthetic player exits normally; setup must wait, retain Chrome and reopen
    # the new installed player. These are disposable-runner processes only.
    $taskVersionAssembly = [Reflection.Assembly]::LoadFile($taskSetup)
    $taskVersionStream = $taskVersionAssembly.GetManifestResourceStream('Tide.Version')
    if ($null -eq $taskVersionStream) { throw 'Setup has no embedded app version.' }
    $taskVersionReader = [IO.StreamReader]::new($taskVersionStream)
    try { $taskUpdatedVersion = $taskVersionReader.ReadToEnd().Trim() } finally { $taskVersionReader.Dispose() }
    if ($PreviousPackageRoot -and [version]$taskUpdatedVersion -le [version]$taskBaselineVersion) { throw 'Upgrade candidate must be newer than the public stable baseline.' }
    Write-Host ('Upgrade under test: ' + $taskBaselineVersion + ' -> ' + $taskUpdatedVersion)
    # Reproduce the three-field conflict seen in a real in-app update. A
    # removed Tide release is still named by the registered old icon/uninstall
    # command, while the active installation is newer and valid. Setup must
    # confirm readiness without changing it, then repair it only after COMMIT.
    $taskRetainedRelease = Get-TideChild $taskInstallRoot ('releases/' + ('b' * 32))
    if (Test-Path -LiteralPath $taskRetainedRelease) { throw 'Retained-release fixture already exists.' }
    $taskOriginalEntry = Get-TideUninstallEntry
    $taskStaleEntry = Get-TideUninstallRegistration $taskRetainedRelease $taskInstallRoot '0.1.0-older-probe'
    Set-TideUninstallRegistration $taskOriginalEntry $taskStaleEntry
    if ((Get-TideUninstallConflictMessage $taskStaleEntry $taskOriginalEntry) -notmatch 'DisplayIcon, DisplayVersion, UninstallString') {
        throw 'Real handoff fixture did not reproduce the expected conflict.'
    }
    $taskPreviousAppdata = $env:APPDATA
    try {
        $env:APPDATA = $taskIsolatedProfile
        $taskParent = Start-Process -FilePath (Join-Path $taskFirstRelease 'tide-music.exe') `
            -ArgumentList @('--smoke-ui', ('"' + (Join-Path $taskEvidence 'before-update') + '"')) `
            -WorkingDirectory $env:RUNNER_TEMP -PassThru `
            -RedirectStandardOutput (Join-Path $taskEvidence 'update-parent.stdout.log') `
            -RedirectStandardError (Join-Path $taskEvidence 'update-parent.stderr.log')
        $taskSetupInfo = [Diagnostics.ProcessStartInfo]::new()
        $taskSetupInfo.FileName = $taskSetup
        $taskSetupInfo.WorkingDirectory = $env:RUNNER_TEMP
        $taskSetupInfo.UseShellExecute = $false
        $taskSetupInfo.CreateNoWindow = $true
        $taskSetupInfo.RedirectStandardInput = $true
        $taskSetupInfo.RedirectStandardOutput = $true
        $taskSetupInfo.RedirectStandardError = $true
        foreach ($argument in @('--update-from', [string]$taskParent.Id, '--confirm-ready')) {
            $taskSetupInfo.ArgumentList.Add($argument)
        }
        $taskSetupInfo.Environment['APPDATA'] = $taskIsolatedProfile
        $taskSetupProcess = [Diagnostics.Process]::new()
        $taskSetupProcess.StartInfo = $taskSetupInfo
        if (!$taskSetupProcess.Start()) { throw 'Setup handoff process did not start.' }
        $taskSetupError = $taskSetupProcess.StandardError.ReadToEndAsync()
        $taskReady = $taskSetupProcess.StandardOutput.ReadLineAsync()
        if (!$taskReady.Wait(30000) -or $taskReady.Result -cne ('TIDE_UPDATE_READY|' + $taskParent.Id + '|' + $taskUpdatedVersion)) {
            $taskSetupProcess.StandardInput.Close()
            throw 'Actual setup did not confirm its version and parent before restart.'
        }
        if ($taskSetupProcess.HasExited) { throw 'Actual setup exited before commit.' }
        if (!(Test-TideUninstallEntryMatch (Get-TideUninstallEntry) $taskStaleEntry)) {
            throw 'Setup changed the registration before restart was committed.'
        }
        # Keep a second, real Tide window alive through COMMIT. It has no timed
        # exit: the installer must close it normally, rather than fail its guard.
        # This GUI fixture must be visible on the disposable runner so Windows
        # can deliver the same CloseMainWindow request as a real player window.
        $taskSecondPlayer = Start-Process -FilePath (Join-Path $taskFirstRelease 'tide-music.exe') `
            -ArgumentList @('--benchmark-mode', 'compact') -WorkingDirectory $env:RUNNER_TEMP `
            -PassThru `
            -RedirectStandardOutput (Join-Path $taskEvidence 'second-player.stdout.log') `
            -RedirectStandardError (Join-Path $taskEvidence 'second-player.stderr.log')
        if (!$taskSecondPlayer.WaitForInputIdle(15000)) { throw 'Second Tide window did not initialize.' }
        if ($taskSecondPlayer.HasExited) { throw 'Second Tide window exited before update commit.' }
        $taskSetupOutput = $taskSetupProcess.StandardOutput.ReadToEndAsync()
        $taskCommitBytes = [Text.Encoding]::ASCII.GetBytes("COMMIT`n")
        $taskSetupProcess.StandardInput.BaseStream.Write($taskCommitBytes, 0, $taskCommitBytes.Length)
        $taskSetupProcess.StandardInput.BaseStream.Flush()
        $taskSetupProcess.StandardInput.Close()
        Write-Host 'PASS actual packaged setup readiness and explicit commit'
    } finally { $env:APPDATA = $taskPreviousAppdata }
    if (!$taskSetupProcess.HasExited) {
        try { $null = $taskSetupProcess.WaitForInputIdle(15000) } catch { if (!$taskSetupProcess.HasExited) { throw } }
        $taskSetupProcess.Refresh()
        if (!$taskSetupProcess.HasExited -and $taskSetupProcess.MainWindowHandle -ne 0) { throw 'Automatic update opened a separate setup window.' }
    }
    if (!$taskSetupProcess.WaitForExit(600000) -or $taskSetupProcess.ExitCode -ne 0) { throw 'Automatic setup handoff did not finish.' }
    if (!$taskSetupOutput.Wait(15000) -or !$taskSetupError.Wait(15000)) {
        throw 'Reopened Tide inherited the setup confirmation pipes; they must close when setup exits.'
    }
    [IO.File]::WriteAllText((Join-Path $taskEvidence 'setup.stdout.log'), $taskReady.Result + [Environment]::NewLine + $taskSetupOutput.Result)
    [IO.File]::WriteAllText((Join-Path $taskEvidence 'setup.stderr.log'), $taskSetupError.Result)
    if (!$taskParent.HasExited -or $taskParent.ExitCode -ne 0) { throw 'The previous player did not close normally.' }
    if (!$taskSecondPlayer.HasExited -or $taskSecondPlayer.ExitCode -ne 0) { throw 'Update did not gracefully close the second real Tide window.' }
    Write-Host 'PASS committed update gracefully closed a second real Tide instance without force termination'

    $taskUpdatedRelease = Assert-CleanInstallation $taskUpdatedVersion
    if ($taskUpdatedRelease -eq $taskFirstRelease -or (Test-Path -LiteralPath $taskFirstRelease)) {
        throw 'Update did not replace and remove the previous owned release.'
    }
    $taskRestarted = @(Get-Process -Name tide-music -ErrorAction SilentlyContinue | Where-Object { $_.Path -eq (Join-Path $taskUpdatedRelease 'tide-music.exe') })
    if ($taskRestarted.Count -ne 1) { throw 'Setup did not reopen exactly one updated player.' }
    $taskRestartDeadline = [DateTime]::UtcNow.AddSeconds(30)
    while (!$taskRestarted[0].HasExited -and $taskRestarted[0].MainWindowHandle -eq 0 -and [DateTime]::UtcNow -lt $taskRestartDeadline) {
        Start-Sleep -Milliseconds 200; $taskRestarted[0].Refresh()
    }
    if ($taskRestarted[0].HasExited -or !$taskRestarted[0].CloseMainWindow() -or !$taskRestarted[0].WaitForExit(15000)) {
        throw 'The restarted player did not show and close normally.'
    }
    Assert-CleanSentinel
    Write-Host 'PASS actual graphical setup waited, installed, retained Chrome and restarted Tide'
    $taskLoginHelper = Join-Path $taskUpdatedRelease 'tide-login.exe'
    if (!(Test-Path -LiteralPath $taskLoginHelper -PathType Leaf)) { throw 'Updated package is missing its native sign-in helper.' }
    $taskAccountDirectory = Join-Path $taskSentinelDirectory 'account'
    $taskStaleLoginProfile = Join-Path $taskAccountDirectory 'login-4294967295-1'
    $taskOtherLoginProfile = Join-Path $taskAccountDirectory ('login-' + $PID + '-1')
    New-Item -ItemType Directory -Path $taskStaleLoginProfile,$taskOtherLoginProfile -Force | Out-Null
    [IO.File]::WriteAllText((Join-Path $taskStaleLoginProfile 'offline-fixture'), 'abandoned')
    [IO.File]::WriteAllText((Join-Path $taskOtherLoginProfile 'offline-fixture'), 'active')
    $taskLoginOutput = Invoke-CleanChild $taskLoginHelper @('--probe') 'installed-native-login' 90
    if ($taskLoginOutput -notmatch 'Native login offline probe completed;') { throw 'Installed sign-in helper failed its isolated lifecycle probe.' }
    $taskRemainingLoginProfiles = @(Get-ChildItem -LiteralPath $taskAccountDirectory -Directory -Filter 'login-*' -Force)
    if ($taskRemainingLoginProfiles.Count -ne 1 -or $taskRemainingLoginProfiles[0].FullName -ne $taskOtherLoginProfile -or
        [IO.File]::ReadAllText((Join-Path $taskOtherLoginProfile 'offline-fixture')) -cne 'active' -or
        (Test-Path -LiteralPath (Join-Path $taskAccountDirectory 'session.dpapi'))) {
        throw 'Offline sign-in did not clean up the abandoned profile safely.'
    }
    Write-Host 'PASS installed sign-in removed abandoned profile, preserved the live owner profile and stored no session'
    Assert-CleanSentinel
    $taskPython = (Get-Command python -CommandType Application | Select-Object -First 1).Source
    $taskConnectionOutput = Invoke-CleanChild $taskPython @(
        (Join-Path $PSScriptRoot 'native-connection-smoke.py'),
        '--app', (Join-Path $taskUpdatedRelease 'tide-music.exe'),
        '--host', (Join-Path $taskUpdatedRelease 'tide-session-host.exe')
    ) 'installed-connection-handoff' 90
    if ($taskConnectionOutput -notmatch 'PASS connection adoption:' -or
        $taskConnectionOutput -notmatch 'PASS credential-free native host probe') {
        throw 'Installed player did not pass the isolated connection handoff.'
    }
    Assert-CleanSentinel
    # Exercise the exact installed production binary, not a separate feature
    # build, before claiming that the stable installer actually includes Jams.
    Invoke-CleanChild (Join-Path $taskUpdatedRelease 'tide-music.exe') @('--verify-installed-updater') 'installed-update-eligibility' 60 | Out-Null
    $taskJamOutput = Invoke-CleanChild (Join-Path $taskUpdatedRelease 'tide-music.exe') @('--smoke-jam-ownership') 'installed-jam-ownership' 60
    if ($taskJamOutput -notmatch 'PASS offline Jam ownership:') {
        throw 'Installed player did not include the verified Jam controls.'
    }
    Assert-CleanSentinel

    # Ninety seconds of mono 16-bit PCM zeros; no internet audio or credentials.
    $taskWave = Join-Path $taskEvidence 'silence.wav'
    $writer = [IO.BinaryWriter]::new([IO.File]::Create($taskWave))
    try {
        $dataSize = 8000 * 2 * 90
        $writer.Write([Text.Encoding]::ASCII.GetBytes('RIFF')); $writer.Write([int](36 + $dataSize))
        $writer.Write([Text.Encoding]::ASCII.GetBytes('WAVEfmt ')); $writer.Write([int]16)
        $writer.Write([int16]1); $writer.Write([int16]1); $writer.Write([int]8000)
        $writer.Write([int]16000); $writer.Write([int16]2); $writer.Write([int16]16)
        $writer.Write([Text.Encoding]::ASCII.GetBytes('data')); $writer.Write([int]$dataSize)
        $writer.Write([byte[]]::new($dataSize))
    } finally { $writer.Dispose() }
    $taskScreenshots = Join-Path $taskEvidence 'screenshots'
    $taskSmokeArgs = @('--smoke-ui', $taskScreenshots, '--smoke-populated', '--fixture-audio', $taskWave)
    $taskSmokeOutput = Invoke-CleanChild (Join-Path $taskUpdatedRelease 'tide-music.exe') $taskSmokeArgs 'installed-app-ui' 90
    if ($taskSmokeOutput -notmatch 'PASS: native song/playlist play preserves browsing') {
        throw 'Installed app did not report the expected local-audio UI regression.'
    }
    if ($taskSmokeOutput -notmatch 'PASS: edited saved playhead resumed decoded local audio') {
        throw 'Installed app did not resume local audio at the edited saved position.'
    }
    foreach ($name in @('full.png', 'light.png', 'restored.png')) {
        $image = Join-Path $taskScreenshots $name
        if (!(Test-Path -LiteralPath $image -PathType Leaf) -or (Get-Item -LiteralPath $image).Length -eq 0) {
            throw 'Installed UI probe did not produce expected screenshot evidence.'
        }
    }
    Assert-CleanSentinel

    # Reuse the PCM header with a three-second payload for transition coverage.
    $taskShortWave = Join-Path $taskEvidence 'transition-fixture.wav'
    $taskShortBytes = [IO.File]::ReadAllBytes($taskWave)[0..48043]
    [BitConverter]::GetBytes([int]48036).CopyTo($taskShortBytes, 4)
    [BitConverter]::GetBytes([int]48000).CopyTo($taskShortBytes, 40)
    [IO.File]::WriteAllBytes($taskShortWave, [byte[]]$taskShortBytes)
    $taskPerformance = Join-Path $taskEvidence 'playback-performance.json'
    $taskResources = Join-Path $taskEvidence 'resource-samples.json'
    & (Join-Path $PSScriptRoot 'measure-process.ps1') -Executable (Join-Path $taskUpdatedRelease 'tide-music.exe') `
        -Seconds 90 -AppArguments @('--smoke-performance', $taskPerformance, $taskShortWave) `
        -Output $taskResources -RequireSuccessfulExit
    & python (Join-Path $PSScriptRoot 'check-performance.py') $taskResources $taskPerformance (Join-Path $taskEvidence 'performance-summary.json')
    if ($LASTEXITCODE -ne 0) { throw 'Installed local performance benchmark failed.' }
    Assert-CleanSentinel

    # Exercise the actual registered command, including the harder legacy case
    # where the invoking process starts inside the installation being removed.
    Invoke-CleanUninstall 'registered-uninstall'
    Assert-CleanSentinel

    # Everything above installed the baseline with its own PowerShell scripts.
    # From here the packaged setup makes the first installation itself.
    $taskNativeLink = Join-Path $taskShortcutRoot 'Tide.lnk'
    [IO.Directory]::CreateDirectory($taskShortcutRoot) | Out-Null
    $taskForeign = (New-Object -ComObject WScript.Shell).CreateShortcut($taskNativeLink)
    $taskForeign.TargetPath = Join-Path $env:SystemRoot 'System32/notepad.exe'
    $taskForeign.Save()
    $taskForeignHash = (Get-FileHash -LiteralPath $taskNativeLink).Hash
    Invoke-CleanChild $taskSetup @('--silent') 'native-foreign-shortcut' 600 -ExpectedExitCode 1 | Out-Null
    if ((Get-FileHash -LiteralPath $taskNativeLink).Hash -ne $taskForeignHash -or (Test-Path -LiteralPath $taskInstallRoot) -or (Get-TideUninstallEntry)) {
        throw 'Refused setup changed a shortcut, folder or registration it did not own.'
    }
    # Only the fixture file goes; setup accepts the empty Start-menu folder.
    [IO.File]::Delete($taskNativeLink)
    Write-Host 'PASS native setup refused a foreign shortcut without changing anything'

    # Leave what a killed first setup leaves at its latest point: copied files,
    # one shortcut and a partly written uninstall entry, but no installation record.
    $taskAbandoned = Join-Path $taskInstallRoot ('releases/' + ('e' * 32))
    [IO.Directory]::CreateDirectory((Join-Path $taskAbandoned 'tools')) | Out-Null
    [IO.File]::WriteAllText((Join-Path $taskAbandoned 'tools/mpv.exe'), 'partial download')
    [IO.File]::WriteAllText((Join-Path $taskInstallRoot '.tide-install.lock'), '')
    Write-TideStaging $taskInstallRoot @{Product='org.tidemusic.windows.preview'; Root=$taskInstallRoot; Release=('e' * 32); AppVersion=$taskUpdatedVersion; Browser='None'; ExtensionId=''}
    [IO.Directory]::CreateDirectory($taskShortcutRoot) | Out-Null
    Set-TideShortcut (Join-Path $taskShortcutRoot 'Tide.lnk') (Get-TideShortcuts $taskAbandoned $taskInstallRoot)['Tide.lnk']
    $taskPartialEntry = Get-TideUninstallRegistration $taskAbandoned $taskInstallRoot $taskUpdatedVersion
    $taskPartialEntry.Remove('UninstallString')
    Set-TideUninstallRegistration $null $taskPartialEntry

    $taskNativeRelease = Invoke-CleanSetupWindow
    if ($taskNativeRelease -ne (Assert-CleanInstallation $taskUpdatedVersion 'None')) { throw 'Setup opened a player other than the installed one.' }
    if ((Test-Path -LiteralPath $taskAbandoned) -or (Test-Path -LiteralPath (Join-Path $taskInstallRoot '.tide-install.staging.json'))) { throw 'Setup kept files from the interrupted installation.' }
    Invoke-CleanChild (Join-Path $taskNativeRelease 'tools/mpv.exe') @('--version') 'native-mpv-version' 30 | Out-Null
    Invoke-CleanChild (Join-Path $taskNativeRelease 'tools/yt-dlp.exe') @('--version') 'native-yt-dlp-version' 30 | Out-Null
    Invoke-CleanChild (Join-Path $taskNativeRelease 'tools/deno.exe') @('--version') 'native-deno-version' 30 | Out-Null
    Invoke-CleanChild (Join-Path $taskNativeRelease '.tools/provider-venv/Scripts/python.exe') $taskPythonArgs 'native-private-python' 30 | Out-Null
    Invoke-CleanChild (Join-Path $taskNativeRelease 'tide-music.exe') @('--verify-installed-updater') 'native-update-eligibility' 60 | Out-Null
    Write-Host 'PASS setup window recovered an interrupted first installation and opened Tide'

    # Setup rejects an existing pending record before it downloads anything. One
    # that appears while it downloads is only found after shortcuts and the
    # uninstall entry were switched, so this failure exercises the late rollback.
    $taskPending = Join-Path $taskInstallRoot '.tide-install.pending.json'
    $taskPendingJob = Start-ThreadJob -ArgumentList (Join-Path $taskInstallRoot 'releases'), $taskPending -ScriptBlock {
        param($Releases, $Pending)
        $deadline = [DateTime]::UtcNow.AddSeconds(120)
        while ([IO.Directory]::GetDirectories($Releases).Count -lt 2) {
            if ([DateTime]::UtcNow -gt $deadline) { throw 'Setup never staged a release.' }
            Start-Sleep -Milliseconds 20
        }
        [IO.File]::WriteAllText($Pending, '{}')
    }
    Invoke-CleanChild $taskSetup @('--silent') 'native-rollback' 600 -ExpectedExitCode 1 | Out-Null
    Receive-Job $taskPendingJob -Wait -AutoRemoveJob -ErrorAction Stop
    if (!([IO.File]::ReadAllText((Join-Path $taskEvidence 'native-rollback.stdout.log'))).Contains('TIDE_PROGRESS|90|')) {
        throw 'The rollback fixture was rejected before setup changed shortcuts and registration.'
    }
    if ([IO.File]::ReadAllText((Join-Path $taskEvidence 'native-rollback.stderr.log')) -notmatch 'interrupted installation record') {
        throw 'Setup failed for a reason other than the rollback fixture.'
    }
    if ((Assert-CleanInstallation $taskUpdatedVersion 'None') -ne $taskNativeRelease -or [IO.File]::ReadAllText($taskPending) -cne '{}' -or
        @(Get-ChildItem -LiteralPath (Join-Path $taskInstallRoot 'releases') -Force).Count -ne 1) {
        throw 'Failed setup did not restore the previous installation exactly.'
    }
    [IO.File]::Delete($taskPending)
    Write-Host 'PASS late setup failure rolled back to the working installation'

    $taskSilentOutput = Invoke-CleanChild $taskSetup @('--silent') 'native-silent-reinstall' 600
    $taskSilentRelease = Assert-CleanInstallation $taskUpdatedVersion 'None'
    if ($taskSilentRelease -eq $taskNativeRelease -or (Test-Path -LiteralPath $taskNativeRelease) -or
        !$taskSilentOutput.Contains('TIDE_RESULT|' + (Join-Path $taskSilentRelease 'tide-music.exe'))) {
        throw 'Silent setup did not replace the previous owned release.'
    }
    Invoke-CleanUninstall 'native-registered-uninstall'
    Assert-CleanSentinel
    [IO.File]::WriteAllText((Join-Path $taskEvidence 'result.txt'), 'PASS real clean Windows installation, background automatic update/restart, runtimes, synthetic Chrome registration and account handoff, installed local-audio UI and removal. No live Google sign-in tested.')
    Write-Host 'PASS clean Windows integration; this does not validate authenticated Chrome import.'
} catch {
    [IO.File]::WriteAllText((Join-Path $taskEvidence 'result.txt'), 'FAIL clean Windows integration. Owned failure evidence retained; no automatic cleanup was attempted.')
    Write-Warning 'Clean Windows probe failed. Evidence and any partial owned installation remain on the disposable runner.'
    throw
} finally {
    Write-Host ('Evidence directory: ' + $taskEvidence)
    if ($env:GITHUB_OUTPUT) {
        Add-Content -LiteralPath $env:GITHUB_OUTPUT -Value ('evidence-directory=' + $taskEvidence) -Encoding utf8
    }
}
