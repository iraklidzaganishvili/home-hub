param([string]$Directory = (Join-Path $env:LOCALAPPDATA 'home-hub'))
$ErrorActionPreference = 'Stop'
$ProgressPreference = 'SilentlyContinue'
# Versioned publisher release. Verify its SHA-256 before opening the archive.
$version = '8.1.2'
$asset = "ffmpeg-$version-essentials_build.zip"
$expected = 'db580001caa24ac104c8cb856cd113a87b0a443f7bdf47d8c12b1d740584a2ec'
$expectedExe = '1326dde4c84ff1f96fe6b8916c5bed29e163e9b5dccf995f6f3db069d143ec5e'
$exe = Join-Path $Directory 'ffmpeg.exe'
if ((Test-Path -LiteralPath $exe -PathType Leaf) -and (Get-FileHash -Algorithm SHA256 $exe).Hash -eq $expectedExe) {
    return
}
$stage = Join-Path ([IO.Path]::GetTempPath()) ("hub-ffmpeg-" + [guid]::NewGuid())
New-Item -ItemType Directory -Path $stage | Out-Null
try {
    $archive = Join-Path $stage $asset
    [Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12
    Invoke-WebRequest -UseBasicParsing -Uri "https://github.com/GyanD/codexffmpeg/releases/download/$version/$asset" -OutFile $archive
    if ((Get-FileHash -Algorithm SHA256 $archive).Hash -ne $expected) {
        throw 'FFmpeg archive SHA-256 mismatch.'
    }
    $entry = "ffmpeg-$version-essentials_build/bin/ffmpeg.exe"
    & tar.exe -xf $archive -C $stage $entry
    if ($LASTEXITCODE -ne 0) { throw 'FFmpeg extraction failed.' }
    $stagedExe = Join-Path $stage $entry
    if ((Get-FileHash -Algorithm SHA256 $stagedExe).Hash -ne $expectedExe) {
        throw 'FFmpeg executable SHA-256 mismatch.'
    }
    New-Item -ItemType Directory -Force -Path $Directory | Out-Null
    Copy-Item -LiteralPath $stagedExe -Destination $exe -Force
} finally {
    Remove-Item -LiteralPath $stage -Recurse -Force
}
