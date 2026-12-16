<#
.SYNOPSIS  LAB 03/04 — O PSP cobra e a resposta se perde. Compara retry sem e com idempotência.
#>
. "$PSScriptRoot\_common.ps1"
function Run([bool] $Idempotent) {
    Invoke-Lab POST '/api/lab/reset' | Out-Null
    Invoke-Lab PUT '/api/lab/settings' @{ 'idempotency.enabled' = "$Idempotent".ToLower(); 'reconciliation.auto' = 'false' } | Out-Null
    Invoke-Lab PUT '/api/lab/psp' @{ chargeMode = 'DROP'; chargeModeOnce = $true; webhookMode = 'DROP' } | Out-Null
    $key = "buy-" + [guid]::NewGuid().ToString().Substring(0, 8)
    $first = Invoke-Lab POST '/api/checkout' @{ customerId = 'lia'; sku = 'HEADPHONE-001' } @{ 'Idempotency-Key' = $key }
    Write-Host ("  1ª tentativa: pedido {0} · pagamento {1}" -f $first.status, $first.payment.status) -ForegroundColor Yellow
    $retry = Invoke-Lab POST "/api/orders/$($first.orderId)/pay" @{} @{ 'Idempotency-Key' = "pay-$($first.orderId)" }
    Write-Host ("  retry:        pedido {0} · pagamento {1}" -f $retry.status, $retry.payment.status)
    $charges = (Invoke-Lab GET '/api/finance/summary').pspCharges | Where-Object { $_.reference -eq $first.payment.intentId }
    $color = 'Green'; if (@($charges).Count -gt 1) { $color = 'Red' }
    Write-Host ("  cobranças no PSP: {0}  chaves: {1}" -f @($charges).Count, (($charges | ForEach-Object { $_.idempotencyKey }) -join ', ')) -ForegroundColor $color
    Invoke-Lab PUT '/api/lab/psp' @{ webhookMode = 'NORMAL' } | Out-Null
}
Write-Step 'Sem idempotência (modo didático vulnerável)'
Run $false
Write-Step 'Com idempotência (mesma chave pi_<intent> em todas as tentativas)'
Run $true
Invoke-Lab POST '/api/lab/reset' | Out-Null
