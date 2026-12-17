# ADR 0004 · Ledger de partidas dobradas, imutável, em centavos

**Status:** aceita

## Decisão
Valores em `bigint` centavos. Cada transação tem débitos = créditos (trigger diferido no COMMIT). Lançamentos são
imutáveis (triggers bloqueiam UPDATE/DELETE); correções e estornos são lançamentos compensatórios. Saldos são
projeções atualizadas na mesma transação e conferidas contra a soma dos lançamentos.

## Consequências
Auditoria completa e impossibilidade de “criar” dinheiro. Reset do laboratório usa TRUNCATE (não dispara triggers de linha).
