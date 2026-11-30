# Builds the release files into release/<version>/:
#   obd-listener-<version>-windows-x64.exe   single native exe (dashboard, replay, phone sync and adapter tools)
#   obd-dash-<version>.apk                   head-unit / phone app
#   SHA256SUMS.txt
# Needs the Rust toolchain (rustup, stable, x86_64-pc-windows-msvc) and Android Studio's JDK.
# Run from anywhere:  powershell -ExecutionPolicy Bypass -File packaging\build.ps1 [-Version 0.6.1]
param([string]$Version = "")
$ErrorActionPreference = "Stop"
$root = Split-Path $PSScriptRoot -Parent
Set-Location $root

# The exe's version comes from Cargo.toml ([workspace.package] version).
$cargoVersion = (Select-String -Path Cargo.toml -Pattern '^version\s*=\s*"([^"]+)"' | Select-Object -First 1).Matches[0].Groups[1].Value
if (-not $Version) { $Version = $cargoVersion }
if ($Version -ne $cargoVersion) { throw "Version $Version doesn't match Cargo.toml ($cargoVersion): update Cargo.toml first" }

cargo test --workspace --release -q
if ($LASTEXITCODE -ne 0) { throw "tests failed" }
cargo build --release -p obd-listener
if ($LASTEXITCODE -ne 0) { throw "cargo build failed" }

if (-not (Test-Path android\signing.properties)) {
    Write-Warning "android\signing.properties not found: the APK will be signed with the debug key (not for publishing)."
}
$env:JAVA_HOME = 'C:\Program Files\Android\Android Studio\jbr'
Push-Location android
.\gradlew.bat assembleRelease -q
$code = $LASTEXITCODE
Pop-Location
if ($code -ne 0) { throw "Android build failed" }

$out = Join-Path $root "release\$Version"
New-Item -ItemType Directory -Force $out | Out-Null
# CARGO_TARGET_DIR builds elsewhere, for example while a copy of the exe in target\release is running
$target = if ($env:CARGO_TARGET_DIR) { $env:CARGO_TARGET_DIR } else { Join-Path $root "target" }
Copy-Item (Join-Path $target "release\obd-listener.exe") "$out\obd-listener-$Version-windows-x64.exe" -Force
Copy-Item android\app\build\outputs\apk\release\app-release.apk "$out\obd-dash-$Version.apk" -Force
Get-ChildItem $out -File | Where-Object Name -ne "SHA256SUMS.txt" | ForEach-Object {
    "{0}  {1}" -f (Get-FileHash $_.FullName -Algorithm SHA256).Hash.ToLower(), $_.Name
} | Set-Content "$out\SHA256SUMS.txt"
Get-ChildItem $out | Select-Object Name, Length
