<#
.SYNOPSIS  LAB 11 — a história completa: timeout da Lia, reserva expira, Rafa compra, PSP tinha cobrado a Lia,
           reconciliação descobre, estorno sofre timeout e é confirmado na execução seguinte com a mesma chave.
#>
. "$PSScriptRoot\_common.ps1"
Invoke-Lab POST '/api/lab/scenarios/lab11/apply' | Out-Null
Write-Step '1-2. Lia compra; o PSP cobra mas a resposta se perde (timeout)'
$lia = Invoke-Lab POST '/api/checkout' @{ customerId = 'lia'; sku = 'HEADPHONE-001' } @{ 'Idempotency-Key' = "buy-$(Get-Random)" }
Write-Host "  pedido $($lia.status) · pagamento $($lia.payment.status)" -ForegroundColor Yellow
Write-Step '3. A reserva expira (TTL de 10 s nesta demonstração)'
for ($i = 0; $i -lt 30; $i++) { Start-Sleep 1; $v = Invoke-Lab GET "/api/orders/$($lia.orderId)"; if ($v.status -ne 'PAYMENT_PENDING') { break } }
Write-Host "  pedido da Lia: $($v.status)"
Write-Step '4-5. Rafa compra a unidade liberada'
$rafa = Invoke-Lab POST '/api/checkout' @{ customerId = 'rafa'; sku = 'HEADPHONE-001' } @{ 'Idempotency-Key' = "buy-$(Get-Random)" }
Write-Host "  pedido do Rafa: $($rafa.status)" -ForegroundColor Green
Start-Sleep 2
Write-Step '6-8. Reconciliação: o PSP diz que a Lia foi cobrada → estorno (que sofre timeout)'
Invoke-Lab POST '/api/finance/reconcile' | Out-Null
$f = Invoke-Lab GET '/api/finance/summary'
$f.reconciliationFindings | Select-Object -First 3 | ForEach-Object { Write-Host "  achado: $($_.type) → $($_.action)" }
Write-Host "  estornos pendentes: $(@($f.pending.pendingRefunds).Count)" -ForegroundColor Yellow
Write-Step '9-10. Nova execução reenvia o estorno com a MESMA chave; dinheiro volta'
Start-Sleep 4
Invoke-Lab POST '/api/finance/reconcile' | Out-Null
Start-Sleep 3
Show-Wallets
$f = Invoke-Lab GET '/api/finance/summary'
Write-Host ("  divergências: {0} · ledger balanceado: {1}" -f @($f.divergences).Count, $f.ledger.balanced) -ForegroundColor Green
