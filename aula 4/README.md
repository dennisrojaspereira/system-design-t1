# Aula 04 · Checkout, Pagamentos e Carteira Digital

**System Design na Prática · Tech na Prática**

Laboratório local e executável sobre o que dá errado quando dinheiro e estoque estão em jogo: corrida pela última
unidade, timeout com cobrança duplicada, webhooks repetidos e fora de ordem, eventos perdidos, sagas interrompidas e
reconciliação. Tudo com dados reais, uma interface visual para a aula e testes automatizados.

> A TechShop tem **1 Fone Bluetooth** (R$ 100). **Lia** e **Rafa** têm R$ 500 cada na carteira. Lia compra, sofre
> timeout e tenta de novo; Rafa compra ao mesmo tempo. Ninguém pode pagar duas vezes, o fone não pode ser vendido duas
> vezes e o dinheiro precisa fechar no final.

## Começar

Pré-requisitos: Windows 11, Docker Desktop (WSL2), PowerShell. Java e Node são opcionais (só para rodar testes e o
frontend fora do Docker; os testes precisam de Java 21).

```powershell
.\scripts\setup.ps1      # verifica recursos e portas, constrói as imagens
.\scripts\start.ps1      # sobe tudo, espera ficar saudável e mostra as URLs
```

| O quê | URL |
|---|---|
| **Interface do laboratório** | http://localhost:8094 |
| API (backend) | http://localhost:8084 |
| Fake PSP | http://localhost:8085 |
| Kafka UI | http://localhost:8086 |
| Grafana (dashboard TechShop, sem login) | http://localhost:3004 |
| Prometheus | http://localhost:9194 |
| Jaeger | http://localhost:16694 |
| Flagsmith (rollout do PSP) | http://localhost:8096 (`professor@techshop.local` / `Aula04-Lab!2026`) |
| PostgreSQL | `localhost:5442` (techshop / techshop) |
| Kafka (host) | `localhost:9192` |

As portas foram escolhidas para não colidir com as outras aulas. Para trocar, defina `AULA04_UI_PORT`, `AULA04_API_PORT`,
`AULA04_GRAFANA_PORT` etc. antes do `start.ps1`.

## Scripts

| Script | Faz |
|---|---|
| `setup.ps1` | Docker, memória, portas livres, outros projetos em execução (não os altera), build |
| `start.ps1 [-Build]` | sobe e espera saúde |
| `stop.ps1 [-Remove] [-Purge]` | para; `-Remove` remove containers; `-Purge` apaga **só** os volumes deste projeto (com confirmação) |
| `reset.ps1` | restaura os dados do laboratório sem reiniciar nada |
| `healthcheck.ps1` | serviços + ledger balanceado + divergências |
| `run-tests.ps1 [-Suite …]` | `all`, `unit`, `integration`, `concurrency`, `idempotency` |
| `pipeline.ps1` | pipeline local completo → `ci-reports\last-run.json` (aba Release train) |
| `demo-race-condition.ps1` | LAB 02 nas quatro estratégias |
| `demo-timeout.ps1` | LAB 03/04 sem e com idempotência |
| `demo-saga.ps1` | LAB 09/10 |
| `demo-reconciliation.ps1` | LAB 11, a história completa |
| `k8s-demo.ps1 [-Delete]` | opcional: o mesmo sistema em um cluster kind separado (`sd-aula04`) |

Um `Makefile` com os mesmos alvos existe para quem usa WSL/Git Bash.

## Os laboratórios

| Lab | Tema | Vulnerável → corrigido |
|---|---|---|
| 01 | Caminho feliz | — |
| 02 | Última unidade | SELECT + UPDATE → UPDATE condicional / lock otimista / pessimista |
| 03 | Timeout e cobrança duplicada | chave aleatória → `pi_<intent>` |
| 04 | Idempotência | chave, fingerprint (422), concorrência (409), resultado persistido, restart |
| 05 | Webhooks | sem dedup → assinatura, valor, dedup persistente, sem regressão |
| 06 | Outbox | dual write com queda → transactional outbox, worker parado e retomado |
| 07 | Kafka | partições, groups, offsets, lag, reprocessamento, DLT |
| 08 | Carteira e ledger | partidas dobradas, estorno compensatório, gasto concorrente |
| 09 | Saga orquestrada | queda do orquestrador → retomada pelo estado salvo |
| 10 | Saga coreografada | mesma compra por eventos; comparação |
| 11 | Reconciliação | timeout → reserva expira → Rafa compra → estorno com timeout → consistência |
| 12 | ACL + Flagsmith | segundo PSP (NovaPay) com outro contrato atrás de uma camada anticorrupção; rollout por % no Flagsmith; retry em outro PSP → provedor fixo no intent |

Cada um tem botão **Preparar** na aba Cenários. Roteiro completo (15 min, 30 min, 2 h): [docs/12-roteiro-professor.md](docs/12-roteiro-professor.md).

## A interface

* **Laboratório:** loja (produto, estoque, Lia e Rafa, Comprar, Pagar novamente, Estornar, Compras simultâneas, saga),
  arquitetura que acende com os eventos reais, painel de falhas e linha do tempo com correlationId/orderId/eventId.
* **ACL · PSPs:** porcentagem do NovaPay no Flagsmith, kill switch, roteamento fixo × vulnerável, Flagsmith fora do ar,
  contrato PayFlow × NovaPay lado a lado e tentativas por provedor.
* **Cenários**, **Financeiro** (saldos, cobranças do PSP, estornos, ledger, pendências, divergências, reconciliação),
  **Eventos & Kafka** (outbox, tópicos, groups, lag, DLT, webhooks), **Sagas**, **Inspetor de dados** (TechShop e PSP,
  somente leitura), **Mobile & Flags** e **Release train**.

As simulações de falha só existem com `LAB_ENABLED=true` (perfil local); sem ela os endpoints `/api/lab/**` nem são registrados.

## Testes

```powershell
.\scripts\run-tests.ps1           # 43 testes: unidade, concorrência, idempotência, integração
```

JUnit 5 + Testcontainers (PostgreSQL 17 e Kafka 3.9 reais) + um PSP em memória com falhas programáveis. Última execução:
43/43 aprovados (inclui os 11 da ACL com dois PSPs).

## Estrutura

```
aula 4/
├─ backend/            Spring Boot 3.5 · Java 21 · monólito modular (checkout, orders, inventory, payments,
│                      wallet, ledger, events, saga, reconciliation, flags, mobile, lab, observability)
├─ fake-psp/           dois PSPs simulados (PayFlow /v1 e NovaPay /novapay/v2) com banco próprio,
│                      idempotência e webhooks assinados
├─ frontend/           React 19 + TypeScript + Vite + Tailwind 4 (servido por nginx)
├─ observability/      Prometheus, datasources e dashboard do Grafana
├─ devops/             Jenkinsfile, Tekton, Kubernetes (Kustomize), Argo CD, kind
├─ scripts/            PowerShell
├─ docs/               01–12, ADRs
├─ catalog-info.yaml   Backstage
└─ docker-compose.yml  projeto "sd-aula04"
```

## Documentação

1. [Arquitetura (C1–C4)](docs/01-arquitetura.md) · 2. [Modelo de dados](docs/02-modelo-de-dados.md) ·
3. [Checkout e estoque](docs/03-checkout-e-estoque.md) · 4. [Pagamentos e idempotência](docs/04-pagamentos-timeout-idempotencia.md) ·
5. [Webhooks](docs/05-webhooks.md) · 6. [Outbox e Kafka](docs/06-outbox-e-kafka.md) · 7. [Carteira e ledger](docs/07-carteira-e-ledger.md) ·
8. [Sagas](docs/08-sagas.md) · 9. [Reconciliação](docs/09-reconciliacao.md) · 10. [Observabilidade](docs/10-observabilidade.md) ·
11. [DevOps, flags e release train](docs/11-devops-flags-release.md) · 12. [Roteiro do professor](docs/12-roteiro-professor.md) ·
13. [ACL com dois PSPs e Flagsmith](docs/13-acl-e-flagsmith.md) ·
[ADRs](docs/adr/) · [Progresso](PROGRESS.md)

## Recursos

Medido com tudo rodando: ~1,8 GB de memória para os 12 containers (Kafka ~370–570 MB, Kafka UI ~300 MB,
Flagsmith ~300 MB + banco ~55 MB, backend ~290 MB). Limites somados no Compose: ~5,4 GB. A demo kind opcional acrescenta ~1,9 GB enquanto estiver ativa.

## Limitações conhecidas

* O fake-psp é um simulador: não há cartão, antifraude nem arquivos de liquidação; a reconciliação consulta a API.
  PayFlow e NovaPay rodam no mesmo processo e compartilham o painel de falhas.
* O Flagsmith só existe no Compose. Na demo kind o backend roda sem ele e usa o provedor padrão (PayFlow).
  O backend chama a API REST do Flagsmith a cada pagamento; em produção, prefira o SDK com avaliação local.
* Uma réplica do backend no Compose (o código suporta mais: `SKIP LOCKED` na outbox e consumidores idempotentes).
* Sem autenticação: é um laboratório local. Segredos de exemplo estão em claro no Compose e nos manifests.
* Tabelas de idempotência e `processed_events` não têm expurgo.
* Jenkinsfile, Tekton e Argo CD são exemplos documentados, não executados aqui; a pipeline real do laboratório é `scripts/pipeline.ps1`.
