# 03 · Checkout e estoque (LAB 01 e LAB 02)

## LAB 01 · Caminho feliz

```mermaid
sequenceDiagram
  autonumber
  actor Lia
  participant UI as Lab UI
  participant C as Checkout / Orquestrador
  participant DB as PostgreSQL
  participant P as Payments
  participant PSP as fake-psp
  participant K as Outbox → Kafka
  participant L as Ledger
  Lia->>UI: Comprar (Idempotency-Key buy-lia-…)
  UI->>C: POST /api/checkout
  C->>DB: INSERT orders + saga_instances + idempotency_keys (IN_PROGRESS)
  C->>DB: UPDATE inventory SET available = available - 1 WHERE available >= 1
  C->>P: pay(orderId)
  P->>DB: payment_intent + attempt + bloqueio na carteira (uma transação)
  P->>PSP: POST /v1/charges  Idempotency-Key: pi_<intent>
  PSP-->>P: 200 APPROVED ch_…
  P->>DB: intent SUCCEEDED + outbox PaymentConfirmed
  C->>DB: pedido CONFIRMED, reserva CONFIRMED, saga COMPLETED, resposta persistida
  K-->>L: PaymentConfirmed (eventId)
  L->>DB: DÉBITO wallet:lia / CRÉDITO merchant:techshop + captura do bloqueio
  PSP--)P: webhook charge.succeeded (assinado) → já pago, ignorado
```

**Resultado esperado:** Lia R$ 400,00 · lojista R$ 100,00 · ledger balanceado · estoque 0.

## LAB 02 · Corrida pela última unidade

O bug clássico é ler e depois gravar o valor lido:

```sql
SELECT available FROM inventory WHERE sku = 'HEADPHONE-001';   -- Lia lê 1 · Rafa lê 1
UPDATE inventory SET available = 0 WHERE sku = 'HEADPHONE-001'; -- os dois gravam 0
```

As duas transações acreditam que reservaram. No modo `NAIVE` o laboratório usa uma barreira (`RaceGate`, ativada pelo
botão **Compras simultâneas**) para garantir que as duas leituras aconteçam antes das gravações: o bug fica
**determinístico**, não depende de sorte.

| Estratégia (`inventory.strategy`) | Como funciona | Custo |
|---|---|---|
| `NAIVE` (vulnerável) | SELECT + UPDATE com o valor lido | vende 2 para 1 unidade |
| `ATOMIC` (padrão) | `UPDATE … SET available = available - 1 WHERE sku = ? AND available >= 1` → linhas afetadas 0 ou 1 | um comando, sem lock explícito |
| `OPTIMISTIC` | entidade JPA com `@Version`; conflito → `ObjectOptimisticLockingFailureException` → até 3 novas tentativas | retries sob contenção |
| `PESSIMISTIC` | `SELECT … FOR UPDATE` (`@Lock(PESSIMISTIC_WRITE)`) | serializa os compradores do mesmo SKU |

A tabela `inventory_reservations` guarda a reserva com **TTL** (`reservation.ttl_seconds`, padrão 600 s). Um job a cada
segundo expira reservas vencidas, devolve o estoque e cancela o pedido (`RESERVATION_EXPIRED`). O botão **Expirar reserva**
antecipa o vencimento.

**Onde ver:** Loja (card “OVERSELLING”), Inspetor → `inventory_reservations`, `inventory.version`.
**Teste automatizado:** `ConcurrencyTest` — 8 compras simultâneas por estratégia, exatamente 1 venda; `NAIVE` gera 2 reservas.
**Script:** `.\scripts\demo-race-condition.ps1`.
