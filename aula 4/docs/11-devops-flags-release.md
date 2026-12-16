# 11 · DevOps, feature flags e release train

## Pipeline local

`.\scripts\pipeline.ps1` executa as etapas abaixo e grava `ci-reports\last-run.json` (a aba **Release train** exibe):

```mermaid
flowchart LR
  A[compile] --> B[unit] --> C[integration] --> D[concurrency] --> E[idempotency] --> F[dependencies] --> G[docker build] --> H[deploy local] --> I[smoke]
```

| Etapa | Comando | O que garante |
|---|---|---|
| compile | `gradlew compileJava compileTestJava` | código e testes compilam |
| unit | `:backend:test :fake-psp:test` | regras puras (bucket de flag, HMAC, máquina de estados) |
| integration | `:backend:integrationTest` | PostgreSQL + Kafka reais (Testcontainers), fluxos completos |
| concurrency | `:backend:concurrencyTest` | estoque e carteira sob concorrência |
| idempotency | `:backend:idempotencyTest` | chaves, retry, webhooks, estornos |
| dependencies | `:backend:dependencies` | sem SNAPSHOT no runtime; inventário em `ci-reports\dependencies.txt` |
| docker | `docker compose build` | imagens reprodutíveis (multi-stage) |
| deploy | `docker compose up -d` + espera saúde | sobe a versão nova |
| smoke | compra real + ledger balanceado | a versão nova funciona de ponta a ponta |

## Exemplos para o mundo real (em `devops/`)

| Arquivo | Tecnologia | Para que serve |
|---|---|---|
| `jenkins/Jenkinsfile` | Jenkins | CI clássico com estágios paralelos; publica imagem e atualiza o repositório GitOps |
| `tekton/pipeline.yaml` | Tekton | CI nativo de Kubernetes (Tasks/Pipeline como CRDs) |
| `k8s/base`, `k8s/overlays/local` | Kubernetes + Kustomize | manifests com probes, limites de memória, ConfigMap/Secret |
| `argocd/application.yaml` | Argo CD | GitOps: o cluster converge para o que está no Git (`selfHeal`, `prune`) |
| `kind/kind-config.yaml` + `scripts/k8s-demo.ps1` | kind | demo **opcional** em cluster local separado (`sd-aula04`, UI em `:18094`) |
| `../catalog-info.yaml` | Backstage | catálogo: sistema, componentes, APIs, donos, links de observabilidade |

**GitOps em uma frase:** o CI nunca faz `kubectl apply`; ele publica a imagem e faz commit da nova tag no overlay. O Argo CD
vê o commit e sincroniza. Rollback é `git revert`.

A demo kind foi validada: cria o cluster, carrega as imagens do Compose, aplica o overlay e uma compra confirma com
ledger balanceado. Backend e fake-psp reiniciam 2–3 vezes no início enquanto Postgres e Kafka sobem (em produção:
initContainers ou retry de conexão).

## Feature flags

`feature_flags`: `enabled`, `rollout_percent`, `kill_switch`, `allowlist`, `version`.

```
avaliar(flag, cliente):
  kill_switch        → desligada (vence tudo)
  !enabled           → desligada
  cliente ∈ allowlist → ligada
  crc32(flag + ":" + cliente) % 100 < rollout_percent → ligada   (determinístico: mesmo cliente, mesma resposta)
```

* `checkout_v1`: base, sempre disponível (apps antigos dependem dele).
* `checkout_v2`: tenta de novo automaticamente quando o PSP está indisponível (uma vez, 700 ms depois) e devolve
  campos novos no contrato.
* **Desligar sem abandonar transações:** o pedido grava `checkout_version`; um pedido iniciado em v2 termina em v2 mesmo
  depois do kill switch. A aba Release train mostra pedidos em andamento por versão.
* Com os buckets atuais: Lia = 51 e Rafa = 68 para `checkout_v2` (rollout de 60% liga só a Lia).

## Contratos mobile (app 1.4 × app 2.1)

`/api/mobile/checkout` com `X-App-Version`:

| Campo | App 1.x | App 2.x |
|---|---|---|
| `status` | só `CREATED/PENDING/CONFIRMED/CANCELLED` (estados novos traduzidos) | status completo |
| `total` | reais (número) | mantido por compatibilidade |
| `totalAmount`, `statusDetail`, `nextAction`, `checkoutVersion`, `reservationExpiresAt` | ausentes | presentes (opcionais) |

Regras: campos só são **adicionados**; o servidor traduz estados novos para clientes antigos; o cliente novo trata estado
desconhecido como “em processamento” (tolerant reader). Desligue *Traduzir estados novos* para ver o app 1.4 quebrar
com `REFUND_PENDING`.

## Release train

Deploy ≠ release. O código entra no trem com a flag desligada; o rollout é progressivo (10% → 50% → 100%), observado no
Grafana, com kill switch pronto. A tradução legada só sai quando o app antigo cair abaixo de um limite de uso.
