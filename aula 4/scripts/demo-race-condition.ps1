<#
.SYNOPSIS  LAB 02 — Lia e Rafa disputam a última unidade. Mostra o bug (SELECT + UPDATE) e as correções.
#>
. "$PSScriptRoot\_common.ps1"
foreach ($strategy in 'NAIVE', 'ATOMIC', 'OPTIMISTIC', 'PESSIMISTIC') {
    Invoke-Lab POST '/api/lab/reset' | Out-Null
    Invoke-Lab PUT '/api/lab/settings' @{ 'inventory.strategy' = $strategy } | Out-Null
    $r = Invoke-Lab POST '/api/lab/race' @{}
    $color = 'Green'; if ($r.activeReservations -gt 1) { $color = 'Red' }
    Write-Host ("`n{0,-12} reservas para 1 unidade: {1}   estoque final: {2}" -f $strategy, $r.activeReservations, $r.stockAfter) -ForegroundColor $color
    foreach ($o in $r.results) { Write-Host ("   {0,-5} {1,-10} {2}" -f $o.customerId, $o.status, $o.cancelReason) }
}
Invoke-Lab POST '/api/lab/reset' | Out-Null
Write-Host "`nNo banco: SELECT * FROM inventory_reservations;  (o modo NAIVE gera duas reservas)" -ForegroundColor Cyan
