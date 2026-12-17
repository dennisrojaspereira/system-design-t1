<#
.SYNOPSIS  Verifica pré-requisitos e recursos da máquina e constrói as imagens do laboratório.
.EXAMPLE   .\scripts\setup.ps1
#>
. "$PSScriptRoot\_common.ps1"

Write-Step 'Docker'
try { $info = docker info --format '{{json .}}' | ConvertFrom-Json } catch { Write-Fail 'Docker não está rodando. Abra o Docker Desktop.'; exit 1 }
$memGb = [math]::Round($info.MemTotal / 1GB, 1)
Write-Ok "Docker $($info.ServerVersion) · $($info.NCPU) CPUs · $memGb GB para o WSL2"
if ($memGb -lt 6) { Write-Warn2 'Menos de 6 GB para o Docker: o laboratório usa ~4 GB. Feche outros stacks ou aumente o limite do WSL2.' }

Write-Step 'Memória do host'
$os = Get-CimInstance Win32_OperatingSystem
$free = [math]::Round($os.FreePhysicalMemory / 1MB, 1)
$total = [math]::Round($os.TotalVisibleMemorySize / 1MB, 1)
Write-Ok "$free GB livres de $total GB"

Write-Step 'Portas do laboratório'
$ports = 8094, 8084, 8085, 8086, 8096, 3004, 9194, 16694, 5442, 9192
$mine = docker ps --filter "label=com.docker.compose.project=$script:Project" --format '{{.Ports}}'
foreach ($p in $ports) {
    $busy = Get-NetTCPConnection -State Listen -LocalPort $p -ErrorAction SilentlyContinue
    if ($busy -and -not ($mine -match ":$p->")) { Write-Warn2 "porta $p ocupada por outro processo (defina AULA04_* no ambiente para trocar)" }
    else { Write-Ok "porta $p" }
}

Write-Step 'Outros projetos Docker (não serão alterados)'
docker ps --format '  {{.Names}}  {{.Status}}' | Where-Object { $_ -notmatch $script:Project }

Write-Step 'Construindo imagens (primeira vez: alguns minutos)'
Invoke-Compose build
Write-Ok 'Imagens prontas. Próximo passo: .\scripts\start.ps1'
