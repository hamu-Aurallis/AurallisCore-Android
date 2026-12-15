param(
    [ValidateSet("debug", "release")]
    [string]$Variant = "release"
)

$ErrorActionPreference = 'Stop'
$projectRoot = Split-Path -Parent $MyInvocation.MyCommand.Path
$toolchain = 'D:\Aurallis Core\_android_toolchain'
$jdk = Join-Path $toolchain 'jdk-17'
$sdk = Join-Path $toolchain 'sdk'
$gradle = Join-Path $toolchain 'gradle-8.10.2\bin\gradle.bat'

if (-not (Test-Path $jdk)) { throw "JDK not found at $jdk" }
if (-not (Test-Path $sdk)) { throw "Android SDK not found at $sdk" }
if (-not (Test-Path $gradle)) { throw "Gradle not found at $gradle" }

$env:JAVA_HOME = $jdk
$env:ANDROID_HOME = $sdk
$env:ANDROID_SDK_ROOT = $sdk
$env:PATH = "$jdk\bin;$sdk\platform-tools;" + $env:PATH

Set-Location $projectRoot
$task = if ($Variant -eq "release") { "assembleRelease" } else { "assembleDebug" }
Write-Host "Building Aurallis Core for Android ($task)..."
& $gradle $task --no-daemon --stacktrace
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

$apkSrc = if ($Variant -eq "release") {
    $signed = Join-Path $projectRoot 'app\build\outputs\apk\release\app-release.apk'
    if (Test-Path $signed) { $signed } else { Join-Path $projectRoot 'app\build\outputs\apk\release\app-release-unsigned.apk' }
} else {
    Join-Path $projectRoot 'app\build\outputs\apk\debug\app-debug.apk'
}
$gradleBuildText = Get-Content (Join-Path $projectRoot 'app\build.gradle.kts') -Raw
$verMatch = [regex]::Match($gradleBuildText, 'versionName\s*=\s*"([^"]+)"')
$versionName = if ($verMatch.Success) { $verMatch.Groups[1].Value } else { "1.0.5" }
$distDir = Join-Path $projectRoot 'dist'
New-Item -ItemType Directory -Force -Path $distDir | Out-Null
$apkDst = if ($Variant -eq "release") {
    Join-Path $distDir "AurallisCore-Android-v$versionName.apk"
} else {
    Join-Path $distDir "AurallisCore-Android-v$versionName-debug.apk"
}
Copy-Item -Force $apkSrc $apkDst
$info = Get-Item $apkDst
$hash = (Get-FileHash $apkDst -Algorithm SHA256).Hash
Write-Host "APK Ready: $apkDst ($([math]::Round($info.Length / 1MB, 2)) MB)"
Write-Host "SHA-256 : $hash"
