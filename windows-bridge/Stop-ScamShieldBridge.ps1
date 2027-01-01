$ErrorActionPreference = "SilentlyContinue"
$processes = Get-Process -Name "ScamShield.WindowsBridge" -ErrorAction SilentlyContinue
if ($processes) {
    $processes | Stop-Process -Force
    Write-Host "Da dung ScamShield Windows Bridge."
} else {
    Write-Host "Windows Bridge khong chay."
}
