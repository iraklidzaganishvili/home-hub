$ErrorActionPreference = 'Stop'
$toolchain = 'stable-x86_64-pc-windows-gnu'
$cargoHome = Join-Path $env:USERPROFILE '.cargo\bin'
$rustup = Join-Path $cargoHome 'rustup.exe'
$cargo = Join-Path $cargoHome 'cargo.exe'
$rustc = Join-Path $cargoHome 'rustc.exe'
$rustRoot = & $rustc "+$toolchain" --print sysroot
if ($LASTEXITCODE -ne 0) { throw "Rust toolchain $toolchain is required." }
$llvmAr = Join-Path $rustRoot 'lib\rustlib\x86_64-pc-windows-gnu\bin\llvm-ar.exe'
if (!(Test-Path -LiteralPath $llvmAr -PathType Leaf)) {
    & $rustup component add llvm-tools-preview --toolchain $toolchain
    if ($LASTEXITCODE -ne 0) { throw 'Could not install the Rust LLVM tools component.' }
}
$tools = Join-Path $PSScriptRoot 'tools'
New-Item -ItemType Directory -Path $tools -Force | Out-Null
# LLVM's multicall archiver dispatches to llvm-dlltool under this name.
Copy-Item -LiteralPath $llvmAr -Destination (Join-Path $tools 'dlltool.exe') -Force
$env:PATH = "$tools;$env:PATH"

Push-Location $PSScriptRoot
try {
    & $cargo "+$toolchain" test --locked
    if ($LASTEXITCODE -ne 0) { throw 'Windows tests failed.' }
    & $cargo "+$toolchain" build --locked --release
    if ($LASTEXITCODE -ne 0) { throw 'Windows release build failed.' }
} finally {
    Pop-Location
}
