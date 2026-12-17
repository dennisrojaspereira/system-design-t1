# 13 · Camada anticorrupção (ACL) com dois PSPs e rollout pelo Flagsmith

A TechShop decidiu testar um segundo PSP, o **NovaPay**, sem desligar o **PayFlow** (o PSP original da aula).
O contrato do NovaPay é diferente em quase tudo. Para que nada disso vaze para o domínio de pagamentos, o sistema ganha
uma **camada anticorrupção** (ACL, *anti-corruption layer*). O **Flagsmith** (self-hosted no Compose) decide, por
porcentagem, qual PSP atende cada cliente.

## O problema: dois contratos para a mesma coisa

| Aspecto | PayFlow (`/v1`) | NovaPay (`/novapay/v2`) | Domínio TechShop |
|---|---|---|---|
| Dinheiro | `amountCents: 10000` | `amount: {"value": "100.00", "currency": "BRL"}` | `long amountCents` (BigDecimal exato) |
| Idempotência | `Idempotency-Key` | `X-Request-Id` | `pi_<intent>`, por provedor |
| Aprovado | HTTP 200, `status APPROVED` | HTTP 201, `state AUTHORIZED` | `APPROVED` |
| Recusado | HTTP **402**, `DECLINED` | HTTP **200**, `state REFUSED` | `DECLINED` (resultado, não exceção) |
| Indisponível | HTTP 503 | HTTP **429** + `Retry-After` | `PspExceptions.Unavailable` |
| Chave reusada com outro corpo | HTTP 422 | HTTP 409 `REQUEST_ID_CONFLICT` | `PspExceptions.Rejected` |
| Listagem | `[ ... ]` | `{"data": [...], "has_more": false}` | `List<GatewayCharge>` |
| Estorno | `POST /v1/refunds {chargeId}` | `POST /payments/{id}/refunds` | `refund(provider, chave, cobrança)` |
| Webhook | `PSP-Signature: t=..,v1=hex(HMAC(t.body))` · `{id, type, data}` | `X-NovaPay-Signature: sha256=base64(HMAC(ts:body))` + `X-NovaPay-Timestamp` (ms) · `{event_id, topic, resource}` | `InboundWebhook` |
| Eventos | `charge.succeeded`, `refund.succeeded` | `payment.authorized`, `refund.completed` | `PAYMENT_SUCCEEDED`, `REFUND_SUCCEEDED` |

Duas armadilhas que a ACL precisa tratar explicitamente:

* **Recusa com HTTP 200.** Um cliente que olha só o status HTTP trataria a recusa do NovaPay como sucesso e entregaria o fone sem receber.
* **Dinheiro em string decimal.** `"100.001"` não é "quase R$ 100": a ACL usa `BigDecimal.movePointRight(2).longValueExact()` e rejeita o valor.

## A estrutura

```mermaid
flowchart LR
    subgraph Domínio["Domínio de pagamentos (não conhece PSPs)"]
        PS[PaymentsService]
        WS[WebhookService]
        RS[ReconciliationService]
    end
    subgraph ACL["payments/acl · camada anticorrupção"]
        GW[PaymentGateway<br/>fachada]
        RT[PspRouter]
        PA[PayFlowAdapter]
        NA[NovaPayAdapter]
        M[(GatewayCharge · GatewayRefund<br/>ChargeRequest · InboundWebhook)]
    end
    FS[Flagsmith<br/>psp_provider]
    PF[PayFlow /v1]
    NP[NovaPay /novapay/v2]
    PS --> RT --> FS
    PS --> GW
    WS --> GW
    RS --> GW
    GW --> PA --> PF
    GW --> NA --> NP
    PF -. webhook /webhooks/psp .-> WS
    NP -. webhook /webhooks/novapay .-> WS
```

* `PspAdapter` é a **porta**: `charge`, `refund`, `chargesByReference`, `allCharges`, `allRefunds`, `verifyWebhook`, na linguagem do domínio.
* `PayFlowAdapter` e `NovaPayAdapter` fazem toda a tradução: requisição, resposta, códigos HTTP, erros de rede e webhook (assinatura e envelope).
* `PaymentGateway` é a fachada: cobranças e estornos vão ao provedor do intent. Consultas (reconciliação, painel financeiro) somam **todos** os provedores.
* `PspRouter` pergunta ao Flagsmith qual provedor usar e garante que o checkout nunca pare por causa dele.
* O `WebhookService` recebe um `InboundWebhook` já verificado e traduzido. Deduplicação, valor e moeda e máquina de estados são o mesmo código para os dois PSPs.

## Quem decide o PSP: Flagsmith

A flag `psp_provider` é **multivariada**: o valor de controle é `payflow` e a variante `novapay` recebe a porcentagem
configurada. O backend avalia a flag por identidade (`GET /api/v1/identities/?identifier=lia`).

* O Flagsmith decide pela hash do cliente. **O mesmo cliente sempre cai no mesmo lado**, e quem estava nos 20% continua dentro com 50%.
  Quem cai em cada lado depende da instalação (a chave do ambiente entra na hash): o painel mostra para onde Lia e Rafa iriam agora.
* **Flag desligada** = *kill switch*: todos no provedor padrão (`psp.default_provider`, PayFlow).
* **Flagsmith fora do ar ou lento** (timeout de 1,5 s) = *fallback* para o provedor padrão. O checkout continua; a linha do tempo mostra o aviso.
* Na primeira subida, o backend cria sozinho usuário, organização, projeto, ambiente e flag (rollout 0%) e repete a cada 5 s até o
  Flagsmith responder. Se o Flagsmith for recriado, a chave antiga passa a dar 4xx e o bootstrap é refeito.

Interface do Flagsmith: http://localhost:8096 (`professor@techshop.local` / `Aula04-Lab!2026`, só para o laboratório local).
O mesmo controle está no painel **ACL · PSPs** do laboratório.

## O ponto principal: o retry não pode trocar de PSP

A `Idempotency-Key` só protege **dentro de um PSP**. Para o NovaPay, a chave `pi_<intent>` que o PayFlow já viu é nova.

```mermaid
sequenceDiagram
    participant L as Lia
    participant P as Payments
    participant F as Flagsmith
    participant PF as PayFlow
    participant NP as NovaPay
    L->>P: Comprar
    P->>F: psp_provider(lia)?
    F-->>P: payflow (rollout 0%)
    P->>PF: cobrança, chave pi_123
    PF--xP: cobrou, mas a resposta se perdeu (timeout)
    Note over F: professor muda o rollout para 100%
    L->>P: Pagar novamente
    alt vulnerável: avalia a flag de novo
        P->>F: psp_provider(lia)?
        F-->>P: novapay
        P->>NP: cobrança, chave pi_123
        NP-->>P: AUTHORIZED (cobrança NOVA)
        Note over PF,NP: Lia cobrada duas vezes, em PSPs diferentes
    else corrigido: provedor gravado no intent
        P->>PF: mesma chave pi_123
        PF-->>P: replay da cobrança existente
    end
```

Correção: o provedor é decidido **uma vez**, na primeira tentativa, e gravado em `payment_intents.psp_provider`. Retries,
consultas e estornos usam esse provedor (`routing_source = sticky`). Mudar o rollout afeta apenas pagamentos novos.
É a mesma regra de "transações em andamento terminam na versão em que começaram" da flag `checkout_v2` (docs/11).

Se ainda assim houver cobrança em dois PSPs (modo vulnerável), a reconciliação compara o intent com as cobranças de
**todos** os provedores, encontra a duplicada e estorna **no PSP que a fez** (`refunds.psp_provider`).

## Modelo de dados

| Tabela | Coluna nova | Para quê |
|---|---|---|
| `payment_intents` | `psp_provider` | provedor fixado na primeira tentativa |
| `payment_attempts` | `psp_provider`, `routing_source` | onde cada tentativa foi e quem decidiu: `flagsmith`, `sticky`, `flag-off`, `fallback`, `default` |
| `refunds` | `psp_provider` | o estorno vai ao PSP que cobrou |
| fake-psp `charges`, `refunds`, `webhook_events` | `provider` | um processo, dois provedores; `UNIQUE (provider, idempotency_key)` |

## LAB 12 · passo a passo

| Cenário | O que fazer | Resultado esperado |
|---|---|---|
| `lab12-rollout` | Preparar (50%). Ver para onde Lia e Rafa iriam; comprar carregadores com os dois; mover 0% → 100%; desligar a flag; ligar "Simular Flagsmith fora do ar" | Cobranças nos dois PSPs no Financeiro; cada cliente sempre no mesmo lado; kill switch e queda mandam tudo para o PayFlow |
| `lab12-bug` | Lia **Comprar** (timeout no PayFlow, webhook perdido) → painel ACL **100%** → **Pagar novamente** | Tentativa 2 no NovaPay com a mesma chave; Financeiro: R$ 200 nos PSPs × R$ 100 no ledger; **Rodar reconciliação** → estorno no PayFlow, divergência 0 |
| `lab12-fix` | Mesmos passos | "Provedor mantido: PayFlow"; uma cobrança; Rafa, comprando depois, já vai ao NovaPay |

Pela API:

```powershell
curl.exe -X PUT localhost:8084/api/lab/psp-routing -H "Content-Type: application/json" -d '{\"percent\": 50}'
curl.exe localhost:8084/api/lab/psp-routing
```

## Observabilidade

* `techshop_psp_routing_total{provider, source}`: pagamentos roteados por PSP e por decisor.
* `techshop_psp_calls_total{provider, result}`: aprovado, recusado, timeout e indisponível por PSP.
* Grafana, linha **ACL e PSPs (Flagsmith)** do dashboard TechShop.
* Linha do tempo: `PSP_ROUTED`, `PSP_SWITCHED` (vermelho: retry em outro PSP), `FLAG_CHANGED`.

## Testes

* `NovaPayTranslationTest` (unidade): centavos exatos, rejeição de 3 casas decimais, mapeamento de estados, assinatura
  NovaPay válida, adulterada, expirada e no formato do outro provedor.
* `PspAclIntegrationTest` (PostgreSQL + Kafka reais e um stub com os dois contratos): fluxo completo no NovaPay com estorno;
  recusa com HTTP 200; 429 tratado como indisponível; retry fixado no intent; retry em outro PSP com cobrança dupla e estorno
  pela reconciliação; webhook NovaPay assinado, adulterado, com valor errado e duplicado.

## Perguntas para a turma

1. O que mais, além do provedor, precisa ser "fixado" quando um pagamento começa? (moeda, valor, versão do checkout)
2. Se o NovaPay aceitasse a chave do PayFlow, o problema sumiria? (não: são bancos de dados diferentes)
3. Faz sentido a ACL ser um serviço separado? Quando?
4. O Flagsmith virou dependência do checkout. Como garantir que uma queda dele não vire uma queda de vendas?
