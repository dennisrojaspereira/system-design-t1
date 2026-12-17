<#
.SYNOPSIS  Pipeline local: compila, testa (unidade, integração, concorrência, idempotência), analisa dependências,
           constrói imagens, faz o deploy local e roda smoke tests. Grava ci-reports\last-run.json,
           que a aba "Release train" da interface exibe.
.PARAMETER SkipDeploy  Executa só build e testes.
#>
param([switch] $SkipDeploy)
. "$PSScriptRoot\_common.ps1"
$ErrorActionPreference = 'Continue'
$report = [ordered]@{ startedAt = (Get-Date).ToString('o'); commit = ''; stages = @(); tests = $null; status = 'RUNNING' }
try { $report.commit = (git -C $script:LabRoot rev-parse --short HEAD 2>$null) } catch { }
$reportPath = Join-Path $script:LabRoot 'ci-reports\last-run.json'
$failed = $false

# Sem BOM: Set-Content -Encoding UTF8 do PowerShell 5.1 grava BOM, que leitores JSON rejeitam.
function Save-Report { [IO.File]::WriteAllText($reportPath, ($report | ConvertTo-Json -Depth 6), (New-Object Text.UTF8Encoding $false)) }

function Invoke-Stage([string] $Name, [scriptblock] $Action) {
    if ($script:failed) { $report.stages += [ordered]@{ name = $Name; status = 'SKIPPED'; durationMs = 0 }; return }
    Write-Step $Name
    $sw = [Diagnostics.Stopwatch]::StartNew()
    $ok = $true
    $global:LASTEXITCODE = 0
    try { & $Action; if ($LASTEXITCODE -and $LASTEXITCODE -ne 0) { $ok = $false } } catch { Write-Fail $_.Exception.Message; $ok = $false }
    $status = 'FAILED'; if ($ok) { $status = 'PASSED' }
    $report.stages += [ordered]@{ name = $Name; status = $status; durationMs = $sw.ElapsedMilliseconds }
    if (-not $ok) { $script:failed = $true; Write-Fail "$Name falhou" } else { Write-Ok "$Name ($([math]::Round($sw.Elapsed.TotalSeconds,1)) s)" }
    Save-Report
}

Push-Location $script:LabRoot
try {
    Invoke-Stage 'compile'      { .\gradlew.bat compileJava compileTestJava -q }
    Invoke-Stage 'unit'         { .\gradlew.bat :backend:test :fake-psp:test -q }
    Invoke-Stage 'integration'  { .\gradlew.bat :backend:integrationTest -q }
    Invoke-Stage 'concurrency'  { .\gradlew.bat :backend:concurrencyTest -q }
    Invoke-Stage 'idempotency'  { .\gradlew.bat :backend:idempotencyTest -q }
    Invoke-Stage 'dependencies' {
        # Análise simples: versões resolvidas sem SNAPSHOT e conflitos explícitos.
        $deps = .\gradlew.bat :backend:dependencies --configuration runtimeClasspath -q
        $deps | Out-File (Join-Path $script:LabRoot 'ci-reports\dependencies.txt') -Encoding UTF8
        if ($deps -match 'SNAPSHOT') { throw 'dependência SNAPSHOT no runtime' }
        Write-Host "  $(($deps | Select-String ' --- ').Count) dependências resolvidas (ci-reports\dependencies.txt)"
    }
    Invoke-Stage 'docker' { docker compose -p $script:Project build backend fake-psp frontend }
    if ($SkipDeploy) {
        $report.stages += [ordered]@{ name = 'deploy'; status = 'SKIPPED'; durationMs = 0 }
        $report.stages += [ordered]@{ name = 'smoke'; status = 'SKIPPED'; durationMs = 0 }
    } else {
        Invoke-Stage 'deploy' { docker compose -p $script:Project up -d; if (-not (Wait-Healthy 240)) { throw 'serviços não ficaram saudáveis' } }
        Invoke-Stage 'smoke' {
            Invoke-Lab POST '/api/lab/reset' | Out-Null
            $o = Invoke-Lab POST '/api/checkout' @{ customerId = 'lia'; sku = 'CHARGER-065' } @{ 'Idempotency-Key' = "smoke-$(Get-Random)" }
            if ($o.status -ne 'CONFIRMED') { throw "compra de smoke terminou em $($o.status)" }
            Start-Sleep 3
            $f = Invoke-Lab GET '/api/finance/summary'
            if (-not $f.ledger.balanced) { throw 'ledger desbalanceado' }
            Invoke-Lab POST '/api/lab/reset' | Out-Null
        }
    }
} finally { Pop-Location }

# Resultado dos testes a partir dos relatórios JUnit
$total = 0; $fail = 0; $skip = 0
Get-ChildItem -Path (Join-Path $script:LabRoot '*\build\test-results') -Recurse -Filter 'TEST-*.xml' -ErrorAction SilentlyContinue | ForEach-Object {
    [xml] $x = Get-Content $_.FullName -Raw
    $total += [int] $x.testsuite.tests; $fail += [int] $x.testsuite.failures + [int] $x.testsuite.errors; $skip += [int] $x.testsuite.skipped
}
$report.tests = [ordered]@{ total = $total; passed = $total - $fail - $skip; failed = $fail; skipped = $skip }
$report.finishedAt = (Get-Date).ToString('o')
$report.status = 'PASSED'; if ($failed) { $report.status = 'FAILED' }
Save-Report
Write-Host "`nPipeline $($report.status) · testes: $total ($fail falhas) · relatório: ci-reports\last-run.json" -ForegroundColor $(if ($failed) { 'Red' } else { 'Green' })
if ($failed) { exit 1 }
