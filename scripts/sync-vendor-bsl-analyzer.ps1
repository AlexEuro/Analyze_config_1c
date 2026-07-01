# Sync bsl-analyzer workspace into MetaVision vendor/
# Usage: .\scripts\sync-vendor-bsl-analyzer.ps1 [-Source "F:\пг\bsl-analyzer"]

param(
    [string]$Source = (Join-Path $PSScriptRoot "..\..\bsl-analyzer"),
    [string]$Target = (Join-Path $PSScriptRoot "..\vendor\bsl-analyzer")
)

$ErrorActionPreference = "Stop"

if (-not (Test-Path $Source)) {
    throw "Source not found: $Source"
}

$Source = (Resolve-Path $Source).Path
$Target = (Resolve-Path (Split-Path $Target -Parent)).Path + "\" + (Split-Path $Target -Leaf)

Write-Host "Syncing bsl-analyzer"
Write-Host "  from: $Source"
Write-Host "  to:   $Target"

$excludeDirs = @("target", ".git", ".idea", ".vscode", "node_modules")

$robocopyArgs = @(
    $Source,
    $Target,
    "/MIR",
    "/NFL", "/NDL", "/NJH", "/NJS", "/nc", "/ns", "/np"
)
foreach ($dir in $excludeDirs) {
    $robocopyArgs += "/XD"
    $robocopyArgs += $dir
}

& robocopy @robocopyArgs | Out-Null
$code = $LASTEXITCODE
if ($code -ge 8) {
    throw "robocopy failed with exit code $code"
}

$versionFile = Join-Path $Target "VENDOR_VERSION"
$pkgVersion = "unknown"
$cargoToml = Join-Path $Source "Cargo.toml"
if (Test-Path $cargoToml) {
    $match = Select-String -Path $cargoToml -Pattern 'version = "([^"]+)"' | Select-Object -First 1
    if ($match) { $pkgVersion = $match.Matches[0].Groups[1].Value }
}
$stamp = Get-Date -Format "yyyy-MM-ddTHH:mm:ssK"
$patchNote = "rusqlite 0.40->0.39 (cfg_select stable toolchain compatibility)"
@"
version=$pkgVersion
source=$Source
synced_at=$stamp
patches=$patchNote
"@ | Set-Content -Path $versionFile -Encoding UTF8

# MetaVision patch: rusqlite 0.40 uses unstable cfg_select! on stable Rust.
$cargoTomlTarget = Join-Path $Target "Cargo.toml"
if (Test-Path $cargoTomlTarget) {
    $content = Get-Content -Path $cargoTomlTarget -Raw
    $patched = $content -replace 'rusqlite = \{ version = "0\.40"', 'rusqlite = { version = "0.39"'
    if ($patched -ne $content) {
        Set-Content -Path $cargoTomlTarget -Value $patched -Encoding UTF8 -NoNewline
        Write-Host "Applied MetaVision patch: rusqlite 0.40 -> 0.39"
    }
}

Write-Host "Done. Vendor version: $pkgVersion"
