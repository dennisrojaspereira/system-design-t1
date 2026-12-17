package br.com.technapratica.techshop.lab;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Presets dos laboratórios: cada um reseta os dados e liga exatamente as falhas daquele cenário. */
public final class Scenarios {
    private Scenarios() {}

    public record Scenario(String id, String lab, String title, String summary, Map<String, String> settings,
                           Map<String, Object> psp, List<String> steps) {}

    public static final Map<String, Scenario> ALL = new LinkedHashMap<>();
    /** Pseudo-configuração: aplicada no Flagsmith (porcentagem do NovaPay), não em lab_settings. */
    public static final String NOVAPAY_PERCENT = "flagsmith.novapay_percent";

    private static void add(Scenario s) {
        ALL.put(s.id(), s);
    }

    static {
        add(new Scenario("lab01", "LAB 01", "Checkout básico — caminho feliz",
                "Criar pedido, reservar, pagar, confirmar. Tudo funcionando.",
                Map.of(), Map.of(),
                List.of("Clique em Comprar no card da Lia", "Acompanhe a linha do tempo: pedido → reserva → PSP → confirmação",
                        "Painel financeiro: Lia R$ 400, lojista R$ 100, ledger balanceado")));
        add(new Scenario("lab02-bug", "LAB 02", "Corrida pela última unidade — SELECT + UPDATE (vulnerável)",
                "Lia e Rafa leem estoque=1 ao mesmo tempo e os dois gravam 0. Duas reservas para uma unidade.",
                Map.of(S.INVENTORY_STRATEGY, "NAIVE"), Map.of(),
                List.of("Clique em Compras simultâneas", "Veja duas reservas RESERVED e dois pedidos confirmados",
                        "Inspetor: inventory_reservations tem 2 linhas para HEADPHONE-001 com estoque inicial 1")));
        add(new Scenario("lab02-fix", "LAB 02", "Corrida pela última unidade — UPDATE condicional (corrigido)",
                "UPDATE ... WHERE available >= 1: uma transação afeta 1 linha, a outra 0.",
                Map.of(S.INVENTORY_STRATEGY, "ATOMIC"), Map.of(),
                List.of("Clique em Compras simultâneas", "Uma reserva, um pedido cancelado por SEM_ESTOQUE",
                        "Troque a estratégia para OPTIMISTIC e PESSIMISTIC e repita")));
        add(new Scenario("lab03-bug", "LAB 03", "Timeout e cobrança duplicada (vulnerável)",
                "O PSP cobra e a resposta se perde. Sem idempotência, o retry gera uma segunda cobrança.",
                Map.of(S.IDEMPOTENCY, "false", S.RECON_AUTO, "false"),
                Map.of("chargeMode", "DROP", "chargeModeOnce", true, "webhookMode", "DROP"),
                List.of("Lia: Comprar → timeout (resultado desconhecido)", "Lia: Pagar novamente → aprovado",
                        "PSP mostra DUAS cobranças para o mesmo pedido", "Rode a reconciliação: ela encontra a duplicada e estorna")));
        add(new Scenario("lab03-fix", "LAB 03/04", "Timeout com idempotência ponta a ponta (corrigido)",
                "Mesmo cenário, mas a chave no PSP é estável (pi_<intent>): o retry recebe a mesma cobrança.",
                Map.of(S.IDEMPOTENCY, "true", S.RECON_AUTO, "false"),
                Map.of("chargeMode", "DROP", "chargeModeOnce", true, "webhookMode", "DROP"),
                List.of("Lia: Comprar → timeout", "Lia: Pagar novamente → PSP devolve a cobrança existente (replayed)",
                        "Uma cobrança no PSP; ledger com um débito")));
        add(new Scenario("lab05-bug", "LAB 05", "Webhook duplicado (vulnerável)",
                "A resposta se perde e o PSP entrega o webhook duas vezes, em paralelo. Sem deduplicação, dois débitos.",
                Map.of(S.IDEMPOTENCY, "false", S.RECON_AUTO, "false"),
                Map.of("chargeMode", "DROP", "chargeModeOnce", true, "webhookMode", "DUPLICATE", "webhookDelayMs", 3000),
                List.of("Lia: Comprar → timeout (pagamento desconhecido)", "~1 s depois, dois webhooks iguais chegam ao mesmo tempo", "Ledger: Lia debitada duas vezes (R$ 300)")));
        add(new Scenario("lab05-fix", "LAB 05", "Webhook duplicado (corrigido)",
                "webhook_events com event_id UNIQUE + lock no intent + chave do ledger por cobrança.",
                Map.of(S.IDEMPOTENCY, "true", S.RECON_AUTO, "false"),
                Map.of("chargeMode", "DROP", "chargeModeOnce", true, "webhookMode", "DUPLICATE", "webhookDelayMs", 3000),
                List.of("Lia: Comprar → timeout", "Webhook 1 aplica; webhook 2 é DUPLICATE", "Ledger: R$ 400")));
        add(new Scenario("lab05-order", "LAB 05", "Webhook fora de ordem",
                "charge.succeeded chega antes de charge.processing. A máquina de estados ignora a regressão.",
                Map.of(S.RECON_AUTO, "false"),
                Map.of("chargeMode", "DROP", "chargeModeOnce", true, "webhookMode", "OUT_OF_ORDER", "webhookDelayMs", 3000),
                List.of("Lia: Comprar → timeout", "succeeded aplica; processing atrasado é ignorado",
                        "Repita com idempotência desligada para ver a regressão")));
        add(new Scenario("lab06-dual", "LAB 06", "Dual write: queda entre o commit e a publicação",
                "Sem outbox: o pedido é confirmado no banco, mas PaymentConfirmed nunca chega ao Kafka. O ledger não lança.",
                Map.of(S.EVENTS_MODE, "DUAL_WRITE", S.DUAL_WRITE_CRASH, "true"), Map.of(),
                List.of("Lia: Comprar → pedido CONFIRMED", "Linha do tempo: queda simulada, eventos perdidos",
                        "Painel financeiro: PSP cobrou R$ 100, ledger não registrou → divergência")));
        add(new Scenario("lab06-outbox", "LAB 06", "Transactional Outbox com worker parado",
                "Os eventos ficam na outbox_events. Reinicie o worker: tudo é publicado, nada se perde.",
                Map.of(S.OUTBOX_WORKER, "STOPPED"), Map.of(),
                List.of("Lia: Comprar → pedido CONFIRMED, eventos PENDING na outbox", "Financeiro: movimento pendente",
                        "Reiniciar worker (ou reiniciar o backend) → eventos publicados → ledger lança")));
        add(new Scenario("lab07", "LAB 07", "Kafka: partições, lag e reprocessamento",
                "analytics-service lento (1,5 s por mensagem) para o lag aparecer.",
                Map.of(S.ANALYTICS_DELAY, "1500"), Map.of(),
                List.of("Faça algumas compras", "Aba Eventos: lag do analytics crescendo", "Pause, retome, reprocesse; publique uma mensagem envenenada")));
        add(new Scenario("lab08", "LAB 08", "Carteira e ledger de partidas dobradas",
                "Compra, estorno compensatório e gasto concorrente acima do saldo.",
                Map.of(), Map.of(),
                List.of("Lia compra o fone: R$ 500 → R$ 400", "Estornar: lançamento compensatório, R$ 500",
                        "Lia: 6 compras simultâneas de R$ 100 (carregador): só 5 passam")));
        add(new Scenario("lab09", "LAB 09", "Saga orquestrada com queda e recuperação",
                "O orquestrador cai depois de reservar. O estado persistido permite retomar.",
                Map.of(S.SAGA_MODE, "ORCHESTRATED", S.SAGA_CRASH, "true"), Map.of(),
                List.of("Lia: Comprar → saga para em RESERVE_STOCK", "Reinicie o backend ou clique em Retomar sagas",
                        "A saga continua do pagamento e conclui")));
        add(new Scenario("lab10", "LAB 10", "Saga coreografada",
                "Mesmo cenário, sem coordenador: cada módulo reage a eventos no Kafka.",
                Map.of(S.SAGA_MODE, "CHOREOGRAPHED"), Map.of(),
                List.of("Lia: Comprar (coreografada)", "Linha do tempo: inventory, payments e orders reagindo a eventos",
                        "Pare o worker da outbox e veja a saga inteira parar")));
        add(new Scenario("lab11", "LAB 11", "Reconciliação: cobrança perdida, reserva expirada, estorno com timeout",
                "Reserva de 10 s. A resposta e o webhook se perdem; o Rafa compra; o reconciliador descobre e estorna.",
                Map.of(S.RESERVATION_TTL, "10", S.RECON_AUTO, "false"),
                Map.of("chargeMode", "DROP", "chargeModeOnce", true, "webhookMode", "DROP", "refundMode", "TIMEOUT", "refundModeOnce", true),
                List.of("Lia: Comprar → timeout (PSP cobrou, resposta e webhook perdidos)", "Aguarde 10 s: a reserva expira",
                        "Rafa: Comprar → confirmado", "Rodar reconciliação → descobre a cobrança da Lia → estorno → timeout",
                        "Rodar reconciliação de novo → estorno confirmado com a mesma chave")));
        add(new Scenario("lab12-rollout", "LAB 12", "ACL + Flagsmith: rollout de um novo PSP",
                "O NovaPay tem outro contrato (decimal em string, AUTHORIZED/REFUSED, 429, outro webhook). A ACL traduz; o Flagsmith decide a porcentagem.",
                Map.of(NOVAPAY_PERCENT, "50"), Map.of(),
                List.of("Painel ACL: veja para qual PSP Lia e Rafa iriam com 50%", "Compre com os dois e veja as cobranças por provedor no Financeiro",
                        "Mova para 100% e 0%: o mesmo cliente sempre cai no mesmo lado", "Desligue a flag (kill switch): todos voltam ao PayFlow",
                        "Ligue “Flagsmith fora do ar”: o checkout segue no provedor padrão")));
        add(new Scenario("lab12-bug", "LAB 12", "Retry em OUTRO PSP: cobrança dupla (vulnerável)",
                "Roteamento avaliado a cada tentativa. O rollout muda durante um timeout e o retry vai para o NovaPay: a chave do PayFlow não protege.",
                Map.of(NOVAPAY_PERCENT, "0", S.PSP_STICKY, "false", S.RECON_AUTO, "false"),
                Map.of("chargeMode", "DROP", "chargeModeOnce", true, "webhookMode", "DROP"),
                List.of("Lia: Comprar → timeout no PayFlow (ele cobrou, resposta e webhook perdidos)", "Painel ACL: NovaPay 100%",
                        "Lia: Pagar novamente → vai ao NovaPay, mesma chave pi_… em OUTRO PSP → segunda cobrança",
                        "Financeiro: R$ 200 nos PSPs × R$ 100 no ledger", "Rodar reconciliação → estorno no PayFlow")));
        add(new Scenario("lab12-fix", "LAB 12", "Retry em OUTRO PSP (corrigido)",
                "O provedor é gravado no Payment Intent na primeira tentativa. Mudar o rollout afeta só pagamentos novos.",
                Map.of(NOVAPAY_PERCENT, "0", S.PSP_STICKY, "true", S.RECON_AUTO, "false"),
                Map.of("chargeMode", "DROP", "chargeModeOnce", true, "webhookMode", "DROP"),
                List.of("Lia: Comprar → timeout no PayFlow", "Painel ACL: NovaPay 100%",
                        "Lia: Pagar novamente → “Provedor mantido: PayFlow” → mesma chave, mesma cobrança", "Rafa: Comprar → já vai ao NovaPay")));
    }
}
