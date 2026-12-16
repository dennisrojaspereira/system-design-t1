package br.com.technapratica.techshop.support;

import br.com.technapratica.techshop.events.OutboxWorker;
import br.com.technapratica.techshop.lab.LabResetService;
import br.com.technapratica.techshop.lab.LabSettings;
import br.com.technapratica.techshop.lab.S;
import br.com.technapratica.techshop.shared.Hashing;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.kafka.KafkaContainer;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.function.BooleanSupplier;

/**
 * Base dos testes de integração: PostgreSQL e Kafka reais (Testcontainers, iniciados uma vez por JVM)
 * e um PSP em memória com falhas programáveis. Jobs agendados ficam desligados: o teste controla
 * quando a outbox publica e quando a reconciliação roda, o que torna os cenários determinísticos.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
public abstract class LabTestBase {

    protected static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:17-alpine")
            .withDatabaseName("techshop").withUsername("techshop").withPassword("techshop");
    protected static final KafkaContainer KAFKA = new KafkaContainer("apache/kafka:3.9.2");
    protected static final StubPsp PSP = new StubPsp();
    protected static final String SECRET = "whsec_techshop_lab_local";

    static {
        PG.start();
        KAFKA.start();
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url", PG::getJdbcUrl);
        r.add("spring.datasource.username", PG::getUsername);
        r.add("spring.datasource.password", PG::getPassword);
        r.add("spring.kafka.bootstrap-servers", KAFKA::getBootstrapServers);
        r.add("techshop.psp.base-url", PSP::baseUrl);
        r.add("techshop.jobs.enabled", () -> "false");
        r.add("techshop.kafka.enabled", () -> "true");
        r.add("techshop.lab.enabled", () -> "true");
        r.add("management.tracing.enabled", () -> "false");
        r.add("techshop.psp.webhook-secret", () -> SECRET);
    }

    @Autowired protected TestRestTemplate http;
    @Autowired protected LabResetService lab;
    @Autowired protected LabSettings settings;
    @Autowired protected OutboxWorker outbox;
    @Autowired protected JdbcTemplate jdbc;

    @BeforeEach
    void cleanLab() {
        PSP.reset();
        lab.reset(true);
        settings.set(S.PSP_TIMEOUT_MS, "600");
        settings.set(S.RECON_AUTO, "false");
    }

    // ---------------- chamadas HTTP ----------------
    protected ResponseEntity<Map<String, Object>> checkout(String customer, String sku, String key) {
        return post("/api/checkout", Map.of("customerId", customer, "sku", sku), key);
    }

    protected ResponseEntity<Map<String, Object>> pay(Object orderId, String key) {
        return post("/api/orders/" + orderId + "/pay", Map.of(), key);
    }

    protected ResponseEntity<Map<String, Object>> refund(Object orderId, String key) {
        return post("/api/orders/" + orderId + "/refund", Map.of(), key);
    }

    protected ResponseEntity<Map<String, Object>> post(String path, Object body, String key) {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        if (key != null) h.add("Idempotency-Key", key);
        return http.exchange(path, HttpMethod.POST, new HttpEntity<>(body, h), new ParameterizedTypeReference<>() {});
    }

    /** Envia um webhook assinado como o PSP faria (t=<epoch>,v1=HMAC-SHA256(t.body)). */
    protected ResponseEntity<Map<String, Object>> webhook(String eventId, String type, String reference, String chargeId,
                                                          long amountCents, String secret) {
        String body = """
                {"id":"%s","type":"%s","createdAt":"%s","data":{"reference":"%s","chargeId":"%s","amountCents":%d,"currency":"BRL"}}
                """.formatted(eventId, type, Instant.now(), reference, chargeId, amountCents).trim();
        String t = String.valueOf(Instant.now().getEpochSecond());
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        h.add("PSP-Signature", "t=" + t + ",v1=" + Hashing.hmacSha256(secret, t + "." + body));
        return http.exchange("/webhooks/psp", HttpMethod.POST, new HttpEntity<>(body, h), new ParameterizedTypeReference<>() {});
    }

    // ---------------- utilidades ----------------
    protected static String key(String prefix) {
        return prefix + "-" + UUID.randomUUID();
    }

    @SuppressWarnings("unchecked")
    protected static Map<String, Object> payment(ResponseEntity<Map<String, Object>> r) {
        return (Map<String, Object>) r.getBody().get("payment");
    }

    /** Publica toda a outbox no Kafka e espera os consumidores aplicarem os eventos. */
    protected void drainEvents(BooleanSupplier until) {
        await(Duration.ofSeconds(30), () -> {
            outbox.publishBatch();
            return outbox.pending() == 0 && until.getAsBoolean();
        });
    }

    protected long balance(String customer) {
        return jdbc.queryForObject("select balance_cents from wallets where customer_id = ?", Long.class, customer);
    }

    protected long held(String customer) {
        return jdbc.queryForObject("select held_cents from wallets where customer_id = ?", Long.class, customer);
    }

    protected long merchant() {
        return jdbc.queryForObject("select balance_cents from accounts where code = 'merchant:techshop'", Long.class);
    }

    protected long ledgerImbalance() {
        return jdbc.queryForObject("""
                select coalesce(sum(case when direction = 'DEBIT' then amount_cents else -amount_cents end), 0) from ledger_entries
                """, Long.class);
    }

    protected static void await(Duration timeout, BooleanSupplier condition) {
        Instant end = Instant.now().plus(timeout);
        while (Instant.now().isBefore(end)) {
            if (condition.getAsBoolean()) return;
            try {
                Thread.sleep(200);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
        throw new AssertionError("Condição não satisfeita em " + timeout);
    }
}
