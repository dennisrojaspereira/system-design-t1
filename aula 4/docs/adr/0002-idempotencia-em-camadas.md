# ADR 0002 · Idempotência em camadas

**Status:** aceita

## Decisão
1. API: `Idempotency-Key` obrigatória, fingerprint do corpo, resposta persistida, estados IN_PROGRESS/COMPLETED/RETRYABLE.
2. Pagamento: 1 intent por pedido; a chave enviada ao PSP é derivada do intent (`pi_<intentId>`), nunca aleatória.
3. Estorno: chave `rf_<chargeId>`; `refunds.charge_id UNIQUE`.
4. Webhook: `webhook_events.event_id` como PK.
5. Consumidores: `processed_events (consumer_group, event_id)`.
6. Ledger: chave de negócio (`charge:<id>`), não de evento.

## Consequências
Retries, reentregas e reprocessamentos são seguros em qualquer camada. Custo: tabelas extras e limpeza periódica (fora do escopo).
