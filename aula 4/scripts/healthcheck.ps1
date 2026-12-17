<#
.SYNOPSIS  Verifica cada serviço do laboratório e a consistência financeira.
#>
. "$PSScriptRoot\_common.ps1"
$failed = 0
Write-Step 'Serviços'
foreach ($name in $script:Urls.Keys) {
    if (Test-Url $script:Urls[$name]) { Write-Ok "$name  $($script:Urls[$name])" } else { Write-Fail "$name  $($script:Urls[$name])"; $failed++ }
}
Write-Step 'Dependências vistas pelo backend'
try {
    $h = Invoke-Lab GET '/api/lab/health'
    $h.PSObject.Properties | ForEach-Object { Write-Host ("  {0,-12} {1}" -f $_.Name, ($_.Value | ConvertTo-Json -Compress)) }
} catch { Write-Fail "backend: $($_.Exception.Message)"; $failed++ }
Write-Step 'ACL de pagamentos (Flagsmith)'
try {
    $r = Invoke-Lab GET '/api/lab/psp-routing'
    if ($r.flagsmithReady) {
        Write-Ok ("Flagsmith pronto · NovaPay {0}% · flag {1}" -f [math]::Round($r.rollout.percent), $(if ($r.rollout.enabled) { 'ligada' } else { 'desligada' }))
    } else { Write-Warn2 "Flagsmith ainda não inicializado ($($r.flagsmithError)) — pagamentos usam o provedor padrão $($r.defaultProvider)" }
    Write-Host ("  Lia -> {0} · Rafa -> {1}" -f $r.preview.lia.provider, $r.preview.rafa.provider)
} catch { Write-Fail "roteamento: $($_.Exception.Message)"; $failed++ }
Write-Step 'Consistência financeira'
try {
    $f = Invoke-Lab GET '/api/finance/summary'
    if ($f.ledger.balanced) { Write-Ok 'ledger balanceado' } else { Write-Fail 'ledger desbalanceado'; $failed++ }
    if ($f.divergences.Count -eq 0) { Write-Ok 'sem divergências PSP × ledger' } else { Write-Warn2 "$($f.divergences.Count) divergência(s) — rode a reconciliação" }
} catch { Write-Fail $_.Exception.Message; $failed++ }
if ($failed -gt 0) { exit 1 }
