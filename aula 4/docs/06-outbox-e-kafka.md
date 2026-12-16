# 06 · Transactional Outbox e Kafka (LAB 06 e LAB 07)

## Dual write: o bug

```java
tx.commit();          // pedido CONFIRMED gravado
kafka.send(evento);   // ← o processo cai aqui: o evento nunca existe
```

Com `events.mode = DUAL_WRITE` e **Queda após o commit** ligada, o pedido fica confirmado, o PSP cobrou, mas o ledger
nunca recebe `PaymentConfirmed`: o painel financeiro mostra a divergência e o bloqueio da carteira fica preso.

## Outbox: a correção

```mermaid
sequenceDiagram
  participant S as Serviço
  participant DB as PostgreSQL
  participant W as OutboxWorker (500 ms)
  participant K as Kafka
  participant C as Consumidor
  S->>DB: BEGIN; UPDATE estado; INSERT outbox_events; COMMIT
  loop a cada 500 ms
    W->>DB: SELECT … FOR UPDATE SKIP LOCKED (PENDING, next_attempt_at <= now)
    W->>K: send(topic, key=orderId, envelope) acks=all, idempotência do produtor
    alt ok
      W->>DB: status PUBLISHED, partição, offset
    else falha
      W->>DB: attempts+1, next_attempt_at = now + min(30 s, 0,5 s · 2^n)
    end
  end
  K-->>C: entrega at-least-once
  C->>DB: BEGIN; INSERT processed_events (group, eventId) ON CONFLICT DO NOTHING; efeito; COMMIT
```

* **Worker parado** (botão *Interromper worker*): os eventos acumulam em `outbox_events`; ao reiniciar, tudo é publicado.
* **Kafka falhando** (`outbox.fail_publish`): retries com backoff exponencial visíveis na tabela.
* **Ordem por pedido**: um evento travado bloqueia os seguintes do mesmo `message_key`.
* **Reprocessar evento**: volta um evento para `PENDING`; o mesmo `eventId` é descartado pelos consumidores.
* **Reset do laboratório**: eventos produzidos antes do reset são descartados pelos consumidores (eles se referem a dados apagados).

## Kafka

| Tópico (3 partições cada, + `.DLT`) | Produzido por | Consumido por |
|---|---|---|
| `techshop.order-created` | checkout | inventory (coreografia), analytics |
| `techshop.stock-reserved` | orquestrador ou inventory-service | payments (coreografia), analytics |
| `techshop.payment-confirmed` | payments | orders, ledger, notifications, analytics |
| `techshop.payment-failed` | payments | orders, analytics |
| `techshop.order-cancelled` | orders | inventory, notifications, analytics |
| `techshop.refund-requested` | payments | analytics |
| `techshop.refund-confirmed` | payments | orders, ledger, notifications, analytics |

| Consumer group | Papel |
|---|---|
| `inventory-service`, `payments-service`, `orders-service` | passos da saga coreografada (no modo orquestrado, ignoram: `SKIPPED`) |
| `ledger-service` | lançamentos financeiros (idempotência por chave de negócio + `processed_events`) |
| `notifications-service` | avisos ao cliente |
| `analytics-service` | 3 consumidores em paralelo, **sem** dedup: contadores reconstruíveis do zero (“reprocessar desde o offset 0”) |

* **Chave = orderId** → mesma partição → ordem garantida *por pedido*. Entre tópicos diferentes não há ordem (um
  `RefundConfirmed` pode ser consumido antes do `PaymentConfirmed`).
* **Lag**: *Pausar analytics* ou atraso por mensagem; o lag aparece na aba Eventos e no Grafana.
* **DLT**: falha 3 vezes (`DefaultErrorHandler`, 500 ms × 2) → `<tópico>.DLT` com o header `x-root-cause`.
  *Publicar evento inválido* (valor negativo) ou *Consumidor do ledger falhando* geram mensagens na DLT; depois de
  corrigir, **reprocessar** reenvia ao tópico original.

**Testes:** `CheckoutFlowIntegrationTest` (outbox → Kafka → ledger, dedup ao republicar, dual write × outbox).
