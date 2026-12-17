<#
.SYNOPSIS  Demonstração OPCIONAL em Kubernetes local (kind): cria o cluster "sd-aula04", carrega as imagens
           construídas pelo Compose e aplica devops/k8s/overlays/local (o mesmo diretório que o Argo CD sincronizaria).
           Não altera outros clusters kind (por exemplo sd-aula01).
.PARAMETER Delete  Remove apenas o cluster sd-aula04.
.EXAMPLE   .\scripts\k8s-demo.ps1        # interface em http://localhost:18094
#>
param([switch] $Delete)
. "$PSScriptRoot\_common.ps1"
$cluster = 'sd-aula04'

if ($Delete) { kind delete cluster --name $cluster; exit $LASTEXITCODE }

Write-Step 'Cluster kind'
if ((kind get clusters) -notcontains $cluster) {
    kind create cluster --config (Join-Path $script:LabRoot 'devops\kind\kind-config.yaml')
    if ($LASTEXITCODE -ne 0) { throw 'falha ao criar o cluster' }
} else { Write-Ok "cluster $cluster já existe" }
$ctx = "kind-$cluster"

Write-Step 'Imagens (construídas pelo docker compose build)'
foreach ($img in 'sd-aula04-backend', 'sd-aula04-fake-psp', 'sd-aula04-frontend') {
    kind load docker-image "${img}:latest" --name $cluster
    if ($LASTEXITCODE -ne 0) { throw "imagem $img não encontrada: rode .\scripts\setup.ps1 antes" }
}

Write-Step 'Aplicando manifests (kustomize)'
kubectl --context $ctx apply -k (Join-Path $script:LabRoot 'devops\k8s\overlays\local')
Write-Step 'Aguardando os pods'
kubectl --context $ctx -n techshop rollout status statefulset/postgres --timeout=180s
kubectl --context $ctx -n techshop rollout status statefulset/kafka --timeout=180s
kubectl --context $ctx -n techshop rollout status deployment/fake-psp --timeout=240s
kubectl --context $ctx -n techshop rollout status deployment/backend --timeout=300s
kubectl --context $ctx -n techshop rollout status deployment/frontend --timeout=120s
kubectl --context $ctx -n techshop get pods
Write-Ok 'Interface no Kubernetes: http://localhost:18094   (remover: .\scripts\k8s-demo.ps1 -Delete)'
