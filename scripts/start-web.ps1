param(
    [int]$Port = 8080,
    [switch]$NoBrowser
)

$ErrorActionPreference = 'Stop'
$Root = Split-Path -Parent $PSScriptRoot
. (Join-Path $PSScriptRoot "env.ps1")

$WebDir = Join-Path $Root "tello-web"
$Url = "http://127.0.0.1:$Port"

# Verifica se a porta já está ocupada
$inUse = Get-NetTCPConnection -LocalPort $Port -State Listen -ErrorAction SilentlyContinue
if ($inUse) {
    Write-Host "A porta $Port ja esta em uso. Tente passar -Port 8081." -ForegroundColor Yellow
    exit 1
}

Write-Host "==========================================" -ForegroundColor Cyan
Write-Host " Tello Studio PC - Servidor Web Isolado" -ForegroundColor Cyan
Write-Host " URL: $Url" -ForegroundColor Green
Write-Host " Python venv: $Root\.venv" -ForegroundColor Gray
Write-Host "==========================================" -ForegroundColor Cyan

if (-not $NoBrowser) {
    Start-Job -ScriptBlock {
        param($u)
        Start-Sleep -Seconds 2
        Start-Process $u
    } -ArgumentList $Url | Out-Null
}

Set-Location $WebDir
python -m uvicorn tello_web_entry:app --host 127.0.0.1 --port $Port
