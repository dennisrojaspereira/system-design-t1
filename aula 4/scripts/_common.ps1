# Funções compartilhadas pelos scripts do laboratório. Não execute diretamente.
$ErrorActionPreference = 'Stop'
$script:LabRoot = Split-Path -Parent $PSScriptRoot
$script:Project = 'sd-aula04'

$script:Urls = [ordered]@{
    'Laboratório (UI)'      = 'http://localhost:8094'
    'API TechShop'          = 'http://localhost:8084/actuator/health'
    'Fake PSP'              = 'http://localhost:8085/actuator/health'
    'Kafka UI'              = 'http://localhost:8086'
    'Grafana'               = 'http://localhost:3004'
    'Prometheus'            = 'http://localhost:9194'
    'Jaeger'                = 'http://localhost:16694'
    'Flagsmith'             = 'http://localhost:8096/health'
}
$script:Api = 'http://localhost:8084'

# Função simples (sem [Parameter]) de propósito: numa função avançada o PowerShell trataria "-d" como -Debug.
function Invoke-Compose {
    $composeArgs = $args
    Push-Location $script:LabRoot
    try {
        & docker compose -p $script:Project @composeArgs
        if ($LASTEXITCODE -ne 0) { throw "docker compose $($composeArgs -join ' ') falhou (código $LASTEXITCODE)" }
    } finally { Pop-Location }
}

function Write-Step([string] $Text) { Write-Host "`n==> $Text" -ForegroundColor Cyan }
function Write-Ok([string] $Text) { Write-Host "  [ok] $Text" -ForegroundColor Green }
function Write-Warn2([string] $Text) { Write-Host "  [!]  $Text" -ForegroundColor Yellow }
function Write-Fail([string] $Text) { Write-Host "  [x]  $Text" -ForegroundColor Red }

function Test-Url([string] $Url) {
    try {
        $r = Invoke-WebRequest -Uri $Url -UseBasicParsing -TimeoutSec 5
        return ($r.StatusCode -ge 200 -and $r.StatusCode -lt 400)
    } catch { return $false }
}

function Wait-Healthy([int] $TimeoutSeconds = 240) {
    $deadline = (Get-Date).AddSeconds($TimeoutSeconds)
    while ((Get-Date) -lt $deadline) {
        $pending = @()
        foreach ($name in $script:Urls.Keys) {
            if (-not (Test-Url $script:Urls[$name])) { $pending += $name }
        }
        if ($pending.Count -eq 0) { return $true }
        Write-Host ("  aguardando: " + ($pending -join ', '))
        Start-Sleep -Seconds 5
    }
    return $false
}

function Show-Urls {
    Write-Host ''
    Write-Host '  Laboratório TechShop · Aula 04' -ForegroundColor Green
    Write-Host '  ------------------------------------------------------------'
    Write-Host '  Interface do laboratório  http://localhost:8094'
    Write-Host '  API (backend)             http://localhost:8084  (Swagger não incluso; veja docs/)'
    Write-Host '  Fake PSP                  http://localhost:8085'
    Write-Host '  Kafka UI                  http://localhost:8086'
    Write-Host '  Grafana                   http://localhost:3004  (anônimo, dashboard TechShop)'
    Write-Host '  Prometheus                http://localhost:9194'
    Write-Host '  Jaeger                    http://localhost:16694'
    Write-Host '  Flagsmith                 http://localhost:8096  (professor@techshop.local / Aula04-Lab!2026)'
    Write-Host '  PostgreSQL                localhost:5442  (techshop / techshop)'
    Write-Host '  Kafka (host)              localhost:9192'
    Write-Host ''
}

function Invoke-Lab([string] $Method, [string] $Path, $Body = $null, [hashtable] $Headers = @{}) {
    $params = @{ Method = $Method; Uri = "$script:Api$Path"; Headers = $Headers; ContentType = 'application/json; charset=utf-8' }
    if ($null -ne $Body) { $params.Body = [System.Text.Encoding]::UTF8.GetBytes(($Body | ConvertTo-Json -Depth 10 -Compress)) }
    return Invoke-RestMethod @params
}

function Get-Overview { return Invoke-Lab GET '/api/lab/overview' }

function Show-Wallets {
    $o = Get-Overview
    foreach ($w in $o.wallets) {
        '{0,-6} saldo R$ {1,8:N2}   bloqueado R$ {2,7:N2}' -f $w.name, ($w.balance_cents / 100), ($w.held_cents / 100) | Write-Host
    }
}
