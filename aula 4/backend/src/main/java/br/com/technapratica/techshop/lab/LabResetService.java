package br.com.technapratica.techshop.lab;

import br.com.technapratica.techshop.events.KafkaOps;
import br.com.technapratica.techshop.inventory.RaceGate;
import br.com.technapratica.techshop.ledger.LedgerService;
import br.com.technapratica.techshop.flags.FlagsmithClient;
import br.com.technapratica.techshop.payments.PspClient;
import br.com.technapratica.techshop.shared.Tx;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.UUID;

/** Reset EXCLUSIVO dos dados do laboratório: tabelas do TechShop, tópicos techshop.*, dados do fake-psp. */
@Service
public class LabResetService implements ApplicationRunner {
    private static final Logger log = LoggerFactory.getLogger(LabResetService.class);

    public static final List<String> TABLES = List.of(
            "timeline_events", "reconciliation_findings", "reconciliation_runs", "notifications", "saga_steps", "saga_instances",
            "dlt_reprocessed", "analytics_counters", "consumed_log", "processed_events", "outbox_events", "ledger_entries",
            "ledger_transactions", "wallet_holds", "wallets", "accounts", "webhook_receipts", "webhook_events", "idempotency_keys",
            "refunds", "payment_attempts", "payment_intents", "inventory_reservations", "orders", "inventory", "products",
            "customers", "feature_flags", "lab_settings");

    private final JdbcTemplate jdbc;
    private final LedgerService ledger;
    private final LabSettings settings;
    private final Timeline timeline;
    private final RaceGate race;
    private final KafkaOps kafka;
    private final PspClient psp;
    private final FlagsmithClient flagsmith;
    private final Tx tx;

    public LabResetService(JdbcTemplate jdbc, LedgerService ledger, LabSettings settings, Timeline timeline, RaceGate race,
                           KafkaOps kafka, PspClient psp, FlagsmithClient flagsmith, Tx tx) {
        this.jdbc = jdbc;
        this.ledger = ledger;
        this.settings = settings;
        this.timeline = timeline;
        this.race = race;
        this.kafka = kafka;
        this.psp = psp;
        this.flagsmith = flagsmith;
        this.tx = tx;
    }

    /** Primeira subida: cria a história (Lia, Rafa, o fone e a carteira). */
    @Override
    public void run(ApplicationArguments args) {
        Integer n = jdbc.queryForObject("select count(*) from customers", Integer.class);
        if (n != null && n == 0) {
            seed();
            log.info("Dados iniciais do laboratório criados");
        }
    }

    public void reset(boolean includeExternal) {
        settings.markReset();   // eventos ainda em trânsito, de antes do reset, serão descartados pelos consumidores
        if (includeExternal) {
            kafka.truncateTopics();
            try {
                psp.adminReset();
            } catch (Exception e) {
                log.warn("fake-psp não respondeu ao reset: {}", e.getMessage());
            }
        }
        seed();
        settings.reload();
        race.clear();
        if (includeExternal && flagsmith.adminReady()) {
            try {
                flagsmith.setRollout(0.0, true);   // todos no PayFlow, flag ligada
            } catch (Exception e) {
                log.warn("Flagsmith não respondeu ao reset: {}", e.getMessage());
            }
        }
        if (includeExternal) {
            try {
                kafka.resumeAnalyticsQuietly();
            } catch (Exception e) {
                log.debug("analytics: {}", e.getMessage());
            }
        }
        timeline.event("LAB_RESET", "postgres").success().title("Laboratório resetado")
                .detail("Lia e Rafa com R$ 500,00 · 1 Fone Bluetooth em estoque · configurações padrão (modo corrigido)").emit();
        timeline.broadcastSignal("reset");
    }

    /**
     * O TRUNCATE precisa de lock exclusivo. Se um consumidor estiver no meio de uma transação e, dentro dela,
     * esperar a gravação da timeline (que fica na fila atrás do TRUNCATE), forma-se um ciclo que o PostgreSQL
     * não detecta (um dos elos está no Java). lock_timeout quebra o ciclo; tentamos de novo em seguida.
     */
    public void seed() {
        for (int attempt = 1; ; attempt++) {
            try {
                seedOnce();
                return;
            } catch (org.springframework.dao.DataAccessException e) {
                boolean lockTimeout = e.getMostSpecificCause() instanceof java.sql.SQLException sql && "55P03".equals(sql.getSQLState());
                if (!lockTimeout || attempt >= 10) throw e;
                log.info("Reset aguardando transações em andamento (tentativa {})", attempt);
                try {
                    Thread.sleep(300);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw e;
                }
            }
        }
    }

    private void seedOnce() {
        tx.run(() -> {
            jdbc.execute("set local lock_timeout = '2s'");
            jdbc.execute("truncate table " + String.join(", ", TABLES) + " restart identity cascade");
            jdbc.update("insert into customers(id, name) values ('lia', 'Lia'), ('rafa', 'Rafa')");
            jdbc.update("insert into products(sku, name, price_cents) values ('HEADPHONE-001', 'Fone Bluetooth', 10000), ('CHARGER-065', 'Carregador turbo 65W', 10000)");
            jdbc.update("insert into inventory(sku, available) values ('HEADPHONE-001', 1), ('CHARGER-065', 20)");
            account(LedgerService.CUSTODY, "Caixa custodiado no PSP", "ASSET");
            account(LedgerService.MERCHANT, "Lojista TechShop (a repassar)", "LIABILITY");
            for (String c : List.of("lia", "rafa")) {
                UUID acc = account(LedgerService.walletAccount(c), "Carteira " + (c.equals("lia") ? "da Lia" : "do Rafa"), "LIABILITY");
                jdbc.update("insert into wallets(customer_id, account_id) values (?, ?)", c, acc);
                ledger.postFunding(c, 50_000);
            }
            jdbc.update("""
                    insert into feature_flags(flag_key, description, enabled, rollout_percent, kill_switch, allowlist) values
                    ('checkout_v1', 'Checkout v1 (base). Sempre disponível: apps antigos dependem dele.', true, 100, false, ''),
                    ('checkout_v2', 'Checkout v2: nova tentativa automática quando o PSP está indisponível e contrato com campos novos.', true, 0, false, '')
                    """);
        });
    }

    private UUID account(String code, String name, String type) {
        UUID id = UUID.randomUUID();
        jdbc.update("insert into accounts(id, code, name, type, currency) values (?,?,?,?, 'BRL')", id, code, name, type);
        return id;
    }
}
