# 05 · Webhooks (LAB 05)

O PSP avisa o resultado por `POST /webhooks/psp` com o header `PSP-Signature: t=<epoch>,v1=<hex>` onde
`v1 = HMAC-SHA256(segredo, t + "." + corpo)`.

## Validação, na ordem

1. **Assinatura** em tempo constante (`MessageDigest.isEqual`). Corpo alterado ou segredo errado → `401 INVALID_SIGNATURE`.
2. **Janela de 5 minutos** para `t` → `401 EXPIRED_SIGNATURE` (protege contra replay de um webhook capturado).
3. **Referência** (`data.reference` = intent) conhecida → senão `422 UNKNOWN_REFERENCE`.
4. **Valor e moeda** iguais aos do intent → senão `422 AMOUNT_MISMATCH`.
5. **Deduplicação persistente**: `INSERT INTO webhook_events(event_id …) ON CONFLICT DO NOTHING`. Já existia → `200 DUPLICATE`
   (responder 2xx é importante: senão o PSP reenvia para sempre).
6. **Máquina de estados**: um `charge.processing` que chega depois de `charge.succeeded` é registrado como
   `IGNORED_REGRESSION`, sem efeito.

Todo recebimento (aceito, duplicado ou rejeitado) fica em `webhook_receipts` para auditoria.

## Cenários

| Botão / modo | O que acontece | Esperado (modo corrigido) |
|---|---|---|
| `webhookMode = DUPLICATE` | o mesmo evento chega duas vezes | um `RECEIVED`, um `DUPLICATE`; Lia debitada uma vez |
| `webhookMode = OUT_OF_ORDER` | `succeeded` chega antes de `processing` | estado fica `SUCCEEDED` |
| `webhookMode = DROP` | o webhook nunca chega | reconciliação resolve |
| Eventos & Kafka → **reenviar** | mesmo `eventId` de novo | `DUPLICATE` |
| **assinatura ✗** | corpo adulterado, assinatura antiga | `401` |
| **valor ✗** | valor alterado e reassinado | `422 AMOUNT_MISMATCH` |
| **todos ↺** | todos os eventos do pagamento em ordem inversa | sem regressão |

No modo vulnerável (`idempotency.enabled = false`, cenário `lab05-bug`) não há deduplicação nem trava na confirmação:
os dois webhooks iguais são processados ao mesmo tempo, cada um publica um `PaymentConfirmed` com `eventId` diferente e o ledger (chave `event:<eventId>`) debita Lia duas vezes.

**Testes:** `IdempotencyTest.webhookIsAppliedOnceEvenWhenDeliveredTwice`, `webhookWithBadSignatureOrAmountIsRejected`.
