<#
.SYNOPSIS  Sobe o laboratório, espera todos os serviços ficarem saudáveis e mostra as URLs.
.PARAMETER Build  Reconstrói as imagens antes de subir.
.EXAMPLE   .\scripts\start.ps1 -Build
#>
param([switch] $Build)
. "$PSScriptRoot\_common.ps1"

Write-Step 'Subindo containers'
if ($Build) { Invoke-Compose up -d --build } else { Invoke-Compose up -d }

Write-Step 'Aguardando saúde dos serviços'
if (-not (Wait-Healthy 300)) {
    Write-Fail 'Alguns serviços não ficaram saudáveis. Veja: docker compose -p sd-aula04 logs backend'
    exit 1
}
Write-Ok 'Tudo saudável'
Show-Urls
