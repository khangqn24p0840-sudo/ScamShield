$ErrorActionPreference = "Stop"

$exe = Join-Path $PSScriptRoot "publish\ScamShield.WindowsBridge.exe"
if (-not (Test-Path $exe)) {
    throw "Chua tim thay $exe. Hay tai goi Windows Bridge va giai nen day du truoc."
}

$stateDir = Join-Path $env:LOCALAPPDATA "ScamShieldVN\WindowsBridge"
$keyPath = Join-Path $stateDir "bridge.key"
Start-Process -FilePath $exe -WindowStyle Hidden

for ($i = 0; $i -lt 30 -and -not (Test-Path $keyPath); $i++) {
    Start-Sleep -Milliseconds 200
}

if (-not (Test-Path $keyPath)) {
    throw "Windows Bridge chua tao duoc pairing key. Kiem tra Windows Defender va quyen thu muc."
}

Write-Host ""
Write-Host "ScamShield Windows Bridge da duoc khoi dong an."
Write-Host "Pairing key (chi nhap vao ScamShield trong BlueStacks):" -ForegroundColor Cyan
Write-Host (Get-Content $keyPath -Raw).Trim() -ForegroundColor Yellow
Write-Host ""
Write-Host "Bridge chi lang nghe tren 127.0.0.1:47655; khong mo cong LAN."
Write-Host "Tat ScamShield/BlueStacks se tu dong ngung phien capture sau heartbeat timeout."
