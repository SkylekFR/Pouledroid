# pouledroid local install for Windows (no admin needed).
#
#   powershell -ExecutionPolicy ByPass -c "irm https://raw.githubusercontent.com/SkylekFR/Pouledroid/main/install-local.ps1 | iex"
#
# Needs Java 21 or newer: Android Studio's bundled runtime is found and used automatically.
# Installs pouledroid in %USERPROFILE%\.pouledroid\app and the `pouledroid` command in
# %USERPROFILE%\.pouledroid\bin (added to your PATH), then runs the one-time setup: reuses
# Android Studio's SDK if you have one, creates the AVD and the clean snapshot.
# Afterwards start the pool any time with: pouledroid local
#
# Emulator acceleration on Windows needs "Windows Hypervisor Platform" (Windows features) or the
# Android Emulator hypervisor driver (SDK Manager > SDK Tools). `pouledroid doctor` checks it.
#
# Environment: POULEDROID_ZIP (a release zip URL or file), POULEDROID_SOURCE (source zip URL,
# used when there is no release yet), POULEDROID_SKIP_SETUP=1 (install only).
$ErrorActionPreference = "Stop"
$ProgressPreference = "SilentlyContinue"

$repo = "SkylekFR/Pouledroid"
$homeDir = if ($env:POULEDROID_HOME) { $env:POULEDROID_HOME } else { Join-Path $env:USERPROFILE ".pouledroid" }
$appDir = Join-Path $homeDir "app"
$binDir = Join-Path $homeDir "bin"
$zip = if ($env:POULEDROID_ZIP) { $env:POULEDROID_ZIP } else { "https://github.com/$repo/releases/latest/download/pouledroid.zip" }
$source = if ($env:POULEDROID_SOURCE) { $env:POULEDROID_SOURCE } else { "https://github.com/$repo/archive/refs/heads/main.zip" }

# The major version of the java in a Java home (21 for 21.0.5), or 0.
function Get-JavaMajor($javaHome) {
    $java = Join-Path $javaHome "bin\java.exe"
    if (-not (Test-Path $java)) { return 0 }
    $out = cmd /c "`"$java`" -version 2>&1"
    if ("$out" -match 'version "(\d+)') { return [int]$Matches[1] }
    return 0
}

# The first Java home with Java 21+: JAVA_HOME, Android Studio's runtime, the system's java.
function Find-Java {
    $candidates = @($env:JAVA_HOME,
        (Join-Path $env:ProgramFiles "Android\Android Studio\jbr"),
        (Join-Path $env:LOCALAPPDATA "Programs\Android Studio\jbr"))
    $onPath = Get-Command java -ErrorAction SilentlyContinue
    if ($onPath) { $candidates += (Split-Path (Split-Path $onPath.Source)) }
    foreach ($candidate in $candidates) {
        if ($candidate -and (Get-JavaMajor $candidate) -ge 21) { return $candidate }
    }
    return $null
}

$java = Find-Java
if (-not $java) {
    throw "Java 21 or newer is needed. Install Android Studio (it bundles Java), or a JDK (winget install EclipseAdoptium.Temurin.21.JDK), then run this installer again."
}
Write-Host "==> Using Java in $java"

$tmp = Join-Path ([System.IO.Path]::GetTempPath()) ("pouledroid-" + [guid]::NewGuid())
New-Item -ItemType Directory $tmp | Out-Null
try {
    $package = Join-Path $tmp "pouledroid.zip"
    # A local zip must exist: a missing file is an error, never a reason to build other code.
    # Only the default release that cannot be downloaded falls back to building from source.
    $downloaded = $true
    if ($zip -match '^https?://') {
        try { Invoke-WebRequest $zip -OutFile $package -UseBasicParsing } catch {
            if ($env:POULEDROID_ZIP) { throw }
            $downloaded = $false
        }
    } else {
        Copy-Item $zip $package
    }
    if (-not $downloaded) {
        Write-Host "==> No release to download yet: building from source (a few minutes)"
        Invoke-WebRequest $source -OutFile (Join-Path $tmp "source.zip") -UseBasicParsing
        Expand-Archive (Join-Path $tmp "source.zip") (Join-Path $tmp "source")
        $src = (Get-ChildItem (Join-Path $tmp "source") -Directory | Select-Object -First 1).FullName
        $env:JAVA_HOME = $java
        Push-Location $src
        try {
            & .\gradlew.bat --quiet --no-daemon distZip
            if ($LASTEXITCODE -ne 0) { throw "build failed (it needs a full JDK 21+)" }
        } finally { Pop-Location }
        Copy-Item (Join-Path $src "build\distributions\pouledroid.zip") $package
    }

    Write-Host "==> Installing pouledroid in $appDir"
    Expand-Archive $package (Join-Path $tmp "dist")
    if (Test-Path $appDir) { Remove-Item -Recurse -Force $appDir }
    New-Item -ItemType Directory -Force $homeDir, $binDir | Out-Null
    Move-Item (Join-Path $tmp "dist\pouledroid") $appDir
} finally {
    Remove-Item -Recurse -Force $tmp -ErrorAction SilentlyContinue
}

# A small launcher that runs pouledroid with the Java found at install time. cmd.exe reads batch
# files in the console's code page, so a profile folder with accents must not be written into
# it: the app is found next to the launcher (%~dp0), Java through %USERPROFILE% and friends,
# and only if non-ASCII is still left is the file switched to UTF-8 (chcp 65001). `setlocal` keeps
# the JAVA_HOME it sets inside this run, so the caller's console keeps its own.
function ConvertTo-BatchPath($path) {
    foreach ($name in "LOCALAPPDATA", "USERPROFILE", "ProgramFiles") {
        $prefix = [Environment]::GetEnvironmentVariable($name)
        if ($prefix -and $path.StartsWith($prefix, [StringComparison]::OrdinalIgnoreCase)) {
            return "%$name%" + $path.Substring($prefix.Length)
        }
    }
    return $path
}
$javaForBatch = ConvertTo-BatchPath $java
$launcher = @"
@echo off
setlocal
if defined POULEDROID_JAVA_HOME (set "JAVA_HOME=%POULEDROID_JAVA_HOME%") else (set "JAVA_HOME=$javaForBatch")
"%~dp0..\app\bin\pouledroid.bat" %*
"@
if ($javaForBatch -match '[^\x00-\x7F]') {
    # Non-ASCII left in the file: switch cmd.exe to UTF-8 before it reads the next lines.
    $launcher = "@chcp 65001 >nul`r`n" + $launcher
}
[IO.File]::WriteAllText((Join-Path $binDir "pouledroid.cmd"), $launcher, (New-Object Text.UTF8Encoding $false))

$userPath = [Environment]::GetEnvironmentVariable("Path", "User")
if (-not ("$userPath" -split ";" | Where-Object { $_ -eq $binDir })) {
    [Environment]::SetEnvironmentVariable("Path", "$binDir;$userPath", "User")
    Write-Host "==> Added $binDir to your PATH (open a new terminal to use it)"
}
$env:Path = "$binDir;$env:Path"

if ($env:POULEDROID_SKIP_SETUP -ne "1") {
    & (Join-Path $binDir "pouledroid.cmd") local --setup-only
    if ($LASTEXITCODE -ne 0) { throw "pouledroid setup failed" }
}

Write-Host ""
Write-Host "Done. Start the emulator pool with:  pouledroid local"
