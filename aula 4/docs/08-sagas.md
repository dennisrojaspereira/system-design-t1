# 08 · Sagas: orquestração e coreografia (LAB 09 e LAB 10)

Cada compra escolhe **um** modelo (`sagaMode` no corpo do checkout ou o seletor da Loja); o modelo fica gravado em
`orders.saga_mode` e `saga_instances.mode`. Nunca os dois para o mesmo pedido.

## Orquestrada

```mermaid
sequenceDiagram
  autonumber
  participant O as Orquestrador (checkout)
  participant DB as saga_instances / saga_steps
  participant I as Inventory
  participant P as Payments
  participant PSP
  O->>DB: CREATE_ORDER DONE
  O->>I: reservar
  I-->>O: ok
  O->>DB: RESERVE_STOCK DONE
  Note over O: queda simulada (saga.crash_after_reserve)<br/>saga fica RUNNING em RESERVE_STOCK
  O->>DB: recover(): lê sagas RUNNING e continua do passo salvo
  O->>P: cobrar
  P->>PSP: charge (pi_<intent>)
  alt aprovado
    O->>DB: CONFIRM_ORDER DONE → COMPLETED
  else recusado
    O->>I: compensar: liberar estoque
    O->>DB: CANCEL_ORDER → COMPENSATED
  end
```

A recuperação roda: pelo botão **Retomar sagas**, 3 s depois de cada start da aplicação e a cada 10 s para sagas paradas
há mais de 45 s.

## Coreografada

```mermaid
sequenceDiagram
  autonumber
  participant C as Checkout
  participant K as Kafka
  participant I as inventory-service
  participant P as payments-service
  participant O as orders-service
  C->>K: OrderCreated
  K->>I: OrderCreated
  I->>K: StockReserved (ou OrderCancelled SEM_ESTOQUE)
  K->>P: StockReserved
  P->>K: PaymentConfirmed (ou PaymentFailed)
  K->>O: PaymentConfirmed
  O->>O: pedido CONFIRMED
  Note over I,O: compensação: PaymentFailed → orders cancela → OrderCancelled → inventory libera
```

## Comparação

| | Orquestrada | Coreografada |
|---|---|---|
| Quem decide o próximo passo | o orquestrador | cada serviço reage a eventos |
| Onde está o estado | `saga_instances` (uma linha) | espalhado; reconstruído por correlationId/tracing |
| Queda no meio | `recover()` continua do passo salvo | o evento espera no Kafka/outbox |
| Compensação | explícita, ordem reversa | cada serviço escuta eventos de falha |
| Acoplamento | orquestrador conhece todos | baixo entre serviços, alto no contrato dos eventos |
| Resposta ao cliente | síncrona (já sabe o resultado) | `CREATED`; o cliente consulta depois |
| Quando usar | fluxo financeiro com muitos passos | poucos passos, times independentes |

**Testes:** `CheckoutFlowIntegrationTest.orchestratedSagaResumesAfterCrash`, `choreographedSagaCompletesThroughEvents`,
`declinedPaymentCompensatesTheSaga`. **Script:** `.\scripts\demo-saga.ps1`.
