# 10 · Observabilidade

## Métricas (Micrometer → Prometheus → Grafana)

Dashboard provisionado: **TechShop · Aula 04 — Checkout e Pagamentos** (`http://localhost:3004`, página inicial).

| Painel | Métrica |
|---|---|
| Pedidos criados | `techshop_orders_total` |
| Pagamentos aprovados / timeout / recusados / indisponível | `techshop_payments_total{result}` |
| Pagamentos pendentes · idade do mais antigo | `techshop_payments_pending`, `techshop_payments_pending_oldest_seconds` |
| Cobranças duplicadas no PSP | `techshop_psp_duplicate_charges` |
| Estornos | `techshop_refunds_confirmed_total` |
| Reservas expiradas | `techshop_reservations_expired_total` |
| Latência p50/p95/p99 do checkout | `http_server_requests_seconds_bucket{uri=~"/api/checkout|/api/orders/{id}/pay"}` |
| Outbox pendente | `techshop_outbox_pending` |
| Lag por consumer group | `techshop_kafka_consumer_lag{group}` |
| Falhas de reconciliação | `techshop_reconciliation_failures_total` |
| Divergências financeiras (quantidade e valor) | `techshop_financial_divergences`, `techshop_financial_divergence_amount_cents` |
| Ledger desbalanceado | `techshop_ledger_imbalance_cents` (deve ser sempre 0) |
| Webhooks recebidos/duplicados/rejeitados | `techshop_webhooks_total{result}` |
| Eventos perdidos no dual write | `techshop_events_lost_total` |

Os gauges são recalculados a partir do banco a cada 3 s (`MetricsRefresher`): o número no Grafana é o mesmo do painel financeiro.

## Logs estruturados

`LOG_FORMAT=ecs` (Compose) gera JSON no formato Elastic Common Schema. O `CorrelationFilter` lê ou cria
`X-Correlation-Id`, coloca no MDC (`correlationId`) e devolve no header da resposta. O mesmo id vai no envelope dos
eventos, no header das chamadas ao PSP e em cada item da timeline.

```powershell
docker compose -p sd-aula04 logs backend | Select-String corr-1a2b3c4d
```

## Tracing (OpenTelemetry → Jaeger)

Micrometer Tracing com bridge OpenTelemetry exporta OTLP para o Jaeger (`http://localhost:16694`). O trace de uma
compra atravessa `techshop-backend` → `fake-psp` (propagação W3C `traceparent` no RestClient) e os consumidores Kafka
(observation habilitada no listener e no template). Desligue com `TRACING_ENABLED=false`.

## Timeline do laboratório

Não é log: cada passo de negócio relevante (`ORDER_CREATED`, `TIMEOUT`, `WEBHOOK_DUPLICATE`, `LEDGER_POSTED`…) é gravado
em `timeline_events` e enviado por SSE (`/api/lab/stream`). A interface acende os componentes da arquitetura usando o
campo `flow` (ex.: `payments>psp`). Clique no correlationId, orderId ou eventId de um item para filtrar a timeline.
