<#
.SYNOPSIS
    Builds libv2ray.aar (Xray core + embedded AmneziaWG engine) and installs it
    into V2rayNG/app/libs.

.DESCRIPTION
    Runs "gomobile bind" over the AndroidLibXrayLite module. The module now carries
    two engines in one Go runtime: the Xray core (libv2ray_main.go) and the
    amneziawg-go tunnel (awg.go, package libv2ray). A single bind produces a single
    libgojni.so - two gomobile aars cannot coexist in one APK because each would
    ship its own Go runtime under the same soname.

    Host-side "go test" runs first and must pass: it exercises the AWG UAPI
    rendering (the controller itself needs a Linux TUN and only builds for
    android/linux).

.PARAMETER NdkHome
    Android NDK directory. Defaults to $env:ANDROID_NDK_HOME, then to the newest NDK
    found in $env:ANDROID_HOME or C:\AndroidSDK.

.PARAMETER Abi
    ABIs to build (gomobile arch names are mapped automatically).
    Default: arm64-v8a (the only ABI the APK ships).

.PARAMETER OutputDir
    Where libv2ray.aar is copied. Default: V2rayNG\app\libs.

.EXAMPLE
    powershell -ExecutionPolicy Bypass -File .\build-libv2ray.ps1
#>
[CmdletBinding()]
param(
    [string] $NdkHome,
    [string[]] $Abi = @('arm64-v8a'),
    [string] $OutputDir
)

$ErrorActionPreference = 'Stop'
$Abi = @($Abi | ForEach-Object { $_ -split '[,;\s]+' } | Where-Object { $_ })

$repoRoot = $PSScriptRoot
if (-not $OutputDir) { $OutputDir = Join-Path $repoRoot 'V2rayNG\app\libs' }
$moduleDir = Join-Path $repoRoot 'AndroidLibXrayLite'

function Fail([string] $message) {
    Write-Host "ERROR: $message" -ForegroundColor Red
    exit 1
}

# ---------------------------------------------------------------------------------------
# Locate the NDK (gomobile needs it for the native toolchain)
# ---------------------------------------------------------------------------------------
if (-not $NdkHome) { $NdkHome = $env:ANDROID_NDK_HOME }
if (-not $NdkHome) { $NdkHome = $env:NDK_HOME }
if (-not $NdkHome) {
    $sdkRoots = @($env:ANDROID_HOME, $env:ANDROID_SDK_ROOT, 'C:\AndroidSDK') |
        Where-Object { $_ -and (Test-Path $_) } | Select-Object -Unique
    foreach ($sdk in $sdkRoots) {
        $ndkDir = Join-Path $sdk 'ndk'
        if (Test-Path $ndkDir) {
            $NdkHome = (Get-ChildItem $ndkDir -Directory | Sort-Object Name -Descending |
                Select-Object -First 1).FullName
            if ($NdkHome) { break }
        }
    }
}
if (-not $NdkHome -or -not (Test-Path $NdkHome)) {
    Fail "Android NDK not found. Set ANDROID_NDK_HOME or pass -NdkHome."
}

# ---------------------------------------------------------------------------------------
# Locate Go and the gomobile binary
# ---------------------------------------------------------------------------------------
$go = Get-Command go -ErrorAction SilentlyContinue
if (-not $go) {
    foreach ($candidate in @("$env:ProgramFiles\Go\bin\go.exe", "$env:LOCALAPPDATA\Programs\Go\bin\go.exe")) {
        if (Test-Path $candidate) { $go = $candidate; break }
    }
}
if (-not $go) { Fail "Go not found on PATH. Install Go 1.24+ first." }
$goExe = if ($go -is [string]) { $go } else { $go.Source }

$gopath = (& $goExe env GOPATH | Select-Object -First 1)
$gomobile = Join-Path $gopath 'bin\gomobile.exe'
if (-not (Test-Path $gomobile)) { $gomobile = (Get-Command gomobile -ErrorAction SilentlyContinue).Source }
if (-not $gomobile -or -not (Test-Path $gomobile)) {
    Fail "gomobile not found. Run: go install golang.org/x/mobile/cmd/gomobile@latest && gomobile init"
}

Write-Host "Go:         $goExe"
Write-Host "gomobile:   $gomobile"
Write-Host "NDK:        $NdkHome"
Write-Host "Module:     $moduleDir"
Write-Host "ABIs:       $($Abi -join ', ')"
Write-Host "Output:     $OutputDir"

$env:ANDROID_NDK_HOME = $NdkHome
$env:NDK_HOME = $NdkHome

# ---------------------------------------------------------------------------------------
# Host tests (UAPI rendering); a red test must stop the build.
# ---------------------------------------------------------------------------------------
Write-Host "`n>> go test ." -ForegroundColor Cyan
Push-Location $moduleDir
try {
    & $goExe test .
    if ($LASTEXITCODE -ne 0) { Fail "go test failed with exit code $LASTEXITCODE" }
} finally {
    Pop-Location
}

# ---------------------------------------------------------------------------------------
# gomobile bind. Same flags as the upstream CI: api 24, trimmed, stripped.
# ---------------------------------------------------------------------------------------
$archMap = @{
    'arm64-v8a'   = 'arm64'
    'armeabi-v7a' = 'arm'
    'x86'         = '386'
    'x86_64'      = 'amd64'
}
$archs = foreach ($abiName in $Abi) {
    if (-not $archMap.ContainsKey($abiName)) { Fail "Unknown ABI '$abiName'" }
    $archMap[$abiName]
}
$target = 'android/' + ($archs -join ',android/')

Write-Host "`n>> gomobile bind $target" -ForegroundColor Cyan
Push-Location $moduleDir
try {
    & $gomobile bind -v -androidapi 24 -target $target `
        -trimpath -ldflags='-s -w -buildid= -checklinkname=0' -o libv2ray.aar .
    $exit = $LASTEXITCODE
} finally {
    Pop-Location
}
if ($exit -ne 0) { Fail "gomobile bind failed with exit code $exit" }

$aar = Join-Path $moduleDir 'libv2ray.aar'
if (-not (Test-Path $aar)) { Fail "gomobile did not produce $aar" }

New-Item -ItemType Directory -Force -Path $OutputDir | Out-Null
Copy-Item $aar (Join-Path $OutputDir 'libv2ray.aar') -Force

$item = Get-Item (Join-Path $OutputDir 'libv2ray.aar')
Write-Host "`nBuilt:" -ForegroundColor Green
Write-Host ("  {0}  ({1:N0} bytes)" -f $item.FullName, $item.Length)
