<#
.SYNOPSIS  Para o laboratório. Mantém os dados (volumes) por padrão.
.PARAMETER Remove  Remove os containers do laboratório (docker compose down).
.PARAMETER Purge   Remove também os volumes DESTE laboratório (pede confirmação). Nunca toca em outros projetos.
#>
param([switch] $Remove, [switch] $Purge)
. "$PSScriptRoot\_common.ps1"

if ($Purge) {
    $answer = Read-Host 'Apagar containers e volumes do projeto sd-aula04 (dados do laboratório)? [s/N]'
    if ($answer -ne 's') { Write-Host 'Cancelado.'; exit 0 }
    Invoke-Compose down -v
} elseif ($Remove) {
    Invoke-Compose down
} else {
    Invoke-Compose stop
}
Write-Ok 'Laboratório parado'
