param(
  [switch]$BundleNode = $true
)

$ErrorActionPreference = 'Stop'

$launcherDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$repoRoot = Split-Path -Parent $launcherDir
$exeSource = Join-Path $launcherDir 'build\Quest-AR-Shell.exe'

if (-not (Test-Path $exeSource)) {
  Write-Host 'Building Quest-AR-Shell.exe first...'
  & (Join-Path $launcherDir 'build.ps1')
}

$stageDir = Join-Path $repoRoot 'dist\Quest-AR-Shell'
if (Test-Path $stageDir) {
  Remove-Item -Recurse -Force $stageDir
}
New-Item -ItemType Directory -Force -Path $stageDir | Out-Null

# 1. Native Windows launcher binary + top-level docs
Copy-Item $exeSource (Join-Path $stageDir 'Quest-AR-Shell.exe')
Copy-Item (Join-Path $repoRoot 'APP_CONTRACT.md') (Join-Path $stageDir 'APP_CONTRACT.md')

# 2. Bundle Node.js runtime if requested (for zero external dependencies on target PC)
if ($BundleNode) {
  $nodeCmd = Get-Command node.exe -ErrorAction SilentlyContinue
  if ($nodeCmd) {
    $runtimeDir = Join-Path $stageDir 'runtime'
    New-Item -ItemType Directory -Force -Path $runtimeDir | Out-Null
    Copy-Item $nodeCmd.Source (Join-Path $runtimeDir 'node.exe')
  }
}

# 3. Copy pc-controller runtime cleanly (without local data/assets/obj artifacts)
$pcSrc = Join-Path $repoRoot 'pc-controller'
$pcDst = Join-Path $stageDir 'pc-controller'
New-Item -ItemType Directory -Force -Path $pcDst | Out-Null
Copy-Item (Join-Path $pcSrc 'package.json') (Join-Path $pcDst 'package.json')
if (Test-Path (Join-Path $pcSrc 'package-lock.json')) {
  Copy-Item (Join-Path $pcSrc 'package-lock.json') (Join-Path $pcDst 'package-lock.json')
}
Copy-Item -Recurse (Join-Path $pcSrc 'src') (Join-Path $pcDst 'src')
if (Test-Path (Join-Path $pcSrc 'node_modules')) {
  Copy-Item -Recurse (Join-Path $pcSrc 'node_modules') (Join-Path $pcDst 'node_modules')
}
$winBridgeSrc = Join-Path $pcSrc 'win-bridge'
if (Test-Path $winBridgeSrc) {
  $winBridgeDst = Join-Path $pcDst 'win-bridge'
  New-Item -ItemType Directory -Force -Path $winBridgeDst | Out-Null
  Get-ChildItem $winBridgeSrc -Exclude 'bin','obj' | Copy-Item -Recurse -Destination $winBridgeDst
  $publishedWinBridge = Join-Path $winBridgeSrc 'bin\Release\net9.0-windows'
  if (Test-Path $publishedWinBridge) {
    $dstBin = Join-Path $winBridgeDst 'bin\Release\net9.0-windows'
    New-Item -ItemType Directory -Force -Path $dstBin | Out-Null
    Copy-Item -Recurse (Join-Path $publishedWinBridge '*') $dstBin
  }
}
$assetsDst = Join-Path $pcDst 'assets'
New-Item -ItemType Directory -Force -Path $assetsDst | Out-Null
if (Test-Path (Join-Path $pcSrc 'assets\README.txt')) {
  Copy-Item (Join-Path $pcSrc 'assets\README.txt') (Join-Path $assetsDst 'README.txt')
}

# 4. Built-in system apps & starter template only (never personal user apps)
$appsDst = Join-Path $stageDir 'apps'
New-Item -ItemType Directory -Force -Path $appsDst | Out-Null
foreach ($builtin in @('launcher', 'windows-desktop', '_template')) {
  $srcApp = Join-Path $repoRoot "apps\$builtin"
  if (Test-Path $srcApp) {
    $dstApp = Join-Path $appsDst $builtin
    Copy-Item -Recurse $srcApp $dstApp
    $dataSub = Join-Path $dstApp 'data'
    if (Test-Path $dataSub) { Remove-Item -Recurse -Force $dataSub }
  }
}

# 5. Installer & uninstaller helper scripts inside dist bundle
$installScript = @'
param(
  [string]$InstallDir = "$env:ProgramFiles\Quest-AR-Shell"
)
$ErrorActionPreference = 'Stop'
$src = Split-Path -Parent $MyInvocation.MyCommand.Path

if (Test-Path $InstallDir) {
  Remove-Item -Recurse -Force $InstallDir
}
New-Item -ItemType Directory -Force -Path $InstallDir | Out-Null
Get-ChildItem $src -Exclude 'install.ps1','uninstall.ps1' | Copy-Item -Recurse -Destination $InstallDir

$startMenu = Join-Path $env:APPDATA 'Microsoft\Windows\Start Menu\Programs'
$lnk = Join-Path $startMenu 'Quest-AR-Shell.lnk'
$wsh = New-Object -ComObject WScript.Shell
$sc = $wsh.CreateShortcut($lnk)
$sc.TargetPath = Join-Path $InstallDir 'Quest-AR-Shell.exe'
$sc.WorkingDirectory = $InstallDir
$sc.Description = 'Quest-AR-Shell Mixed Reality PC Kernel'
$sc.Save()

Write-Host "Installed Quest-AR-Shell to $InstallDir"
Write-Host "Start Menu shortcut created: $lnk"
Write-Host "User apps live safely in: Documents\Quest-AR-Shell\apps\"
'@

$uninstallScript = @'
param(
  [string]$InstallDir = "$env:ProgramFiles\Quest-AR-Shell",
  [switch]$RemoveAppData
)
$ErrorActionPreference = 'Stop'
Get-Process -Name 'Quest-AR-Shell' -ErrorAction SilentlyContinue | Stop-Process -Force
$lnk = Join-Path $env:APPDATA 'Microsoft\Windows\Start Menu\Programs\Quest-AR-Shell.lnk'
if (Test-Path $lnk) { Remove-Item -Force $lnk }
Remove-ItemProperty -Path 'HKCU:\Software\Microsoft\Windows\CurrentVersion\Run' -Name 'Quest-AR-Shell' -ErrorAction SilentlyContinue
if (Test-Path $InstallDir) { Remove-Item -Recurse -Force $InstallDir }
if ($RemoveAppData) {
  Remove-Item -Recurse -Force (Join-Path $env:APPDATA 'Quest-AR-Shell') -ErrorAction SilentlyContinue
  Remove-Item -Recurse -Force (Join-Path $env:LOCALAPPDATA 'Quest-AR-Shell') -ErrorAction SilentlyContinue
}
Write-Host 'Quest-AR-Shell uninstalled. Your user apps in Documents\Quest-AR-Shell were kept.'
'@

Set-Content -Path (Join-Path $stageDir 'install.ps1') -Value $installScript -Encoding UTF8
Set-Content -Path (Join-Path $stageDir 'uninstall.ps1') -Value $uninstallScript -Encoding UTF8

Write-Host "Packaged standalone bundle at: $stageDir"
