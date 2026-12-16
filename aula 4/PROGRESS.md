# Progresso · Aula 04

Atualizado em 2026-12-16.

| Fase | Conteúdo | Estado | Como foi verificado |
|---|---|---|---|
| 1 | Estrutura, Compose, PostgreSQL, Kafka KRaft, fake-psp, backend base | ✅ | stack sobe saudável em ~20 s; `healthcheck.ps1` |
| 2 | LAB 01–05: checkout, estoque (4 estratégias), timeout, idempotência, webhooks | ✅ | testes de concorrência e idempotência; scripts `demo-race-condition` e `demo-timeout`; cenários na UI |
| 3 | LAB 06–08: outbox, Kafka (groups, lag, DLT, reprocessamento), carteira e ledger | ✅ | testes de integração com Kafka real; DLT reprocessada; wallet-burst 5/2 |
| 4 | LAB 09–11: sagas orquestrada e coreografada, reconciliação | ✅ | `demo-saga`, `demo-reconciliation` (Lia 500 · Rafa 400 · lojista 100 · 0 divergências) |
| 5 | Interface visual (8 abas), Grafana, tracing, flags, mobile, release train | ✅ | navegador em 1920×1080; consultas do dashboard validadas no Prometheus; traces backend→fake-psp no Jaeger |
| 6 | Testes, pipeline local, DevOps (Jenkins, Tekton, K8s, Argo CD, Backstage), docs, roteiro | ✅ | `pipeline.ps1` 9/9 etapas, 32/32 testes; demo kind aplicada e testada com compra real |

## Testes (última execução)

| Suíte | Testes | Resultado |
|---|---|---|
| Unidade (backend + fake-psp) | 10 | ✅ |
| Concorrência | 5 | ✅ |
| Idempotência | 9 | ✅ |
| Integração (PostgreSQL + Kafka via Testcontainers) | 8 | ✅ |
| **Total** | **32** | **32 aprovados**, suíte completa repetida 3× sem intermitência |

## Problemas encontrados e corrigidos durante a validação

* **Deadlock no reset**: TRUNCATE esperando um consumidor em transação, que esperava a gravação da timeline, que estava na
  fila atrás do TRUNCATE (ciclo invisível ao PostgreSQL). Correção: `lock_timeout` de 2 s + nova tentativa.
* **Eventos de antes do reset aplicados aos dados novos** (ex.: estorno da compra anterior creditando a Lia). Correção:
  os consumidores descartam eventos com `occurredAt` anterior ao último reset.
* **LAB 05/11 com tempos errados** (webhook chegando antes do timeout; estorno confirmado na mesma execução). Ajustados.
* **Conflito de porta do Grafana** com variável `GRAFANA_PORT` global do Windows: variáveis do Compose agora usam o prefixo `AULA04_`.
* **`-d` tratado como `-Debug`** pelo PowerShell no wrapper do Compose. Corrigido.

## Pendências reais

* Expurgo de `idempotency_keys`, `processed_events` e `timeline_events` (não necessário para a aula).
* Jenkinsfile, Tekton e Argo CD são exemplos; não há servidor Jenkins/Tekton/Argo rodando no laboratório.
* Backend e fake-psp reiniciam algumas vezes na demo kind até Postgres e Kafka ficarem prontos (sem initContainers).
