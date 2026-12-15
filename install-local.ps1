# pouledroid local install for Windows (no admin needed).
#
#   powershell -ExecutionPolicy ByPass -c "irm https://raw.githubusercontent.com/SkylekFR/Pouledroid/main/install-local.ps1 | iex"
#
# Installs uv (if missing), installs the `pouledroid` command with uv, then runs the one-time
# setup: reuses Android Studio's SDK if you have one, creates the AVD and the clean snapshot in
# %USERPROFILE%\.pouledroid. Afterwards start the pool any time with: pouledroid local
#
# Emulator acceleration on Windows needs "Windows Hypervisor Platform" (Windows features) or the
# Android Emulator hypervisor driver (SDK Manager > SDK Tools). `pouledroid doctor` checks it.
$ErrorActionPreference = "Stop"

$source = if ($env:POULEDROID_SOURCE) { $env:POULEDROID_SOURCE } else { "https://github.com/SkylekFR/Pouledroid/archive/refs/heads/main.zip" }

if (-not (Get-Command uv -ErrorAction SilentlyContinue)) {
    Write-Host "==> Installing uv (Python tool installer)"
    powershell -ExecutionPolicy ByPass -c "irm https://astral.sh/uv/install.ps1 | iex"
    $env:Path = "$env:USERPROFILE\.local\bin;$env:Path"
}

Write-Host "==> Installing pouledroid"
uv tool install --force --python 3.12 $source
if ($LASTEXITCODE -ne 0) { throw "uv tool install failed" }
$bin = Join-Path (uv tool dir --bin) "pouledroid.exe"

if ($env:POULEDROID_SKIP_SETUP -ne "1") {
    & $bin local --setup-only
    if ($LASTEXITCODE -ne 0) { throw "pouledroid setup failed" }
}

Write-Host ""
Write-Host "Done. Start the emulator pool with:  pouledroid local"
