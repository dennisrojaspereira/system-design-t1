# ADR 0001 · Monólito modular com PSP externo separado

**Status:** aceita · **Data:** 2026-12-16

## Contexto
O fluxo de compra toca pedido, estoque, pagamento, carteira e ledger. Em serviços separados cada passo vira uma
chamada de rede e um ponto de inconsistência; a aula precisa mostrar esses problemas de forma controlada.

## Decisão
Um backend Spring Boot com módulos por pacote e tabelas próprias; comunicação entre módulos por serviços públicos e
eventos de domínio (outbox + Kafka). O PSP é um processo separado com banco próprio (fronteira externa real).

## Consequências
+ Transação local cobre pedido, reserva, intent e outbox. + Deploy e operação simples para o laboratório.
− Escala única para todos os módulos. Critérios de extração em `docs/01-arquitetura.md`.
