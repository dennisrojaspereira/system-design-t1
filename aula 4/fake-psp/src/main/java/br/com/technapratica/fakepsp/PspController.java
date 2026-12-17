package br.com.technapratica.fakepsp;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * API "pública" do PSP PayFlow (/v1). O NovaPay, outro provedor com outro contrato, está em {@link NovaPayController}.
 * Os dois gravam nas mesmas tabelas, separados pela coluna provider. Idempotency-Key: a mesma chave devolve a MESMA cobrança (replayed=true),
 * nunca cria outra. Mesma chave com conteúdo diferente → 422.
 */
@RestController
public class PspController {
    private static final Logger log = LoggerFactory.getLogger(PspController.class);

    private final JdbcTemplate jdbc;
    private final PspSettings settings;
    private final Webhooks webhooks;

    public PspController(JdbcTemplate jdbc, PspSettings settings, Webhooks webhooks) {
        this.jdbc = jdbc;
        this.settings = settings;
        this.webhooks = webhooks;
    }

    @PostMapping("/v1/charges")
    public ResponseEntity<Object> charge(@RequestHeader(value = "Idempotency-Key", required = false) String key,
                                         @RequestBody Map<String, Object> body) throws InterruptedException {
        String reference = String.valueOf(body.get("reference"));
        long amount = ((Number) body.get("amountCents")).longValue();
        String currency = String.valueOf(body.getOrDefault("currency", "BRL"));
        String customer = String.valueOf(body.get("customer"));
        String fingerprint = sha256(reference + "|" + amount + "|" + currency + "|" + customer);

        if (key != null) {
            List<Map<String, Object>> existing = jdbc.queryForList("select * from charges where idempotency_key = ? and provider = 'payflow'", key);
            if (!existing.isEmpty()) return replay(existing.get(0), fingerprint);
        }
        String mode = settings.consume("chargeMode", "chargeModeOnce");
        if ("UNAVAILABLE".equals(mode)) {
            log.info("PSP indisponível: cobrança de {} recusada sem processar", reference);
            return ResponseEntity.status(503).body(Map.of("error", "SERVICE_UNAVAILABLE", "message", "PSP temporariamente indisponível"));
        }
        String id = "ch_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        String status = "DECLINE".equals(mode) ? "DECLINED" : "APPROVED";
        try {
            jdbc.update("""
                    insert into charges(id, idempotency_key, fingerprint, reference, customer, amount_cents, currency, status, description, provider)
                    values (?,?,?,?,?,?,?,?,?, 'payflow')
                    """, id, key, fingerprint, reference, customer, amount, currency, status, body.get("description"));
        } catch (DuplicateKeyException e) {
            // Duas requisições com a mesma chave ao mesmo tempo: a UNIQUE decide, a segunda devolve a primeira.
            return replay(jdbc.queryForList("select * from charges where idempotency_key = ? and provider = 'payflow'", key).get(0), fingerprint);
        }
        Map<String, Object> charge = jdbc.queryForMap("select * from charges where id = ?", id);
        log.info("cobrança {} {} para {} ({} centavos) modo={}", id, status, reference, amount, mode);
        webhooks.chargeProcessed(charge);

        if ("DELAY".equals(mode)) Thread.sleep(Long.parseLong(settings.get("delayMs")));
        if ("DROP".equals(mode)) Thread.sleep(Long.parseLong(settings.get("dropHoldMs")));
        return ResponseEntity.status("APPROVED".equals(status) ? 200 : 402).body(view(charge, false));
    }

    private ResponseEntity<Object> replay(Map<String, Object> charge, String fingerprint) {
        if (!fingerprint.equals(charge.get("fingerprint"))) {
            return ResponseEntity.status(422).body(Map.of("error", "IDEMPOTENCY_KEY_REUSED",
                    "message", "Idempotency-Key já usada com outro conteúdo"));
        }
        log.info("replay da cobrança {} pela Idempotency-Key", charge.get("id"));
        return ResponseEntity.status("APPROVED".equals(charge.get("status")) ? 200 : 402).header("Idempotent-Replayed", "true")
                .body(view(charge, true));
    }

    @GetMapping("/v1/charges")
    public List<Map<String, Object>> charges(@RequestParam(required = false) String reference) {
        List<Map<String, Object>> rows = reference == null
                ? jdbc.queryForList("select * from charges where provider = 'payflow' order by created_at")
                : jdbc.queryForList("select * from charges where provider = 'payflow' and reference = ? order by created_at", reference);
        return rows.stream().map(r -> view(r, false)).toList();
    }

    @PostMapping("/v1/refunds")
    public ResponseEntity<Object> refund(@RequestHeader(value = "Idempotency-Key", required = false) String key,
                                         @RequestBody Map<String, Object> body) throws InterruptedException {
        String chargeId = String.valueOf(body.get("chargeId"));
        long amount = ((Number) body.get("amountCents")).longValue();
        if (key != null) {
            List<Map<String, Object>> existing = jdbc.queryForList("select * from refunds where idempotency_key = ? and provider = 'payflow'", key);
            if (!existing.isEmpty()) {
                log.info("replay do estorno {} pela Idempotency-Key", existing.get(0).get("id"));
                return ResponseEntity.ok().header("Idempotent-Replayed", "true").body(refundView(existing.get(0), true));
            }
        }
        String mode = settings.consume("refundMode", "refundModeOnce");
        if ("UNAVAILABLE".equals(mode)) return ResponseEntity.status(503).body(Map.of("error", "SERVICE_UNAVAILABLE"));
        List<Map<String, Object>> charges = jdbc.queryForList("select * from charges where id = ? and provider = 'payflow'", chargeId);
        if (charges.isEmpty()) return ResponseEntity.status(404).body(Map.of("error", "CHARGE_NOT_FOUND"));
        Map<String, Object> charge = charges.get(0);
        long refunded = ((Number) charge.get("refunded_cents")).longValue();
        if (refunded + amount > ((Number) charge.get("amount_cents")).longValue()) {
            return ResponseEntity.status(422).body(Map.of("error", "AMOUNT_EXCEEDS_CHARGE", "message", "Estorno maior que o valor cobrado"));
        }
        String id = "rf_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        try {
            jdbc.update("insert into refunds(id, idempotency_key, charge_id, amount_cents, status, provider) values (?,?,?,?, 'SUCCEEDED', 'payflow')",
                    id, key, chargeId, amount);
        } catch (DuplicateKeyException e) {
            return ResponseEntity.ok().header("Idempotent-Replayed", "true")
                    .body(refundView(jdbc.queryForList("select * from refunds where idempotency_key = ? and provider = 'payflow'", key).get(0), true));
        }
        jdbc.update("update charges set refunded_cents = refunded_cents + ? where id = ?", amount, chargeId);
        Map<String, Object> refund = jdbc.queryForMap("select * from refunds where id = ?", id);
        log.info("estorno {} da cobrança {} ({} centavos) modo={}", id, chargeId, amount, mode);
        webhooks.refundProcessed(refund, charge);
        if ("TIMEOUT".equals(mode)) Thread.sleep(Long.parseLong(settings.get("dropHoldMs")));
        return ResponseEntity.ok(refundView(refund, false));
    }

    @GetMapping("/v1/refunds")
    public List<Map<String, Object>> refunds(@RequestParam(required = false) String chargeId) {
        List<Map<String, Object>> rows = chargeId == null
                ? jdbc.queryForList("select * from refunds where provider = 'payflow' order by created_at")
                : jdbc.queryForList("select * from refunds where provider = 'payflow' and charge_id = ? order by created_at", chargeId);
        return rows.stream().map(r -> refundView(r, false)).toList();
    }

    static Map<String, Object> view(Map<String, Object> c, boolean replayed) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", c.get("id"));
        m.put("reference", c.get("reference"));
        m.put("customer", c.get("customer"));
        m.put("amountCents", c.get("amount_cents"));
        m.put("currency", c.get("currency"));
        m.put("status", c.get("status"));
        m.put("refundedCents", c.get("refunded_cents"));
        m.put("idempotencyKey", c.get("idempotency_key"));
        m.put("createdAt", String.valueOf(c.get("created_at")));
        m.put("replayed", replayed);
        return m;
    }

    static Map<String, Object> refundView(Map<String, Object> r, boolean replayed) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", r.get("id"));
        m.put("chargeId", r.get("charge_id"));
        m.put("amountCents", r.get("amount_cents"));
        m.put("status", r.get("status"));
        m.put("idempotencyKey", r.get("idempotency_key"));
        m.put("createdAt", String.valueOf(r.get("created_at")));
        m.put("replayed", replayed);
        return m;
    }

    private static String sha256(String v) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(v.getBytes()));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
