# 02 · Modelo de dados

Migrations: `backend/src/main/resources/db/migration/V1__schema.sql` (Flyway) e `fake-psp/src/main/resources/db/migration/V1__psp.sql`.
Todo valor monetário é `bigint` em **centavos**; moeda em `char(3)`.

```mermaid
erDiagram
  customers ||--o{ orders : faz
  products ||--|| inventory : estoque
  orders ||--o{ inventory_reservations : reserva
  orders ||--|| payment_intents : "1 intent por pedido"
  payment_intents ||--o{ payment_attempts : tentativas
  payment_intents ||--o{ refunds : estornos
  payment_intents ||--o{ wallet_holds : bloqueio
  customers ||--|| wallets : carteira
  wallets ||--|| accounts : "projeção da conta"
  ledger_transactions ||--|{ ledger_entries : "débitos = créditos"
  accounts ||--o{ ledger_entries : movimenta
  orders ||--|| saga_instances : coordena
  saga_instances ||--o{ saga_steps : passos
  outbox_events }o--|| orders : "chave = orderId"
  processed_events }o--|| outbox_events : "dedup por eventId"
  webhook_events ||--o{ webhook_receipts : recebimentos
  reconciliation_runs ||--o{ reconciliation_findings : achados
```

## Garantias no próprio banco

| Garantia | Implementação |
|---|---|
| Estoque nunca negativo | `inventory.available CHECK (available >= 0)` + coluna `version` (lock otimista) |
| Uma reserva ativa por pedido | índice único parcial `inventory_reservations(order_id) WHERE status IN ('RESERVED','CONFIRMED')` |
| Uma intenção de pagamento por pedido | `payment_intents.order_id UNIQUE` |
| Tentativas numeradas | `payment_attempts UNIQUE (intent_id, attempt_no)` |
| No máximo um estorno por cobrança | `refunds.charge_id UNIQUE`, `psp_idempotency_key UNIQUE` |
| Idempotência da API | `idempotency_keys PRIMARY KEY (scope, idempotency_key)` + `request_fingerprint` (SHA-256 do corpo) + resposta persistida |
| Webhook aplicado uma vez | `webhook_events.event_id PRIMARY KEY` |
| Bloqueio nunca negativo | `wallets.held_cents CHECK (held_cents >= 0)` + UPDATE condicional `balance - held >= valor` |
| Lançamento financeiro único | `ledger_transactions.idempotency_key UNIQUE` (`charge:<id>`, `refund:<id>`) |
| Ledger imutável | triggers `BEFORE UPDATE OR DELETE` em `ledger_transactions` e `ledger_entries` |
| Ledger balanceado | `CONSTRAINT TRIGGER ledger_entries_balanced ... DEFERRABLE INITIALLY DEFERRED`: no COMMIT, soma de débitos = soma de créditos por transação e moeda |
| Consumidor idempotente | `processed_events PRIMARY KEY (consumer_group, event_id)` |
| Uma saga por pedido | `saga_instances.order_id UNIQUE` |

## Banco do PSP (separado)

`charges` (`idempotency_key UNIQUE`, `fingerprint`, `refunded_cents`), `refunds`, `webhook_events`, `psp_settings`.
A TechShop **nunca** lê essas tabelas: consulta pela API (`GET /v1/charges?reference=<intent>`), como faria com um PSP real.
O inspetor de dados mostra as duas visões lado a lado para comparar.
