# 09 · Reconciliação (LAB 11)

A reconciliação compara o que o **PSP diz que aconteceu** com o que o **ledger registrou**, por intent (`reference`).
Roda a cada 5 s (`reconciliation.auto`) para intents mais velhos que `reconciliation.min_age_seconds`, ou pelo botão.

## A história completa (cenário `lab11`)

```mermaid
sequenceDiagram
  autonumber
  actor Lia
  actor Rafa
  participant T as TechShop
  participant PSP
  participant R as Reconciliação
  Lia->>T: Comprar
  T->>PSP: charge pi_A
  PSP->>PSP: cobra R$ 100 da Lia
  PSP--xT: resposta perdida (timeout) · webhook descartado
  Note over T: intent UNKNOWN, pedido PAYMENT_PENDING
  Note over T: reserva expira (TTL 10 s) → estoque volta, pedido da Lia CANCELLED
  Rafa->>T: Comprar
  T->>PSP: charge pi_B → aprovado
  Note over T: Rafa CONFIRMED (ficou com o fone)
  R->>PSP: GET /v1/charges?reference=A
  PSP-->>R: ch_A APPROVED
  R->>T: pedido cancelado mas cobrado → estornar (rf_<ch_A>)
  T->>PSP: refund rf_ch_A
  PSP--xT: estorno executado, resposta perdida (timeout) → refund PENDING
  R->>PSP: próxima execução: refund rf_ch_A (MESMA chave)
  PSP-->>R: 200 (replayed) → refund SUCCEEDED
  T->>T: ledger: lançamento compensatório · Lia volta a R$ 500
```

| Passo | Onde ver |
|---|---|
| 1-2 timeout | Loja: “Tempo esgotado…”, timeline `TIMEOUT` |
| 3 expiração | timeline `RESERVATION_EXPIRED`, contador “reserva expira em” |
| 4-5 Rafa compra | Loja |
| 6 PSP tinha cobrado | Financeiro → Cobranças do PSP; divergência PSP R$ 100 × ledger R$ 0 |
| 7 reconciliação | Financeiro → Reconciliação: `CHARGE_FOUND` |
| 8 estorno com timeout | Estornos: `PENDING`, `last_error TIMEOUT` |
| 9 nova tentativa | mesma `psp_idempotency_key`, PSP devolve a mesma resposta |
| 10 consistência | Lia R$ 500, Rafa R$ 400, lojista R$ 100, divergências 0 |

## Regras

* Intent aberto e PSP aprovado → confirma o pagamento (ou estorna, se o pedido já foi cancelado/expirou).
* Intent aberto e PSP sem cobrança → `REQUIRES_PAYMENT` (o cliente pode pagar de novo com segurança).
* Mais de uma cobrança aprovada para o mesmo intent → `DUPLICATE_CHARGE`: registra a extra e estorna.
* Estornos `PENDING` há mais de 3 s → reenvia com a mesma chave.

**TTL:** 10 minutos em produção; 10 s na demonstração (`reservation.ttl_seconds`, select do painel de falhas).
**Testes:** `CheckoutFlowIntegrationTest.lostPaymentAfterExpiredReservationIsRefunded`, `reconciliationRefundsDuplicateCharge`,
`IdempotencyTest.refundTimeoutIsRetriedWithSameKeyByReconciliation`. **Script:** `.\scripts\demo-reconciliation.ps1`.
