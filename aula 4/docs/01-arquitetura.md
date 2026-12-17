# 01 · Arquitetura

A TechShop vende um **Fone Bluetooth** (SKU `HEADPHONE-001`, R$ 100,00, **1 unidade**). Lia e Rafa têm R$ 500,00 cada
na carteira TechShop Pay. Lia sofre timeout e tenta de novo; Rafa compra ao mesmo tempo. Tudo o que o laboratório
mostra nasce dessa história.

## Visão geral

```
 navegador ──► frontend (nginx :8094) ──► backend :8084 (monólito modular, Spring Boot 3.5 / Java 21)
                                             │   ├─ PostgreSQL techshop :5442 (estado, outbox, ledger, sagas)
                                             │   ├─ Kafka KRaft :9192 (7 tópicos + DLT, 6 consumer groups)
                                             │   ├─ HTTP ─► ACL ─► fake-psp :8085: PayFlow /v1 e NovaPay /novapay/v2 (PostgreSQL próprio) ─► webhooks assinados
                                             │   └─ HTTP ─► Flagsmith :8096 (flag psp_provider: % de clientes no NovaPay)
                                             └─ /actuator/prometheus ─► Prometheus :9194 ─► Grafana :3004
                                                OTLP ─► Jaeger :16694
```

## C1 · Contexto

```mermaid
C4Context
  title C1 · TechShop Checkout
  Person(cliente, "Cliente", "Lia, Rafa, apps 1.4 e 2.1")
  Person(prof, "Professor", "Conduz o laboratório e injeta falhas")
  System(techshop, "TechShop Checkout", "Pedidos, estoque, pagamentos, carteira, ledger")
  System_Ext(psp, "PSPs", "PayFlow e NovaPay, contratos diferentes (aqui: fake-psp)")
  System_Ext(fs, "Flagsmith", "Feature flags: qual PSP atende cada cliente")
  Rel(cliente, techshop, "Compra, paga, pede estorno", "HTTPS")
  Rel(prof, techshop, "Interface do laboratório", "HTTPS")
  Rel(techshop, psp, "Cobra e estorna com Idempotency-Key", "HTTPS")
  Rel(psp, techshop, "Webhook assinado (HMAC)", "HTTPS")
  Rel(techshop, fs, "Avalia psp_provider por cliente", "HTTPS")
```

## C2 · Containers

```mermaid
C4Container
  title C2 · Containers do laboratório
  Person(cliente, "Cliente / professor")
  Container(ui, "Lab UI", "React + Vite + Tailwind, nginx", "Loja, arquitetura ao vivo, timeline, falhas, financeiro")
  Container(api, "Backend", "Spring Boot 3.5, Java 21", "Monólito modular")
  ContainerDb(db, "PostgreSQL techshop", "PostgreSQL 17", "Estado + outbox + ledger + sagas")
  ContainerQueue(kafka, "Kafka", "Apache Kafka 3.9 KRaft", "Eventos de domínio")
  Container_Ext(psp, "fake-psp", "Spring Boot", "Simula os PSPs PayFlow (/v1) e NovaPay (/novapay/v2) com falhas")
  Container_Ext(fs, "Flagsmith", "Flagsmith 2.170 + PostgreSQL", "Rollout do NovaPay por porcentagem")
  ContainerDb_Ext(pspdb, "PostgreSQL psp", "PostgreSQL 17", "Cobranças do PSP")
  Container(obs, "Observabilidade", "Prometheus, Grafana, Jaeger")
  Rel(cliente, ui, "Usa")
  Rel(ui, api, "REST + SSE", "/api")
  Rel(api, db, "JDBC/JPA")
  Rel(api, kafka, "Outbox worker publica / consumidores")
  Rel(api, psp, "Cobrança/estorno")
  Rel(psp, api, "Webhook")
  Rel(psp, pspdb, "JDBC")
  Rel(api, fs, "Flag psp_provider")
  Rel(obs, api, "scrape / OTLP")
```

## C3 · Componentes do backend (módulos)

```mermaid
flowchart LR
  subgraph backend[Backend · monólito modular]
    checkout[checkout<br/>API, idempotência, versões v1/v2]
    orders[orders<br/>máquina de estados do pedido]
    saga[saga<br/>orquestrador + roteamento]
    inventory[inventory<br/>reserva NAIVE/ATOMIC/OPTIMISTIC/PESSIMISTIC, TTL]
    payments[payments<br/>intent, tentativas, webhook, estorno]
    acl[payments/acl<br/>PayFlow e NovaPay atrás de uma porta, roteador Flagsmith]
    wallet[wallet<br/>bloqueio condicional]
    ledger[ledger<br/>partidas dobradas imutáveis]
    events[events<br/>outbox, worker, consumidores, DLT]
    recon[reconciliation<br/>PSP × ledger]
    notif[notifications]
    flags[flags + mobile<br/>rollout, kill switch, contratos]
    lab[lab<br/>timeline SSE, cenários, falhas]
  end
  checkout --> saga --> inventory
  saga --> payments --> wallet
  payments -. PaymentSignals .-> saga
  payments --> acl
  recon --> acl
  payments --> events
  events --> ledger --> wallet
  events --> notif
  recon --> payments
  checkout --> flags
```

Regras de fronteira: cada módulo é um pacote Java com seu próprio conjunto de tabelas; um módulo chama outro só pela
classe de serviço pública (`InventoryService`, `PaymentsService`, `LedgerService`...). O módulo `payments` não conhece a
saga: ele publica `PaymentSignals` (eventos de aplicação do Spring) e o `SagaRouter` decide o próximo passo.

## C4 · Código (exemplo: pagamento)

```mermaid
classDiagram
  class PaymentsService { +pay(orderId) PayResult; +confirmCharge(); +requestRefund() }
  class PspClient { +charge(key, body); +refund(key, chargeId, amount); +chargesByReference(ref) }
  class WebhookService { +handle(body, signature) Result }
  class IntentRepository
  class WalletService { +placeHold(); +captureHold(); +releaseHold() }
  class DomainEvents { +publish(type, orderId, data) }
  PaymentsService --> PspClient
  PaymentsService --> IntentRepository
  PaymentsService --> WalletService
  PaymentsService --> DomainEvents
  WebhookService --> PaymentsService
```

## Por que monólito modular (e quando extrair)

Uma única transação local cobre pedido + reserva + intent + outbox, o que elimina boa parte dos problemas de
consistência antes mesmo de discutir sagas. Os módulos já estão isolados como se fossem serviços (tabelas próprias,
eventos com `eventId`, consumidores idempotentes), então a extração é mecânica quando um critério abaixo aparecer:

| Critério | Exemplo neste domínio | Primeiro candidato |
|---|---|---|
| Escala muito diferente | analytics lendo todos os eventos | `analytics-service` (já é um consumer group) |
| Requisito regulatório / isolamento | dados de cartão, PCI, auditoria do ledger | `ledger` + `wallet` |
| Ritmo de deploy de outro time | time de pagamentos com release própria | `payments` |
| Falha que não pode derrubar o resto | reconciliação pesada à noite | `reconciliation` |
| Dependência externa lenta | PSP com timeouts | `payments` (bulkhead) |

O fake-psp já nasce separado porque representa uma **fronteira externa**: banco próprio, API própria, nenhum acesso às
tabelas da TechShop.

## Requisitos não funcionais que o laboratório exercita

| NFR | Onde aparece |
|---|---|
| Nenhuma venda além do estoque | LAB 02, `CHECK (available >= 0)`, UPDATE condicional |
| Nenhuma cobrança duplicada | LAB 03/04, `Idempotency-Key` fixa por intent, reconciliação |
| Nenhum dinheiro criado ou perdido | LAB 08, ledger balanceado por trigger diferido |
| Nenhum evento perdido | LAB 06, transactional outbox |
| Efeito único com entrega at-least-once | LAB 07, `processed_events` |
| Recuperação após queda | LAB 09, saga persistida |
| Rastreabilidade | correlationId em logs, timeline e traces |
| Evolução sem quebrar apps antigos | Mobile & Flags, contrato tolerante |
