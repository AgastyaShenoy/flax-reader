$ErrorActionPreference = "Stop"

$root = Split-Path $PSScriptRoot -Parent
Set-Location $root

Write-Host "[1/3] Generating Flax Reader Windows icon..."
& powershell -ExecutionPolicy Bypass -File (Join-Path $PSScriptRoot "make-icon.ps1")
if ($LASTEXITCODE -ne 0) { throw "make-icon.ps1 failed ($LASTEXITCODE)" }

Write-Host "[2/3] Building release Windows binary (ao3reader-native.exe)..."
& cargo build --release --features native-ui --bin ao3reader-native
if ($LASTEXITCODE -ne 0) { throw "cargo build --release failed ($LASTEXITCODE)" }

$isccCandidates = @(
    (Get-Command ISCC.exe -ErrorAction SilentlyContinue | Select-Object -ExpandProperty Source),
    "C:\Program Files (x86)\Inno Setup 6\ISCC.exe",
    "C:\Program Files\Inno Setup 6\ISCC.exe",
    (Join-Path $env:LOCALAPPDATA "Programs\Inno Setup 6\ISCC.exe")
) | Where-Object { $_ -and (Test-Path $_) }

$iscc = $isccCandidates | Select-Object -First 1
if (-not $iscc) {
    throw "ISCC.exe (Inno Setup 6) not found. Install JRSoftware.InnoSetup via winget first."
}

Write-Host "[3/3] Compiling Inno Setup installer with $iscc..."
& $iscc (Join-Path $root "installer\FlaxReader.iss")
if ($LASTEXITCODE -ne 0) { throw "ISCC.exe failed ($LASTEXITCODE)" }

$setupExe = Join-Path $root "dist\flax-reader-v2.6.0-windows-x64-setup.exe"
if (-not (Test-Path $setupExe)) {
    throw "Expected installer not found at $setupExe"
}
$sizeMb = [math]::Round((Get-Item $setupExe).Length / 1MB, 2)
Write-Host "Built $setupExe ($sizeMb MB)"
