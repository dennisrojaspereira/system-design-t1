# ADR 0008 · Camada anticorrupção para PSPs e roteamento por porcentagem no Flagsmith

**Status:** aceita · **Data:** 2026-12-16

## Contexto
Entra um segundo PSP (NovaPay) com contrato diferente do PayFlow: dinheiro em string decimal, recusa com HTTP 200,
429 para indisponibilidade, outra chave de idempotência, outro envelope e outra assinatura de webhook. Queremos liberá-lo
aos poucos, por porcentagem de clientes, e voltar atrás sem deploy.

## Decisão
1. Pacote `payments/acl` com a porta `PspAdapter` e um adaptador por provedor. O domínio só conhece `GatewayCharge`,
   `GatewayRefund`, `ChargeRequest` e `InboundWebhook`. Erros de todos os provedores viram as mesmas três exceções
   (`Timeout`, `Unavailable`, `Rejected`); recusa financeira é resultado, nunca exceção.
2. Flagsmith self-hosted, flag multivariada `psp_provider` (controle `payflow`, variante `novapay` com N%), avaliada por
   identidade. O backend faz o bootstrap do Flagsmith no laboratório.
3. Provedor **fixado no Payment Intent** na primeira tentativa. Retries, consultas e estornos usam esse provedor.
4. Fallback para o provedor padrão se o Flagsmith falhar ou a flag estiver desligada (kill switch).
5. Reconciliação e painel consultam todos os provedores; estornos vão ao provedor que cobrou.

## Alternativas
* `if (provider == ...)` espalhado pelo `PaymentsService`: cada PSP novo muda o domínio.
* Feature flag própria (a de `checkout_v2`): funciona, mas a aula mostra o padrão de mercado e a dependência externa.
* SDK do Flagsmith com avaliação local: menos latência e independe do Flagsmith no caminho do checkout; a API REST
  deixa a chamada visível para a turma. Em produção, preferir avaliação local.

## Consequências
+ Adicionar um terceiro PSP = um adaptador novo; o domínio não muda.
+ Rollout, rollback e kill switch sem deploy.
− O Flagsmith entra no caminho do checkout (mitigado pelo fallback e pelo timeout curto).
− Mudança de porcentagem não move pagamentos em andamento, de propósito; a métrica por provedor demora a refletir.
