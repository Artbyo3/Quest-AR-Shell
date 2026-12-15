param(
    [int]$Count = 2,
    [int]$Width = 1920,
    [int]$Height = 1080,
    [int]$RefreshRate = 90
)

$Count = [Math]::Max(1, [Math]::Min(4, $Count))

$isAdmin = ([Security.Principal.WindowsPrincipal][Security.Principal.WindowsIdentity]::GetCurrent()).IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)
if (-not $isAdmin) {
    Write-Host "[VDD Setup] Requesting Administrator permission to install Virtual Display Driver ($Count x ${Width}x${Height} @ ${RefreshRate}Hz)..." -ForegroundColor Cyan
    $argList = "-ExecutionPolicy Bypass -File `"$PSCommandPath`" -Count $Count -Width $Width -Height $Height -RefreshRate $RefreshRate"
    Start-Process -FilePath "powershell.exe" -ArgumentList $argList -Verb RunAs -Wait
    exit $LASTEXITCODE
}

$ErrorActionPreference = "Stop"

Write-Host "[VDD Setup] Installing open-source Virtual Display Driver (VirtualDrivers.Virtual-Display-Driver)..." -ForegroundColor Cyan
winget install --id VirtualDrivers.Virtual-Display-Driver --accept-package-agreements --accept-source-agreements --silent

$vddDirs = @(
    "C:\VirtualDisplayDriver",
    "C:\Program Files\VirtualDisplayDriver",
    "$env:ProgramData\VirtualDisplayDriver"
)
$targetXml = $null
foreach ($d in $vddDirs) {
    $cand = Join-Path $d "vdd_settings.xml"
    if (Test-Path $cand) {
        $targetXml = $cand
        break
    }
}
if (-not $targetXml) {
    $vddRoot = "C:\VirtualDisplayDriver"
    New-Item -ItemType Directory -Force -Path $vddRoot | Out-Null
    $targetXml = Join-Path $vddRoot "vdd_settings.xml"
}

$xmlContent = @"
<?xml version="1.0" encoding="utf-8"?>
<vdd_settings>
  <monitors>
    <count>$Count</count>
  </monitors>
  <gpu>
    <friendlyname>default</friendlyname>
  </gpu>
  <global>
    <g_refresh_rate>$RefreshRate</g_refresh_rate>
    <g_refresh_rate>60</g_refresh_rate>
  </global>
  <resolutions>
    <resolution>
      <width>$Width</width>
      <height>$Height</height>
      <refresh_rate>$RefreshRate</refresh_rate>
    </resolution>
    <resolution>
      <width>1920</width>
      <height>1080</height>
      <refresh_rate>60</refresh_rate>
    </resolution>
  </resolutions>
</vdd_settings>
"@

Set-Content -Path $targetXml -Value $xmlContent -Encoding UTF8
Write-Host "[VDD Setup] Wrote $Count x ${Width}x${Height} @ ${RefreshRate}Hz config to $targetXml" -ForegroundColor Green

$pnp = Get-PnpDevice -Class Display -ErrorAction SilentlyContinue | Where-Object { $_.FriendlyName -match 'MttVDD|Virtual Display|Indirect' }
if ($pnp) {
    Write-Host "[VDD Setup] Reloading Virtual Display adapter..." -ForegroundColor Cyan
    $pnp | Disable-PnpDevice -Confirm:$false -ErrorAction SilentlyContinue | Out-Null
    Start-Sleep -Milliseconds 600
    $pnp | Enable-PnpDevice -Confirm:$false -ErrorAction SilentlyContinue | Out-Null
}

Add-Type -AssemblyName System.Windows.Forms
Start-Sleep -Seconds 1
[System.Windows.Forms.Screen]::AllScreens | Format-Table DeviceName, Primary, Bounds -AutoSize
Write-Host "[VDD Setup] Done! Your Windows virtual monitors are ready for multi-screen VR." -ForegroundColor Green
