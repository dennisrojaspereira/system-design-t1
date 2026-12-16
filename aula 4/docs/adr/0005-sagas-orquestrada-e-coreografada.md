# ADR 0005 · Suportar as duas formas de saga, uma por pedido

**Status:** aceita (decisão didática)

## Decisão
O modo é escolhido por pedido (`orders.saga_mode`) e nunca misturado. Orquestrada: estado em `saga_instances`,
recuperação após queda. Coreografada: serviços reagem a eventos; o mesmo modelo de dados registra os passos para
comparação. O módulo de pagamentos emite `PaymentSignals` e não conhece a saga.

## Consequências
Permite comparar lado a lado. Em um produto real escolheríamos uma (orquestrada, para o fluxo financeiro).
