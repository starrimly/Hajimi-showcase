param(
    [string]$QtPrefix = "",
    [string]$MingwBin = "",
    [string]$OpenSslBin = "",
    [switch]$SkipTests,
    [switch]$SkipDeploy
)

$ErrorActionPreference = "Stop"
$ProjectRoot = Split-Path -Parent (Split-Path -Parent $MyInvocation.MyCommand.Path)
$BuildDir = Join-Path $ProjectRoot "build"
$DistDir = Join-Path $ProjectRoot "dist\HajimiDesktop"

function Resolve-FirstExisting([string[]]$Candidates) {
    foreach ($c in $Candidates) {
        if ($c -and (Test-Path $c)) { return $c }
    }
    return ""
}

# 1. Auto-detect Qt 6 (mingw_64)
if (-not $QtPrefix) {
    $QtPrefix = Resolve-FirstExisting @(
        $env:QT6_DIR,
        "C:\Qt\6.6.2\mingw_64",
        "C:\Qt\6.7.2\mingw_64",
        "C:\Qt\6.8.0\mingw_64"
    )
}
if (-not $QtPrefix) {
    throw "Qt 6 (mingw_64) installation not found. Pass -QtPrefix <path-to-Qt6-mingw_64>."
}

# 2. Auto-detect matching MinGW toolchain & Ninja/CMake
if (-not $MingwBin) {
    $QtBase = Split-Path -Parent (Split-Path -Parent $QtPrefix)
    $MingwBin = Resolve-FirstExisting @(
        (Join-Path $QtBase "Tools\mingw1120_64\bin"),
        (Join-Path $QtBase "Tools\mingw1310_64\bin")
    )
}
if (-not $MingwBin) {
    $gpp = Get-Command g++ -ErrorAction SilentlyContinue
    if ($gpp) { $MingwBin = Split-Path -Parent $gpp.Source }
}

$QtBaseDir = Split-Path -Parent (Split-Path -Parent $QtPrefix)
$CmakeExe = Resolve-FirstExisting @(
    (Join-Path $QtBaseDir "Tools\CMake_64\bin\cmake.exe"),
    ((Get-Command cmake -ErrorAction SilentlyContinue) | ForEach-Object { $_.Source })
)
$CtestExe = Join-Path (Split-Path -Parent $CmakeExe) "ctest.exe"
$NinjaExe = Resolve-FirstExisting @(
    (Join-Path $QtBaseDir "Tools\Ninja\ninja.exe"),
    ((Get-Command ninja -ErrorAction SilentlyContinue) | ForEach-Object { $_.Source })
)

# 3. Auto-detect OpenSSL 3 runtime DLLs (needed by Qt6 qopensslbackend.dll for TLS/WSS)
if (-not $OpenSslBin) {
    $OpenSslBin = Resolve-FirstExisting @(
        (Join-Path $QtBaseDir "Tools\OpenSSLv3\Win_x64\bin"),
        "C:\Program Files\OpenSSL-Win64\bin"
    )
}

Write-Host "QtPrefix  : $QtPrefix" -ForegroundColor Cyan
Write-Host "MingwBin  : $MingwBin" -ForegroundColor Cyan
Write-Host "CMake     : $CmakeExe" -ForegroundColor Cyan
Write-Host "OpenSslBin: $OpenSslBin" -ForegroundColor Cyan

# Prepend MinGW, Qt6 bin, and OpenSSL 3 bin to PATH for build & ctest runtime
$env:PATH = "$MingwBin;$(Join-Path $QtPrefix 'bin');$OpenSslBin;$env:PATH"

# 4. Configure & Build Release
$GeneratorArgs = if ($NinjaExe) {
    @("-G", "Ninja", "-DCMAKE_MAKE_PROGRAM=$NinjaExe")
} else {
    @("-G", "MinGW Makefiles")
}

& $CmakeExe -S $ProjectRoot -B $BuildDir @GeneratorArgs `
    "-DCMAKE_BUILD_TYPE=Release" `
    "-DCMAKE_PREFIX_PATH=$QtPrefix" `
    "-DCMAKE_C_COMPILER=$(Join-Path $MingwBin 'gcc.exe')" `
    "-DCMAKE_CXX_COMPILER=$(Join-Path $MingwBin 'g++.exe')"
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

& $CmakeExe --build $BuildDir --parallel
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

# 5. Run QtTest core + TLS/WSS integration tests
if (-not $SkipTests) {
    Write-Host "Running hajimi_core_tests..." -ForegroundColor Cyan
    & $CtestExe --test-dir $BuildDir --output-on-failure
    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
}

# 6. Deploy standalone portable Windows folder via windeployqt
if (-not $SkipDeploy) {
    Write-Host "Packaging portable folder into $DistDir ..." -ForegroundColor Cyan
    if (Test-Path $DistDir) {
        Remove-Item -Recurse -Force $DistDir
    }
    New-Item -ItemType Directory -Force -Path $DistDir | Out-Null

    $ExeSrc = Join-Path $BuildDir "HajimiDesktop.exe"
    Copy-Item -Force $ExeSrc (Join-Path $DistDir "HajimiDesktop.exe")

    $WinDeployQt = Join-Path $QtPrefix "bin\windeployqt.exe"
    & $WinDeployQt --release --no-translations --no-opengl-sw --dir $DistDir (Join-Path $DistDir "HajimiDesktop.exe")
    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

    # Trim unused optional PDF imageformat plugin to keep the portable bundle lean
    Remove-Item -Force -ErrorAction SilentlyContinue (Join-Path $DistDir "Qt6Pdf.dll")
    Remove-Item -Force -ErrorAction SilentlyContinue (Join-Path $DistDir "imageformats\qpdf.dll")

    # Ensure TLS OpenSSL plugin & OpenSSL 3 runtime DLLs are bundled
    $TlsDst = Join-Path $DistDir "tls"
    New-Item -ItemType Directory -Force -Path $TlsDst | Out-Null
    $TlsPlugin = Join-Path $QtPrefix "plugins\tls\qopensslbackend.dll"
    if (Test-Path $TlsPlugin) {
        Copy-Item -Force $TlsPlugin (Join-Path $TlsDst "qopensslbackend.dll")
    }
    foreach ($dll in @("libssl-3-x64.dll", "libcrypto-3-x64.dll")) {
        $srcDll = Join-Path $OpenSslBin $dll
        if (Test-Path $srcDll) {
            Copy-Item -Force $srcDll (Join-Path $DistDir $dll)
        }
    }
    foreach ($rtDll in @("libgcc_s_seh-1.dll", "libstdc++-6.dll", "libwinpthread-1.dll")) {
        $srcRt = Join-Path $MingwBin $rtDll
        if (Test-Path $srcRt) {
            Copy-Item -Force $srcRt (Join-Path $DistDir $rtDll)
        }
    }

    # Write qt.conf so launching from any working directory (e.g., Windows Run autostart) resolves local Qt plugins
    Set-Content -Path (Join-Path $DistDir "qt.conf") -Value "[Paths]`r`nPlugins = ." -Encoding Ascii

    & (Join-Path $PSScriptRoot "stage-maintenance.ps1") -Destination $DistDir -Cache (Join-Path $BuildDir "maintenance-vendor")
    $TotalMb = [math]::Round(((Get-ChildItem $DistDir -Recurse -File | Measure-Object -Property Length -Sum).Sum / 1MB), 2)
    Write-Host "Portable package ready: $DistDir\HajimiDesktop.exe ($TotalMb MB total)" -ForegroundColor Green
}
