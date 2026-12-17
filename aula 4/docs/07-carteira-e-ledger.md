# 07 · Carteira digital e ledger (LAB 08)

## Partidas dobradas

Cada movimento é uma `ledger_transaction` com duas ou mais `ledger_entries`; a soma dos débitos é igual à soma dos
créditos. O saldo de uma conta é a soma dos seus lançamentos; `accounts.balance_cents` e `wallets.balance_cents` são
**projeções** atualizadas na mesma transação (o painel financeiro confere projeção × lançamentos).

| Conta | Tipo | Significado |
|---|---|---|
| `cash:psp-custody` | ASSET | dinheiro custodiado no PSP |
| `wallet:lia`, `wallet:rafa` | LIABILITY | o que a TechShop deve a cada cliente (saldo da carteira) |
| `merchant:techshop` | LIABILITY | valor a repassar ao lojista |

| Movimento | Débito | Crédito | Chave de idempotência |
|---|---|---|---|
| Saldo inicial | `cash:psp-custody` 500 | `wallet:lia` 500 | `funding:lia` |
| Compra | `wallet:lia` 100 | `merchant:techshop` 100 | `charge:<chargeId>` |
| Estorno | `merchant:techshop` 100 | `wallet:lia` 100 | `refund:<refundId>` |

**Estorno não apaga nada:** é um lançamento compensatório. `UPDATE`/`DELETE` em `ledger_*` é bloqueado por trigger;
um lançamento desbalanceado falha no `COMMIT` (trigger diferido).

## Gasto concorrente

O bloqueio (hold) acontece antes de chamar o PSP, com um UPDATE condicional:

```sql
UPDATE wallets SET held_cents = held_cents + 10000
WHERE customer_id = 'rafa' AND balance_cents - held_cents >= 10000;   -- 0 linhas = saldo insuficiente
```

Na compra confirmada o ledger debita e **captura** o hold; na falha o hold é **liberado**. O botão de teste
`POST /api/lab/wallet-burst` (7 compras simultâneas do Rafa, R$ 100 cada, saldo R$ 500) termina com 5 confirmadas e 2
`SALDO_INSUFICIENTE`, nunca saldo negativo.

## Idempotência financeira

No modo corrigido a chave do lançamento é a do **negócio** (`charge:<id>`): o mesmo pagamento vindo do retry, do webhook e
da reconciliação gera um único lançamento. No modo vulnerável a chave é `event:<eventId>`; dois eventos diferentes para a
mesma cobrança debitam duas vezes (LAB 05 bug).

**Testes:** `ConcurrencyTest.walletNeverSpendsMoreThanBalance`, `IdempotencyTest.refundWithSameKeyRefundsOnce`.
