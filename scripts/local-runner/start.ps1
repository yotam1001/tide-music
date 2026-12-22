# Starts both runners hidden, at below-normal priority. Run at Windows sign-in.
$ErrorActionPreference = 'Stop'
# Windows children inherit a below-normal priority class.
(Get-Process -Id $PID).PriorityClass = 'BelowNormal'
# WSL stops a distribution with no Windows-side process, so keep one open. The
# Linux runner itself is a systemd service inside the distribution.
if (!(Get-CimInstance Win32_Process -Filter "Name='wsl.exe'" | Where-Object CommandLine -Match 'tide-ci.*sleep infinity')) {
    Start-Process wsl.exe -ArgumentList '-d', 'tide-ci', '-u', 'ci', '--exec', 'sleep', 'infinity' -WindowStyle Hidden
}
$taskListener = Join-Path $PSScriptRoot 'runner\bin\Runner.Listener.exe'
if (!(Get-Process Runner.Listener -ErrorAction SilentlyContinue | Where-Object Path -EQ $taskListener)) {
    Start-Process (Join-Path $PSScriptRoot 'runner\run.cmd') -WorkingDirectory (Join-Path $PSScriptRoot 'runner') -WindowStyle Hidden
}
