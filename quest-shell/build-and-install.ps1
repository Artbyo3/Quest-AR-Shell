param(
    [switch]$InstallOnly,
    [int]$Port = 8765
)

$ErrorActionPreference = "Stop"
$scriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$apkPath = Join-Path $scriptDir "app\build\outputs\apk\debug\app-debug.apk"

if (-not $env:JAVA_HOME) {
    $jdkCandidates = @(
        "C:\Program Files (x86)\Android\openjdk\jdk-17.0.14",
        "C:\Program Files\Android\Android Studio\jbr",
        "$env:USERPROFILE\.jdks\openjdk-23.0.1"
    )
    foreach ($cand in $jdkCandidates) {
        if (Test-Path (Join-Path $cand "bin\java.exe")) {
            $env:JAVA_HOME = $cand
            break
        }
    }
}
if ($env:JAVA_HOME) {
    $env:Path = "$env:JAVA_HOME\bin;$env:Path"
}

if (-not $InstallOnly) {
    Write-Host "Building Quest Shell debug APK..." -ForegroundColor Cyan
    Push-Location $scriptDir
    try {
        & .\gradlew.bat :app:assembleDebug --no-daemon
        if ($LASTEXITCODE -ne 0) {
            throw "Gradle build failed with exit code $LASTEXITCODE"
        }
    } finally {
        Pop-Location
    }
}

if (-not (Test-Path $apkPath)) {
    throw "APK not found at $apkPath"
}

Write-Host "Checking connected ADB devices..." -ForegroundColor Cyan
$devicesOutput = & adb devices
$devicesOutput | ForEach-Object { Write-Host $_ }

$authorized = $devicesOutput | Select-String -Pattern "^\S+\s+device$"
if (-not $authorized) {
    Write-Host "`nNo authorized Quest device found yet." -ForegroundColor Yellow
    Write-Host "If your Quest 3 shows 'unauthorized', put on the headset and tap 'Allow USB debugging'." -ForegroundColor Yellow
    Write-Host "Then re-run: .\quest-shell\build-and-install.ps1 -InstallOnly" -ForegroundColor Yellow
    exit 2
}

Write-Host "`nInstalling APK onto Quest 3..." -ForegroundColor Cyan
& adb install -r $apkPath
if ($LASTEXITCODE -ne 0) { throw "adb install failed" }

Write-Host "Configuring adb reverse tcp:$Port tcp:$Port..." -ForegroundColor Cyan
& adb reverse "tcp:$Port" "tcp:$Port"
if ($LASTEXITCODE -ne 0) { throw "adb reverse failed" }

Write-Host "Launching com.ol.questshell/.MainActivity..." -ForegroundColor Cyan
& adb shell am start -n "com.ol.questshell/.MainActivity"
if ($LASTEXITCODE -ne 0) { throw "adb am start failed" }

Write-Host "`nDone! Quest Shell is installed, port $Port is reversed, and the app is running." -ForegroundColor Green
