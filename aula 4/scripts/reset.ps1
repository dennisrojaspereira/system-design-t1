<#
.SYNOPSIS  Restaura os dados do laboratório (Lia e Rafa com R$ 500, 1 fone em estoque, modo corrigido).
           Não reinicia containers e não apaga volumes.
#>
. "$PSScriptRoot\_common.ps1"
Invoke-Lab POST '/api/lab/reset' | Out-Null
Write-Ok 'Dados do laboratório restaurados'
Show-Wallets
