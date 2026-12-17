package br.com.technapratica.fakepsp;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;
import java.security.MessageDigest;
import java.time.OffsetDateTime;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * NovaPay: um segundo PSP com um contrato DIFERENTE do PayFlow, de propósito. A camada anticorrupção do TechShop
 * existe para que nada disso vaze para o domínio:
 * <ul>
 *   <li>dinheiro como string decimal em um objeto ({"value": "100.00", "currency": "BRL"}), não centavos inteiros;</li>
 *   <li>idempotência pelo cabeçalho X-Request-Id; reuso com outro conteúdo → 409 (o PayFlow devolve 422);</li>
 *   <li>estados AUTHORIZED / REFUSED; recusa vem com HTTP 200 (o PayFlow usa 402);</li>
 *   <li>indisponibilidade como 429 + Retry-After (o PayFlow usa 503);</li>
 *   <li>listas paginadas {"data": [...], "has_more": false};</li>
 *   <li>estorno em /payments/{id}/refunds; webhooks com outro envelope e outra assinatura.</li>
 * </ul>
 * O armazenamento e o painel de falhas são os mesmos do PayFlow (coluna provider = 'novapay').
 */
@RestController
@RequestMapping("/novapay/v2")
public class NovaPayController {
    private static final Logger log = LoggerFactory.getLogger(NovaPayController.class);
    private static final String P = "novapay";

    private final JdbcTemplate jdbc;
    private final PspSettings settings;
    private final Webhooks webhooks;

    public NovaPayController(JdbcTemplate jdbc, PspSettings settings, Webhooks webhooks) {
        this.jdbc = jdbc;
        this.settings = settings;
        this.webhooks = webhooks;
    }

    @PostMapping("/payments")
    @SuppressWarnings("unchecked")
    public ResponseEntity<Object> create(@RequestHeader(value = "X-Request-Id", required = false) String requestId,
                                         @RequestBody Map<String, Object> body) throws InterruptedException {
        String order = String.valueOf(body.get("merchant_order"));
        Map<String, Object> payer = (Map<String, Object>) body.getOrDefault("payer", Map.of());
        Map<String, Object> amount = (Map<String, Object>) body.get("amount");
        if (amount == null || amount.get("value") == null) return error(400, "INVALID_AMOUNT", "amount.value é obrigatório");
        long cents;
        try {
            cents = new BigDecimal(String.valueOf(amount.get("value"))).movePointRight(2).longValueExact();
        } catch (ArithmeticException | NumberFormatException e) {
            return error(400, "INVALID_AMOUNT", "amount.value deve ter no máximo 2 casas decimais");
        }
        String currency = String.valueOf(amount.getOrDefault("currency", "BRL"));
        String customer = String.valueOf(payer.get("id"));
        String fingerprint = sha256(order + "|" + cents + "|" + currency + "|" + customer);

        if (requestId != null) {
            List<Map<String, Object>> existing = jdbc.queryForList(
                    "select * from charges where provider = 'novapay' and idempotency_key = ?", requestId);
            if (!existing.isEmpty()) return replay(existing.get(0), fingerprint);
        }
        String mode = settings.consume("chargeMode", "chargeModeOnce");
        if ("UNAVAILABLE".equals(mode)) {
            log.info("NovaPay limitando requisições: pagamento de {} recusado sem processar", order);
            return ResponseEntity.status(429).header("Retry-After", "1")
                    .body(Map.of("error", Map.of("code", "RATE_LIMITED", "message", "Too many requests, retry later")));
        }
        String id = "np_pay_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        String status = "DECLINE".equals(mode) ? "DECLINED" : "APPROVED";
        try {
            jdbc.update("""
                    insert into charges(id, idempotency_key, fingerprint, reference, customer, amount_cents, currency, status, description, provider)
                    values (?,?,?,?,?,?,?,?,?, 'novapay')
                    """, id, requestId, fingerprint, order, customer, cents, currency, status, body.get("statement_descriptor"));
        } catch (DuplicateKeyException e) {
            return replay(jdbc.queryForList("select * from charges where provider = 'novapay' and idempotency_key = ?", requestId).get(0),
                    fingerprint);
        }
        Map<String, Object> charge = jdbc.queryForMap("select * from charges where id = ?", id);
        log.info("NovaPay pagamento {} {} para {} ({}) modo={}", id, status, order, money(cents, currency), mode);
        webhooks.chargeProcessed(charge);

        if ("DELAY".equals(mode)) Thread.sleep(Long.parseLong(settings.get("delayMs")));
        if ("DROP".equals(mode)) Thread.sleep(Long.parseLong(settings.get("dropHoldMs")));
        // Recusa também é 200: o resultado está no campo state, não no status HTTP.
        return ResponseEntity.status("APPROVED".equals(status) ? 201 : 200).body(paymentView(charge));
    }

    private ResponseEntity<Object> replay(Map<String, Object> charge, String fingerprint) {
        if (!fingerprint.equals(charge.get("fingerprint"))) {
            return error(409, "REQUEST_ID_CONFLICT", "X-Request-Id already used with a different payload");
        }
        log.info("NovaPay replay do pagamento {} pelo X-Request-Id", charge.get("id"));
        return ResponseEntity.ok().header("X-Idempotent-Replay", "true").body(paymentView(charge));
    }

    @GetMapping("/payments")
    public Map<String, Object> payments(@RequestParam(value = "merchant_order", required = false) String order) {
        List<Map<String, Object>> rows = order == null
                ? jdbc.queryForList("select * from charges where provider = 'novapay' order by created_at")
                : jdbc.queryForList("select * from charges where provider = 'novapay' and reference = ? order by created_at", order);
        return Map.of("data", rows.stream().map(NovaPayController::paymentView).toList(), "has_more", false);
    }

    @PostMapping("/payments/{paymentId}/refunds")
    @SuppressWarnings("unchecked")
    public ResponseEntity<Object> refund(@PathVariable String paymentId,
                                         @RequestHeader(value = "X-Request-Id", required = false) String requestId,
                                         @RequestBody Map<String, Object> body) throws InterruptedException {
        if (requestId != null) {
            List<Map<String, Object>> existing = jdbc.queryForList(
                    "select * from refunds where provider = 'novapay' and idempotency_key = ?", requestId);
            if (!existing.isEmpty()) {
                Map<String, Object> ch = jdbc.queryForMap("select * from charges where id = ?", existing.get(0).get("charge_id"));
                return ResponseEntity.ok().header("X-Idempotent-Replay", "true").body(refundView(existing.get(0), ch));
            }
        }
        String mode = settings.consume("refundMode", "refundModeOnce");
        if ("UNAVAILABLE".equals(mode)) {
            return ResponseEntity.status(429).header("Retry-After", "1")
                    .body(Map.of("error", Map.of("code", "RATE_LIMITED", "message", "Too many requests, retry later")));
        }
        List<Map<String, Object>> charges = jdbc.queryForList("select * from charges where provider = 'novapay' and id = ?", paymentId);
        if (charges.isEmpty()) return error(404, "PAYMENT_NOT_FOUND", "No such payment: " + paymentId);
        Map<String, Object> charge = charges.get(0);
        Map<String, Object> amount = (Map<String, Object>) body.get("amount");
        long cents = amount == null
                ? ((Number) charge.get("amount_cents")).longValue() - ((Number) charge.get("refunded_cents")).longValue()
                : new BigDecimal(String.valueOf(amount.get("value"))).movePointRight(2).longValueExact();
        long refunded = ((Number) charge.get("refunded_cents")).longValue();
        if (refunded + cents > ((Number) charge.get("amount_cents")).longValue()) {
            return error(400, "REFUND_EXCEEDS_PAYMENT", "Refund amount exceeds the remaining balance");
        }
        String id = "np_ref_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        try {
            jdbc.update("insert into refunds(id, idempotency_key, charge_id, amount_cents, status, provider) values (?,?,?,?, 'SUCCEEDED', 'novapay')",
                    id, requestId, paymentId, cents);
        } catch (DuplicateKeyException e) {
            Map<String, Object> r = jdbc.queryForList("select * from refunds where provider = 'novapay' and idempotency_key = ?", requestId).get(0);
            return ResponseEntity.ok().header("X-Idempotent-Replay", "true").body(refundView(r, charge));
        }
        jdbc.update("update charges set refunded_cents = refunded_cents + ? where id = ?", cents, paymentId);
        Map<String, Object> refund = jdbc.queryForMap("select * from refunds where id = ?", id);
        log.info("NovaPay estorno {} do pagamento {} ({}) modo={}", id, paymentId, money(cents, (String) charge.get("currency")), mode);
        webhooks.refundProcessed(refund, jdbc.queryForMap("select * from charges where id = ?", paymentId));
        if ("TIMEOUT".equals(mode)) Thread.sleep(Long.parseLong(settings.get("dropHoldMs")));
        return ResponseEntity.status(201).body(refundView(refund, charge));
    }

    @GetMapping("/refunds")
    public Map<String, Object> refunds() {
        List<Map<String, Object>> rows = jdbc.queryForList("""
                select r.*, c.currency as charge_currency, c.reference as charge_reference from refunds r
                join charges c on c.id = r.charge_id where r.provider = 'novapay' order by r.created_at
                """);
        return Map.of("data", rows.stream().map(r -> refundView(r, Map.of("currency", r.get("charge_currency"),
                "reference", r.get("charge_reference")))).toList(), "has_more", false);
    }

    static Map<String, Object> paymentView(Map<String, Object> c) {
        String currency = String.valueOf(c.get("currency")).trim();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("payment_id", c.get("id"));
        m.put("merchant_order", c.get("reference"));
        m.put("payer", Map.of("id", String.valueOf(c.get("customer"))));
        m.put("amount", money(((Number) c.get("amount_cents")).longValue(), currency));
        m.put("refunded_amount", money(((Number) c.get("refunded_cents")).longValue(), currency));
        m.put("state", "APPROVED".equals(c.get("status")) ? "AUTHORIZED" : "REFUSED");
        m.put("request_id", c.get("idempotency_key"));
        m.put("created_at", iso(c.get("created_at")));
        return m;
    }

    static Map<String, Object> refundView(Map<String, Object> r, Map<String, Object> charge) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("refund_id", r.get("id"));
        m.put("payment_id", r.get("charge_id"));
        m.put("merchant_order", charge.get("reference"));
        m.put("amount", money(((Number) r.get("amount_cents")).longValue(), String.valueOf(charge.get("currency")).trim()));
        m.put("state", "SUCCEEDED".equals(r.get("status")) ? "COMPLETED" : "FAILED");
        m.put("request_id", r.get("idempotency_key"));
        m.put("created_at", iso(r.get("created_at")));
        return m;
    }

    static Map<String, Object> money(long cents, String currency) {
        return Map.of("value", BigDecimal.valueOf(cents, 2).toPlainString(), "currency", currency);
    }

    private static String iso(Object ts) {
        if (ts instanceof java.sql.Timestamp t) return t.toInstant().toString();
        if (ts instanceof OffsetDateTime o) return o.toInstant().toString();
        return String.valueOf(ts);
    }

    private static ResponseEntity<Object> error(int status, String code, String message) {
        return ResponseEntity.status(status).body(Map.of("error", Map.of("code", code, "message", message)));
    }

    private static String sha256(String v) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(v.getBytes()));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
