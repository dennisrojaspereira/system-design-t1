# 04 · Pagamentos, timeout e idempotência (LAB 03 e LAB 04)

## O problema

Timeout **não** significa “não cobrou”. Significa “não sei”. O PSP pode ter cobrado e a resposta se perdido.

```mermaid
sequenceDiagram
  autonumber
  participant P as Payments
  participant PSP as fake-psp
  P->>PSP: POST /v1/charges (Idempotency-Key = ?)
  PSP->>PSP: cobra R$ 100 (ch_1)
  Note over P,PSP: resposta demora mais que psp.timeout_ms (2 s)
  P-->>P: timeout → intent UNKNOWN (pedido PAYMENT_PENDING)
  Note over P: Lia clica "Pagar novamente"
  alt sem idempotência (chave aleatória rnd_…)
    P->>PSP: POST /v1/charges  Idempotency-Key: rnd_B
    PSP->>PSP: cobra DE NOVO (ch_2)  ✖ cobrança duplicada
  else com idempotência (chave fixa pi_<intent>)
    P->>PSP: POST /v1/charges  Idempotency-Key: pi_<intent>
    PSP-->>P: 200 ch_1 (Idempotent-Replayed) ✔ mesma cobrança
  end
```

## As peças da solução

| Peça | Onde | Detalhe |
|---|---|---|
| Idempotency-Key da API | `IdempotencyService` | `POST /api/checkout`, `/pay`, `/refund` exigem a chave; `(scope, key)` é PK |
| Fingerprint do corpo | `request_fingerprint` | mesma chave com corpo diferente → **422** |
| Resultado persistido | `response_status`, `response_body` | repetição devolve a mesma resposta com `Idempotent-Replayed: true` |
| Requisições concorrentes | status `IN_PROGRESS` | segunda chamada com a mesma chave → **409** (ou assume se travada há mais de 30 s) |
| Resultado desconhecido | status `RETRYABLE` | timeout libera a chave para nova tentativa que **retoma** o mesmo pedido |
| Intenção de pagamento | `payment_intents` (1 por pedido) | as tentativas mudam, a intenção não |
| Tentativas | `payment_attempts` | numeradas; todas com a mesma `psp_idempotency_key` |
| Chave no PSP | `pi_<intentId>` | estável entre tentativas, reinícios e réplicas |
| Reinício da aplicação | tudo no banco | a chave e a intent sobrevivem; o retry depois do restart reaproveita a cobrança |

O pagamento é feito **fora** da transação do banco: prepara (intent, bloqueio, tentativa) em uma transação, chama o PSP,
grava o resultado em outra. Segurar uma transação aberta durante uma chamada de rede de 2 s seguraria locks e conexões.

## Estados do intent

```mermaid
stateDiagram-v2
  [*] --> REQUIRES_PAYMENT
  REQUIRES_PAYMENT --> PROCESSING: chamada ao PSP
  PROCESSING --> SUCCEEDED: aprovado / webhook
  PROCESSING --> UNKNOWN: timeout
  UNKNOWN --> SUCCEEDED: retry com a mesma chave / webhook / reconciliação
  PROCESSING --> FAILED: recusado
  PROCESSING --> REQUIRES_PAYMENT: PSP indisponível (nada cobrado)
  SUCCEEDED --> REFUND_PENDING
  REFUND_PENDING --> REFUNDED
```

Os estados têm **rank**: uma transição só avança (`PaymentStatus.rank`). Um evento antigo não faz o pagamento regredir.

## Modos do fake-psp (`/admin/settings`, painel de falhas)

| `chargeMode` | Comportamento |
|---|---|
| `APPROVE` | aprova |
| `DROP` | **cobra** e segura a resposta por 20 s (o cliente sofre timeout) |
| `DELAY` | cobra e responde depois de `delayMs` |
| `DECLINE` | recusa (402) |
| `UNAVAILABLE` | 503 sem cobrar |

`chargeModeOnce = true` aplica o modo só na próxima chamada.

**Testes:** `IdempotencyTest` (mesma chave, corpo diferente, 6 requisições concorrentes, timeout + retry, modo vulnerável).
**Script:** `.\scripts\demo-timeout.ps1`.
