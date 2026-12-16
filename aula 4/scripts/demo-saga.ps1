<#
.SYNOPSIS  LAB 09/10 — Saga orquestrada com queda do orquestrador e retomada; depois a mesma compra coreografada.
#>
. "$PSScriptRoot\_common.ps1"
Write-Step 'Orquestrada: o orquestrador "cai" logo após reservar o estoque'
Invoke-Lab POST '/api/lab/reset' | Out-Null
Invoke-Lab PUT '/api/lab/settings' @{ 'saga.crash_after_reserve' = 'true' } | Out-Null
try { Invoke-Lab POST '/api/checkout' @{ customerId = 'lia'; sku = 'HEADPHONE-001'; sagaMode = 'ORCHESTRATED' } @{ 'Idempotency-Key' = "buy-$(Get-Random)" } | Out-Null } catch { }
$s = (Invoke-Lab GET '/api/lab/sagas?limit=1')[0]
Write-Host ("  saga {0} parada em {1}" -f $s.status, $s.current_step) -ForegroundColor Yellow
$r = Invoke-Lab POST '/api/lab/sagas/recover'
$s = (Invoke-Lab GET '/api/lab/sagas?limit=1')[0]
Write-Host ("  retomadas: {0} → saga {1} · pedido {2}" -f $r.recovered, $s.status, $s.order_status) -ForegroundColor Green

Write-Step 'Coreografada: cada serviço reage ao evento anterior via Kafka'
Invoke-Lab POST '/api/lab/reset' | Out-Null
$o = Invoke-Lab POST '/api/checkout' @{ customerId = 'rafa'; sku = 'HEADPHONE-001'; sagaMode = 'CHOREOGRAPHED' } @{ 'Idempotency-Key' = "buy-$(Get-Random)" }
Write-Host "  resposta imediata: $($o.status) (o resto acontece por eventos)"
for ($i = 0; $i -lt 20; $i++) {
    Start-Sleep -Milliseconds 500
    $v = Invoke-Lab GET "/api/orders/$($o.orderId)"
    if ($v.status -eq 'CONFIRMED') { break }
}
Write-Host "  estado final: $($v.status)" -ForegroundColor Green
(Invoke-Lab GET '/api/lab/sagas?limit=1')[0].steps | ForEach-Object { Write-Host ("   {0,-16} {1,-8} {2}" -f $_.step, $_.status, $_.actor) }
