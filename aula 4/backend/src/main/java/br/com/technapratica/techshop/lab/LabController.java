package br.com.technapratica.techshop.lab;

import br.com.technapratica.techshop.checkout.CheckoutService;
import br.com.technapratica.techshop.events.KafkaOps;
import br.com.technapratica.techshop.events.OutboxWorker;
import br.com.technapratica.techshop.flags.FeatureFlagService;
import br.com.technapratica.techshop.inventory.InventoryService;
import br.com.technapratica.techshop.inventory.RaceGate;
import br.com.technapratica.techshop.flags.FlagsmithClient;
import br.com.technapratica.techshop.payments.PspClient;
import br.com.technapratica.techshop.payments.acl.PspRouter;
import br.com.technapratica.techshop.saga.Orchestrator;
import br.com.technapratica.techshop.saga.SagaStore;
import br.com.technapratica.techshop.shared.Correlation;
import br.com.technapratica.techshop.wallet.WalletService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Endpoints de demonstração. Só existem com techshop.lab.enabled=true (perfil local do laboratório):
 * injetar falhas, resetar dados e inspecionar tabelas não são funcionalidades de produção.
 */
@RestController
@RequestMapping("/api/lab")
@ConditionalOnProperty(name = "techshop.lab.enabled", havingValue = "true")
public class LabController {
    private static final List<String> INSPECTABLE = List.of(
            "products", "inventory", "orders", "inventory_reservations", "payment_intents", "payment_attempts", "refunds",
            "idempotency_keys", "webhook_events", "webhook_receipts", "wallets", "wallet_holds", "accounts", "ledger_transactions",
            "ledger_entries", "outbox_events", "processed_events", "consumed_log", "saga_instances", "saga_steps", "notifications",
            "reconciliation_runs", "reconciliation_findings", "feature_flags", "analytics_counters", "lab_settings", "timeline_events");

    private final LabSettings settings;
    private final Timeline timeline;
    private final LabResetService reset;
    private final JdbcTemplate jdbc;
    private final CheckoutService checkout;
    private final RaceGate race;
    private final InventoryService inventory;
    private final OutboxWorker outbox;
    private final KafkaOps kafka;
    private final Orchestrator orchestrator;
    private final SagaStore sagas;
    private final PspClient psp;
    private final WalletService wallets;
    private final FeatureFlagService flags;
    private final ObjectMapper om;
    private final String ciReportsDir;
    private final ExecutorService pool = Executors.newFixedThreadPool(8);
    private final PspRouter router;
    private final FlagsmithClient flagsmith;

    public LabController(LabSettings settings, Timeline timeline, LabResetService reset, JdbcTemplate jdbc, CheckoutService checkout,
                         RaceGate race, InventoryService inventory, OutboxWorker outbox, KafkaOps kafka, Orchestrator orchestrator,
                         SagaStore sagas, PspClient psp, WalletService wallets, FeatureFlagService flags, ObjectMapper om,
                         PspRouter router, FlagsmithClient flagsmith,
                         @Value("${techshop.ci-reports-dir}") String ciReportsDir) {
        this.settings = settings;
        this.timeline = timeline;
        this.reset = reset;
        this.jdbc = jdbc;
        this.checkout = checkout;
        this.race = race;
        this.inventory = inventory;
        this.outbox = outbox;
        this.kafka = kafka;
        this.orchestrator = orchestrator;
        this.sagas = sagas;
        this.psp = psp;
        this.wallets = wallets;
        this.flags = flags;
        this.om = om;
        this.ciReportsDir = ciReportsDir;
        this.router = router;
        this.flagsmith = flagsmith;
    }

    // ---------------- estado geral ----------------
    @GetMapping("/overview")
    public Map<String, Object> overview() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("products", jdbc.queryForList("""
                select p.sku, p.name, p.price_cents, p.currency, i.available, i.version,
                       (select count(*) from inventory_reservations r where r.sku = p.sku and r.status in ('RESERVED','CONFIRMED')) as active_reservations
                from products p join inventory i on i.sku = p.sku order by p.sku desc
                """));
        m.put("wallets", wallets.wallets());
        m.put("settings", settings.all());
        m.put("outbox", Map.of("pending", outbox.pending(), "worker", settings.get(S.OUTBOX_WORKER)));
        m.put("orders", jdbc.queryForList("""
                select o.id, o.customer_id, o.sku, o.amount_cents, o.status, o.cancel_reason, o.saga_mode, o.checkout_version,
                       o.correlation_id, o.created_at, i.id as intent_id, i.status as payment_status, i.psp_charge_id, i.psp_provider,
                       (select count(*) from payment_attempts a where a.intent_id = i.id) as attempts,
                       (select r.status from inventory_reservations r where r.order_id = o.id order by r.created_at desc limit 1) as reservation_status,
                       (select r.expires_at from inventory_reservations r where r.order_id = o.id order by r.created_at desc limit 1) as reservation_expires_at,
                       s.status as saga_status, s.current_step as saga_step
                from orders o left join payment_intents i on i.order_id = o.id left join saga_instances s on s.order_id = o.id
                order by o.created_at desc limit 20
                """));
        try {
            m.put("psp", psp.adminSettings());
        } catch (Exception e) {
            m.put("psp", Map.of("error", "fake-psp indisponível: " + e.getMessage()));
        }
        return m;
    }

    @GetMapping("/settings")
    public Map<String, String> getSettings() {
        return settings.all();
    }

    @PutMapping("/settings")
    public Map<String, String> putSettings(@RequestBody Map<String, String> changes) {
        changes.forEach(settings::set);
        timeline.event("SETTINGS_CHANGED", "checkout").title("Configuração do laboratório alterada")
                .detail(changes.toString()).emit();
        return settings.all();
    }

    @GetMapping(value = "/stream", produces = "text/event-stream")
    public SseEmitter stream() {
        return timeline.subscribe();
    }

    @GetMapping("/timeline")
    public List<TimelineEvent> timeline(@RequestParam(defaultValue = "200") int limit) {
        return timeline.recent(Math.min(limit, 1000));
    }

    @PostMapping("/reset")
    public Map<String, Object> reset() {
        reset.reset(true);
        return Map.of("ok", true);
    }

    // ---------------- cenários ----------------
    @GetMapping("/scenarios")
    public List<Scenarios.Scenario> scenarios() {
        return List.copyOf(Scenarios.ALL.values());
    }

    @PostMapping("/scenarios/{id}/apply")
    public Map<String, Object> apply(@PathVariable String id) {
        Scenarios.Scenario s = Scenarios.ALL.get(id);
        if (s == null) throw new IllegalArgumentException("Cenário desconhecido: " + id);
        reset.reset(true);
        s.settings().forEach((k, v) -> {
            if (k.equals(Scenarios.NOVAPAY_PERCENT)) setRouting(Map.of("percent", Double.parseDouble(v), "enabled", true));
            else settings.set(k, v);
        });
        if (!s.psp().isEmpty()) psp.updateAdminSettings(s.psp());
        timeline.event("SCENARIO", "checkout").warn().title(s.lab() + " · " + s.title())
                .detail(s.summary()).emit();
        timeline.broadcastSignal("reset");
        return Map.of("scenario", s, "settings", settings.all());
    }

    // ---------------- concorrência ----------------
    /** Lia e Rafa compram a mesma unidade AO MESMO TEMPO (mesmo raceId → a corrida é determinística). */
    @PostMapping("/race")
    public Map<String, Object> race(@RequestBody(required = false) Map<String, String> body) {
        String sku = body != null && body.get("sku") != null ? body.get("sku") : "HEADPHONE-001";
        String mode = body != null ? body.get("sagaMode") : null;
        String raceId = "race-" + UUID.randomUUID().toString().substring(0, 6);
        race.prepare(raceId, 2);
        timeline.event("RACE_STARTED", "checkout").warn().title("Compras simultâneas: Lia × Rafa")
                .detail("Estratégia de estoque: " + settings.get(S.INVENTORY_STRATEGY) + " · estoque atual: " + inventory.available(sku)).emit();
        List<CompletableFuture<Map<String, Object>>> futures = new ArrayList<>();
        for (String customer : List.of("lia", "rafa")) {
            futures.add(CompletableFuture.supplyAsync(() -> Correlation.with(Correlation.newId(), () -> {
                var cmd = new CheckoutService.CheckoutCommand(customer, sku, 1, mode, "lab", raceId);
                @SuppressWarnings("unchecked")
                Map<String, Object> view = (Map<String, Object>) checkout.checkout(cmd, null).body();
                return view;
            }), pool));
        }
        List<Map<String, Object>> results = futures.stream().map(CompletableFuture::join).toList();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("raceId", raceId);
        out.put("strategy", settings.get(S.INVENTORY_STRATEGY));
        out.put("results", results);
        out.put("stockAfter", inventory.available(sku));
        out.put("activeReservations", jdbc.queryForObject(
                "select count(*) from inventory_reservations where sku = ? and status in ('RESERVED','CONFIRMED')", Long.class, sku));
        return out;
    }

    /** N compras simultâneas do mesmo cliente: o bloqueio condicional da carteira impede gastar acima do saldo. */
    @PostMapping("/wallet-burst")
    public Map<String, Object> walletBurst(@RequestBody(required = false) Map<String, Object> body) {
        String customer = body != null && body.get("customerId") != null ? body.get("customerId").toString() : "lia";
        int count = body != null && body.get("count") != null ? Integer.parseInt(body.get("count").toString()) : 6;
        timeline.event("WALLET_BURST", "wallet").warn().title(count + " compras simultâneas de " + customer)
                .detail("Carregador turbo 65W (R$ 100) × " + count + ". Saldo disponível decide quantas passam.").emit();
        List<CompletableFuture<Map<String, Object>>> futures = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            futures.add(CompletableFuture.supplyAsync(() -> Correlation.with(Correlation.newId(), () -> {
                var cmd = new CheckoutService.CheckoutCommand(customer, "CHARGER-065", 1, "ORCHESTRATED", "lab", null);
                @SuppressWarnings("unchecked")
                Map<String, Object> view = (Map<String, Object>) checkout.checkout(cmd, null).body();
                return view;
            }), pool));
        }
        List<Map<String, Object>> results = futures.stream().map(CompletableFuture::join).toList();
        long confirmed = results.stream().filter(r -> "CONFIRMED".equals(r.get("status"))).count();
        return Map.of("results", results, "confirmed", confirmed, "rejected", results.size() - confirmed, "wallets", wallets.wallets());
    }

    // ---------------- reservas e sagas ----------------
    @PostMapping("/reservations/expire")
    public Map<String, Object> expireReservations() {
        int n = inventory.expireNow();
        timeline.event("RESERVATION_FORCE_EXPIRE", "inventory").warn().title("Reservas antecipadas para vencer agora")
                .detail(n + " reserva(s). O job de expiração roda a cada segundo.").emit();
        return Map.of("expired", n);
    }

    @PostMapping("/sagas/recover")
    public Map<String, Object> recoverSagas() {
        return Map.of("recovered", orchestrator.recover("botão Retomar sagas", 0));
    }

    @GetMapping("/sagas")
    public List<Map<String, Object>> sagas(@RequestParam(defaultValue = "12") int limit) {
        return sagas.recent(limit);
    }

    // ---------------- outbox ----------------
    @GetMapping("/outbox")
    public Map<String, Object> outbox() {
        return Map.of("worker", settings.get(S.OUTBOX_WORKER), "pending", outbox.pending(),
                "events", jdbc.queryForList("""
                        select id, event_type, topic, message_key, status, attempts, last_error, next_attempt_at, kafka_partition,
                               kafka_offset, correlation_id, created_at, published_at
                        from outbox_events order by created_at desc limit 40
                        """));
    }

    @PostMapping("/outbox/worker/stop")
    public Map<String, Object> stopWorker() {
        outbox.stop();
        return Map.of("worker", "STOPPED");
    }

    @PostMapping("/outbox/worker/start")
    public Map<String, Object> startWorker() {
        outbox.start();
        return Map.of("worker", "RUNNING");
    }

    @PostMapping("/outbox/{id}/republish")
    public Map<String, Object> republish(@PathVariable String id) {
        return Map.of("ok", outbox.republish(id));
    }

    // ---------------- kafka ----------------
    @GetMapping("/kafka")
    public Map<String, Object> kafka() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("lag", kafka.lag());
        try {
            m.put("topics", kafka.topics());
            m.put("groups", kafka.groups());
        } catch (Exception e) {
            m.put("error", "Kafka indisponível: " + e.getMessage());
        }
        m.put("analytics", jdbc.queryForList("select event_type, total, updated_at from analytics_counters order by event_type"));
        m.put("consumed", jdbc.queryForList("""
                select consumer_group, event_type, topic, kafka_partition, kafka_offset, result, detail, consumed_at
                from consumed_log order by id desc limit 40
                """));
        m.put("settings", Map.of("analyticsDelayMs", settings.get(S.ANALYTICS_DELAY), "analyticsPaused", settings.get(S.ANALYTICS_PAUSED),
                "ledgerFail", settings.get(S.LEDGER_FAIL)));
        return m;
    }

    @GetMapping("/kafka/dlt")
    public List<Map<String, Object>> dlt() {
        return kafka.dltMessages();
    }

    @PostMapping("/kafka/dlt/reprocess")
    public Map<String, Object> reprocessDlt(@RequestBody Map<String, Object> body) throws Exception {
        kafka.reprocessDlt(body.get("topic").toString(), Integer.parseInt(body.get("partition").toString()),
                Long.parseLong(body.get("offset").toString()));
        return Map.of("ok", true);
    }

    @PostMapping("/kafka/analytics/pause")
    public Map<String, Object> pause() {
        kafka.pauseAnalytics();
        return Map.of("paused", true);
    }

    @PostMapping("/kafka/analytics/resume")
    public Map<String, Object> resume() {
        kafka.resumeAnalytics();
        return Map.of("paused", false);
    }

    @PostMapping("/kafka/analytics/reprocess")
    public Map<String, Object> reprocess() throws Exception {
        kafka.reprocessAnalytics();
        return Map.of("ok", true);
    }

    @PostMapping("/kafka/poison")
    public Map<String, Object> poison() throws Exception {
        kafka.publishPoison();
        return Map.of("ok", true);
    }

    // ---------------- fake-psp (proxy das falhas) ----------------
    @GetMapping("/psp")
    public Map<String, Object> pspSettings() {
        return psp.adminSettings();
    }

    @PutMapping("/psp")
    public Map<String, Object> pspUpdate(@RequestBody Map<String, Object> changes) {
        Map<String, Object> r = psp.updateAdminSettings(changes);
        timeline.event("PSP_FAULT", "psp").warn().title("Comportamento do fake-psp alterado").detail(changes.toString()).emit();
        return r;
    }

    // ---------------- ACL de pagamentos: roteamento entre PSPs pelo Flagsmith ----------------
    @GetMapping("/psp-routing")
    public Map<String, Object> routing() {
        Map<String, Object> m = new LinkedHashMap<>(router.status());
        m.put("intents", jdbc.queryForList("""
                select coalesce(psp_provider, '—') as provider, count(*) as intents,
                       count(*) filter (where status in ('SUCCEEDED','REFUND_PENDING','REFUNDED')) as paid
                from payment_intents group by 1 order by 1
                """));
        m.put("attempts", jdbc.queryForList("""
                select a.attempt_no, a.psp_provider, a.routing_source, a.status, a.psp_idempotency_key, a.psp_charge_id, i.customer_id, a.created_at
                from payment_attempts a join payment_intents i on i.id = a.intent_id order by a.created_at desc limit 12
                """));
        return m;
    }

    /** Body: {"percent": 0..100, "enabled": true|false}. Muda a flag psp_provider no Flagsmith (API admin). */
    @PutMapping("/psp-routing")
    public Map<String, Object> setRouting(@RequestBody Map<String, Object> body) {
        Double pct = body.get("percent") == null ? null : ((Number) body.get("percent")).doubleValue();
        Boolean on = body.get("enabled") == null ? null : (Boolean) body.get("enabled");
        FlagsmithClient.Rollout r = flagsmith.setRollout(pct, on);
        timeline.event("FLAG_CHANGED", "flags").flow("flagsmith>acl>payments").warn()
                .title("Flagsmith: psp_provider " + (r.enabled() ? Math.round(r.percent()) + "% NovaPay" : "DESLIGADA (todos no PayFlow)"))
                .detail("Novos pagamentos seguem o rollout. Pagamentos já iniciados continuam no PSP gravado no intent"
                        + (settings.bool(S.PSP_STICKY) ? "." : " — exceto agora, com o roteamento NÃO fixado (modo vulnerável)."))
                .emit();
        timeline.broadcastSignal("routing");
        return routing();
    }

    @GetMapping("/psp/tables/{name}")
    public Map<String, Object> pspTable(@PathVariable String name) {
        if (!List.of("charges", "refunds", "webhook_events", "psp_settings").contains(name))
            throw new IllegalArgumentException("Tabela fora do inspetor: " + name);
        return psp.adminTable(name);
    }

    @GetMapping("/psp/webhooks")
    public List<Map<String, Object>> pspWebhooks() {
        return psp.adminWebhooks();
    }

    /** Reenvia um webhook já emitido. tamper = signature | amount para demonstrar a validação. */
    @PostMapping("/psp/webhooks/{id}/resend")
    public Object resendWebhook(@PathVariable String id, @RequestParam(required = false) String tamper) {
        timeline.event("WEBHOOK_RESEND", "psp").warn().title("Webhook reenviado manualmente" + (tamper != null ? " (adulterado: " + tamper + ")" : ""))
                .eventId(id).emit();
        return psp.adminResend("/admin/webhooks/" + id + "/resend" + (tamper != null ? "?tamper=" + tamper : ""));
    }

    @PostMapping("/psp/webhooks/resend-all")
    public Object resendAll(@RequestParam String reference, @RequestParam(defaultValue = "false") boolean reverse) {
        timeline.event("WEBHOOK_RESEND", "psp").warn().title("Todos os webhooks do pagamento reenviados" + (reverse ? " em ordem invertida" : "")).emit();
        return psp.adminResend("/admin/webhooks/resend-all?reference=" + reference + "&reverse=" + reverse);
    }

    // ---------------- inspetor (somente leitura) ----------------
    @GetMapping("/tables")
    public List<Map<String, Object>> tables() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (String t : INSPECTABLE) {
            out.add(Map.of("name", t, "rows", jdbc.queryForObject("select count(*) from " + t, Long.class)));
        }
        return out;
    }

    @GetMapping("/tables/{name}")
    public Map<String, Object> table(@PathVariable String name, @RequestParam(defaultValue = "100") int limit) {
        if (!INSPECTABLE.contains(name)) throw new IllegalArgumentException("Tabela fora do inspetor: " + name);
        List<String> cols = jdbc.queryForList(
                "select column_name from information_schema.columns where table_name = ? order by ordinal_position", String.class, name);
        String order = cols.contains("created_at") ? " order by created_at desc"
                : cols.contains("id") && name.equals("timeline_events") ? " order by id desc" : "";
        List<Map<String, Object>> rows = jdbc.queryForList("select * from " + name + order + " limit " + Math.min(limit, 500));
        return Map.of("name", name, "columns", cols, "rows", rows);
    }

    // ---------------- release train ----------------
    @GetMapping("/release")
    public Map<String, Object> release() {
        Map<String, Object> m = new LinkedHashMap<>();
        Path p = Path.of(ciReportsDir, "last-run.json");
        try {
            m.put("pipeline", Files.exists(p) ? om.readTree(Files.readString(p).replace("\uFEFF", "")) : null);
        } catch (Exception e) {
            m.put("pipelineError", e.getMessage());
        }
        m.put("flags", flags.all());
        m.put("versions", jdbc.queryForList("""
                select checkout_version, count(*) as orders,
                       count(*) filter (where status in ('RESERVED','PAYMENT_PENDING','CREATED')) as in_flight
                from orders group by checkout_version order by checkout_version
                """));
        return m;
    }

    @GetMapping("/health")
    public ResponseEntity<Map<String, Object>> health() {
        return ResponseEntity.ok(Map.of("lab", true));
    }
}
