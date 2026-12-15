$ErrorActionPreference = 'Stop'

$launcherDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$srcDir = Join-Path $launcherDir 'src'
$buildDir = Join-Path $launcherDir 'build'
New-Item -ItemType Directory -Force -Path $buildDir | Out-Null

$vswhere = Join-Path ${env:ProgramFiles(x86)} 'Microsoft Visual Studio\Installer\vswhere.exe'
if (-not (Test-Path $vswhere)) {
  throw 'vswhere.exe not found. Install Visual Studio Build Tools with C++ desktop workload.'
}

$vsPath = & $vswhere -latest -products * -requires Microsoft.VisualStudio.Component.VC.Tools.x86.x64 -property installationPath
if (-not $vsPath) {
  throw 'MSVC x64 C++ build tools not found via vswhere.'
}

$vcvars = Join-Path $vsPath 'VC\Auxiliary\Build\vcvars64.bat'
if (-not (Test-Path $vcvars)) {
  throw "vcvars64.bat not found at $vcvars"
}

$rcPath = Join-Path $srcDir 'resource.rc'
$resPath = Join-Path $buildDir 'resource.res'
$cppPath = Join-Path $srcDir 'main.cpp'
$exePath = Join-Path $buildDir 'Quest-AR-Shell.exe'
$objPath = Join-Path $buildDir 'main.obj'

$cmd = "call `"$vcvars`" >nul && rc.exe /nologo /I `"$srcDir`" /fo `"$resPath`" `"$rcPath`" && cl.exe /nologo /std:c++20 /O2 /MT /W4 /EHsc /DUNICODE /D_UNICODE /Fo`"$objPath`" `"$cppPath`" `"$resPath`" /link /SUBSYSTEM:WINDOWS /OUT:`"$exePath`""
cmd.exe /c $cmd
if ($LASTEXITCODE -ne 0) {
  throw "Build failed with exit code $LASTEXITCODE"
}

$info = Get-Item $exePath
Write-Host ("Built {0} ({1:N1} KB)" -f $info.FullName, ($info.Length / 1KB))
