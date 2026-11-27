$ErrorActionPreference = 'Stop'
$task = 'home-hub-pc-agent'
$runtime = Join-Path $env:LOCALAPPDATA 'home-hub'
$agent = Join-Path $runtime 'pc-agent.exe'
$release = Join-Path $runtime 'pc-agent\target\release\pc-agent.exe'
$token = Join-Path $runtime '.token'
$user = [Security.Principal.WindowsIdentity]::GetCurrent().Name

if (!(Test-Path -LiteralPath $release -PathType Leaf)) {
    throw 'Build the release executable first.'
}
if (!(Test-Path -LiteralPath $token -PathType Leaf)) {
    throw 'Copy the shared token to %LOCALAPPDATA%\home-hub\.token first.'
}

$ffmpeg = Join-Path $runtime 'ffmpeg.exe'
$ffmpegSetup = Join-Path $PSScriptRoot 'ffmpeg.ps1'
if (Test-Path -LiteralPath $ffmpegSetup -PathType Leaf) {
    & $ffmpegSetup -Directory $runtime
} elseif (!(Test-Path -LiteralPath $ffmpeg -PathType Leaf)) {
    Write-Warning 'Copy ffmpeg.ps1 alongside install.ps1 to provision hardware video.'
}

& icacls.exe $token /inheritance:r /grant:r "${user}:(F)" "*S-1-5-18:(F)"
if ($LASTEXITCODE -ne 0) { throw 'Could not set the token ACL.' }

$existing = Get-ScheduledTask -TaskName $task -ErrorAction SilentlyContinue
if ($existing -and $existing.State -eq 'Running') {
    Stop-ScheduledTask -TaskName $task
}
# Task Scheduler can mark the task Ready before Windows releases its executable.
for ($attempt = 0; ; $attempt++) {
    try {
        Copy-Item -LiteralPath $release -Destination $agent -Force
        break
    } catch [System.IO.IOException] {
        if ($attempt -ge 59) {
            if ($existing) { Start-ScheduledTask -TaskName $task }
            throw
        }
        Start-Sleep -Milliseconds 250
    }
}
# /IT runs the task on the signed-in user's interactive desktop.
& schtasks.exe /Create /TN $task /SC ONLOGON /IT /RU $user /TR ('"' + $agent + '"') /F
if ($LASTEXITCODE -ne 0) { throw 'Could not register the interactive logon task.' }

# schtasks defaults to a 72-hour execution time limit.
$settings = New-ScheduledTaskSettingsSet -ExecutionTimeLimit ([TimeSpan]::Zero) `
    -MultipleInstances IgnoreNew -RestartCount 3 -RestartInterval (New-TimeSpan -Minutes 1) `
    -AllowStartIfOnBatteries -DontStopIfGoingOnBatteries
Set-ScheduledTask -TaskName $task -Settings $settings | Out-Null
Start-ScheduledTask -TaskName $task
Get-ScheduledTask -TaskName $task | Select-Object TaskName, State
