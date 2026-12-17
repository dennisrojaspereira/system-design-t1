# 12 · Roteiro do professor

Antes da aula: `.\scripts\start.ps1`, abrir `http://localhost:8094` em tela cheia (Full HD) e o Grafana em outra aba.
Entre um cenário e outro: **Resetar laboratório** (ou `.\scripts\reset.ps1`). Cada cenário tem um botão **Preparar** na
aba **Cenários**, que aplica as configurações certas e volta para a aba Laboratório.

## Cenários

### LAB 01 · Caminho feliz — 5 min
* **Explicar:** pedido, reserva, intenção de pagamento, PSP, webhook, ledger. Cada caixa da arquitetura é um módulo.
* **Pergunta:** “quantas coisas precisam dar certo para a Lia receber o fone?”
* **Botão:** Cenários → LAB 01 → Preparar; Loja → Lia → **Comprar**.
* **Comando:** `curl -X POST localhost:8084/api/checkout -H "Idempotency-Key: k1" -H "Content-Type: application/json" -d '{"customerId":"lia","sku":"HEADPHONE-001"}'`
* **Tabelas:** `orders`, `payment_intents`, `ledger_entries`.
* **Esperado:** pedido CONFIRMED, Lia R$ 400, lojista R$ 100, ledger balanceado; o webhook chega depois e é ignorado.
* **NFR:** consistência, rastreabilidade (correlationId na timeline).

### LAB 02 · Corrida pela última unidade — 10 min
* **Explicar:** ler-e-gravar não é atômico; isolamento READ COMMITTED não salva.
* **Pergunta:** “Lia e Rafa leram estoque = 1. Quem ficou com o fone?”
* **Botão:** LAB 02 (vulnerável) → **Compras simultâneas**; depois troque *Estoque* no painel de falhas para UPDATE condicional, lock otimista e pessimista.
* **Comando:** `.\scripts\demo-race-condition.ps1`
* **Tabela:** `inventory_reservations` (2 reservas para 1 unidade), `inventory.version`.
* **Falha:** OVERSELLING. **Correção:** `UPDATE … WHERE available >= 1` (linhas afetadas = 0 ou 1).
* **NFR:** integridade do estoque; discutir custo de cada lock.

### LAB 03 · Timeout e cobrança duplicada — 10 min
* **Explicar:** timeout = “não sei”. Retry sem chave cobra de novo.
* **Pergunta:** “o que o botão Pagar novamente deveria fazer?”
* **Botão:** LAB 03 (vulnerável) → Lia **Comprar** (timeout) → **Pagar novamente**.
* **Tabela:** Financeiro → Cobranças do PSP (duas linhas, chaves `rnd_…`), divergência R$ 200 × R$ 100.
* **Correção:** LAB 03 (corrigido): mesma chave `pi_<intent>`, uma cobrança. Rode a reconciliação no modo vulnerável para mostrar o estorno da duplicada.
* **Comando:** `.\scripts\demo-timeout.ps1`. **NFR:** nenhuma cobrança duplicada.

### LAB 04 · Idempotência em profundidade — 10 min
* **Explicar:** chave, fingerprint, resposta persistida, IN_PROGRESS (409), RETRYABLE, chave reutilizada no PSP, restart.
* **Botão:** Comprar duas vezes com a mesma chave (curl) → `Idempotent-Replayed: true`; mesma chave com outro SKU → 422.
* **Comando de restart:** `docker compose -p sd-aula04 restart backend` no meio de um pagamento em timeout; depois **Pagar novamente** → mesma cobrança.
* **Tabelas:** `idempotency_keys`, `payment_attempts` (todas com a mesma `psp_idempotency_key`).

### LAB 05 · Webhooks — 10 min
* **Explicar:** assinatura HMAC, janela de tempo, validação de valor/moeda/referência, dedup persistente, sem regressão.
* **Botões:** LAB 05 (vulnerável) → Lia **Comprar** (timeout) e **não** clique em pagar de novo: ~1 s depois dois webhooks iguais chegam ao mesmo tempo e Lia é debitada duas vezes (R$ 300, divergência no Financeiro). LAB 05 (corrigido) → um RECEIVED, um DUPLICATE, Lia R$ 400.
* **Aba Eventos & Kafka → Webhooks:** reenviar, assinatura ✗ (401), valor ✗ (422), todos ↺ (fora de ordem).
* **Tabelas:** `webhook_events`, `webhook_receipts`.

### LAB 06 · Dual write × Outbox — 10 min
* **Pergunta:** “commitou no banco e caiu antes de publicar. E agora?”
* **Botão:** LAB 06 (dual write) → Comprar → divergência no Financeiro, hold preso. LAB 06 (outbox) → worker parado → Comprar → 3 eventos PENDING → **Reiniciar worker** → ledger lançado.
* **Tabela:** `outbox_events` (status, tentativas, próxima tentativa).
* **NFR:** nenhum evento perdido; recuperação após falha.

### LAB 07 · Kafka — 10 min
* **Explicar:** tópicos, partições, chave = orderId, consumer groups, offsets, at-least-once, lag, DLT.
* **Botões:** Pausar analytics → compras → lag sobe (aba Eventos e Grafana) → Retomar. Reprocessar desde o offset 0 (contadores iguais). Consumidor do ledger falhando → compra → DLT → desligar → reprocessar.
* **Kafka UI:** `http://localhost:8086` para mostrar mensagens e offsets.

### LAB 08 · Carteira e ledger — 10 min
* **Explicar:** partidas dobradas, contas, estorno compensatório, imutabilidade.
* **Botões:** Comprar → Estornar; Financeiro → Ledger (histórico imutável).
* **Comando:** `curl -X POST localhost:8084/api/lab/wallet-burst -H "Content-Type: application/json" -d '{"customerId":"rafa","count":7}'` → 5 confirmadas, 2 saldo insuficiente.
* **Tente no banco:** `docker exec -it sd-aula04-postgres-1 psql -U techshop -c "update ledger_entries set amount_cents = 1"` → erro do trigger.

### LAB 09 · Saga orquestrada — 8 min
* **Botão:** LAB 09 → Comprar → saga parada em RESERVE_STOCK (aba Sagas) → **Retomar sagas** → COMPLETED.
* **Variação:** `docker compose -p sd-aula04 restart backend` → a saga é retomada sozinha 3 s após o start.

### LAB 10 · Saga coreografada — 8 min
* **Botão:** LAB 10 (ou seletor Coreografada na Loja) → Comprar → resposta `CREATED`, o resto chega por eventos.
* **Discussão:** tabela comparativa da aba Sagas. “Onde está o estado da compra agora?”

### LAB 11 · Reconciliação, a história completa — 15 min
* **Botão:** LAB 11 → Lia Comprar (timeout) → aguarde a reserva expirar (10 s) → Rafa Comprar → Financeiro → **Rodar reconciliação** (estorno com timeout, PENDING) → rodar de novo → estorno confirmado.
* **Comando:** `.\scripts\demo-reconciliation.ps1`
* **Esperado:** Lia R$ 500, Rafa R$ 400, lojista R$ 100, divergências 0.
* **NFR:** “o dinheiro sempre fecha” mesmo com timeouts em cascata.

### LAB 12 · ACL com dois PSPs e rollout pelo Flagsmith — 12 min
* **Explicar:** o NovaPay tem outro contrato (decimal em string, recusa com HTTP 200, 429, outro webhook). A ACL traduz; o domínio não muda. O Flagsmith decide a porcentagem por cliente.
* **Pergunta:** “o NovaPay respondeu HTTP 200. O pagamento foi aprovado?” e depois “a Idempotency-Key do PayFlow protege um retry no NovaPay?”
* **Botões:** Cenários → LAB 12 rollout → aba **ACL · PSPs**: tabela do contrato; mova 0% → 50% → 100%; desligue a flag; ligue “Simular Flagsmith fora do ar”. Compre carregadores com Lia e Rafa e veja o selo do PSP no pedido.
* **Falha:** LAB 12 vulnerável → Lia **Comprar** (timeout no PayFlow) → **100%** → **Pagar novamente** → tentativa em vermelho na aba ACL, R$ 200 nos PSPs no Financeiro → **Rodar reconciliação** → estorno no PayFlow.
* **Correção:** LAB 12 corrigido → “Provedor mantido: PayFlow” na linha do tempo; uma cobrança.
* **Tabelas:** `payment_attempts` (`psp_provider`, `routing_source`), `payment_intents.psp_provider`; no PSP, `charges.provider`.
* **Flagsmith:** http://localhost:8096, flag `psp_provider` (mesma mudança feita pela interface do Flagsmith).
* **NFR:** extensibilidade (novo PSP sem mudar o domínio), disponibilidade (fallback), nenhuma cobrança duplicada.

### Extra · Flags, mobile e release train — 10 min
* Aba Mobile & Flags: rollout de `checkout_v2` 0 → 60% (só a Lia recebe: bucket 51 × 68), kill switch, app 1.4 × 2.1, desligar a tradução legada.
* PSP indisponível uma vez + v2 ligada → retry automático e CONFIRMED; com kill switch → PAYMENT_PENDING.
* Aba Release train: resultado real do `.\scripts\pipeline.ps1`.

## Versão de 15 minutos

| Min | Faça |
|---|---|
| 0–3 | LAB 01: uma compra, mostre timeline e arquitetura acendendo |
| 3–7 | LAB 02 vulnerável × corrigido (Compras simultâneas) |
| 7–12 | LAB 03 vulnerável × corrigido (Pagar novamente) |
| 12–15 | Grafana: pendentes, duplicadas, divergências. Fecho: “timeout não é falha, é incerteza” |

## Versão de 30 minutos

| Min | Faça |
|---|---|
| 0–4 | LAB 01 |
| 4–9 | LAB 02 (as quatro estratégias com o script) |
| 9–15 | LAB 03 + LAB 04 (chave reutilizada, 422) |
| 15–20 | LAB 05 (webhook duplicado e adulterado) |
| 20–26 | LAB 06 (dual write × outbox, worker parado) |
| 26–30 | LAB 11 pelo script, olhando o Financeiro |

## Versão de 2 horas

| Min | Bloco |
|---|---|
| 0–10 | Contexto: TechShop, Lia e Rafa, C1/C2 (docs/01), por que monólito modular |
| 10–20 | LAB 01 + leitura de `orders`, `payment_intents`, `ledger_entries` no Inspetor |
| 20–35 | LAB 02 + discussão de locks e isolamento; rodar `ConcurrencyTest` |
| 35–55 | LAB 03 + LAB 04 (timeout, intent × attempt, restart no meio) |
| 55–65 | LAB 05 webhooks |
| 65–70 | Intervalo |
| 70–85 | LAB 06 + LAB 07 (outbox, Kafka UI, lag, DLT) |
| 85–95 | LAB 08 ledger e carteira |
| 95–105 | LAB 09 × LAB 10 (sagas) e tabela comparativa |
| 105–115 | LAB 11 história completa |
| 115–120 | Flags/release train, pipeline, perguntas |

## Perguntas para a turma

1. Se o PSP não aceitasse Idempotency-Key, como você evitaria a cobrança duplicada?
2. Por que o ledger não pode ter `UPDATE`? O que perderíamos?
3. A outbox resolve a perda de eventos. Que problema ela **cria**? (latência, duplicatas → consumidores idempotentes)
4. Quando a reserva deveria expirar: 10 minutos, 30 minutos? Quem decide?
5. Em que momento vale extrair `payments` para um serviço separado?
