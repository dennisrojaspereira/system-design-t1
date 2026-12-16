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
Write-Step 'Consistência financeira'
try {
    $f = Invoke-Lab GET '/api/finance/summary'
    if ($f.ledger.balanced) { Write-Ok 'ledger balanceado' } else { Write-Fail 'ledger desbalanceado'; $failed++ }
    if ($f.divergences.Count -eq 0) { Write-Ok 'sem divergências PSP × ledger' } else { Write-Warn2 "$($f.divergences.Count) divergência(s) — rode a reconciliação" }
} catch { Write-Fail $_.Exception.Message; $failed++ }
if ($failed -gt 0) { exit 1 }
