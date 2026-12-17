package br.com.technapratica.fakepsp;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Entrega de webhooks assinados. Cada provedor tem o seu formato:
 * <ul>
 *   <li>PayFlow: cabeçalho PSP-Signature: t=&lt;epoch s&gt;,v1=hex(HMAC_SHA256(segredo, t + "." + corpo)); evento {id, type, data}.</li>
 *   <li>NovaPay: X-NovaPay-Timestamp (epoch ms) + X-NovaPay-Signature: sha256=base64(HMAC_SHA256(segredo, ts + ":" + corpo));
 *       evento {event_id, topic, occurred_at, resource} com valores decimais em string.</li>
 * </ul>
 * Falha de entrega (5xx ou rede) → até 3 novas tentativas. É assim que PSPs reais criam duplicatas.
 */
@Component
public class Webhooks {
    private static final Logger log = LoggerFactory.getLogger(Webhooks.class);

    private final JdbcTemplate jdbc;
    private final ObjectMapper om;
    private final PspSettings settings;
    private final String url;
    private final String secret;
    private final String novaUrl;
    private final String novaSecret;
    private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(2)).build();
    private final ScheduledExecutorService scheduler = Executors.newScheduledThreadPool(6);

    public Webhooks(JdbcTemplate jdbc, ObjectMapper om, PspSettings settings,
                    @Value("${psp.webhook-url}") String url, @Value("${psp.webhook-secret}") String secret,
                    @Value("${psp.novapay.webhook-url}") String novaUrl, @Value("${psp.novapay.webhook-secret}") String novaSecret) {
        this.jdbc = jdbc;
        this.om = om;
        this.settings = settings;
        this.url = url;
        this.secret = secret;
        this.novaUrl = novaUrl;
        this.novaSecret = novaSecret;
    }

    public void chargeProcessed(Map<String, Object> charge) {
        if ("novapay".equals(charge.get("provider"))) {
            String topic = "APPROVED".equals(charge.get("status")) ? "payment.authorized" : "payment.refused";
            dispatch("novapay", topic, (String) charge.get("reference"), (String) charge.get("id"), NovaPayController.paymentView(charge), true);
            return;
        }
        String type = "APPROVED".equals(charge.get("status")) ? "charge.succeeded" : "charge.failed";
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("chargeId", charge.get("id"));
        data.put("reference", charge.get("reference"));
        data.put("amountCents", charge.get("amount_cents"));
        data.put("currency", charge.get("currency"));
        data.put("status", charge.get("status"));
        dispatch("payflow", type, (String) charge.get("reference"), (String) charge.get("id"), data, true);
    }

    public void refundProcessed(Map<String, Object> refund, Map<String, Object> charge) {
        if ("novapay".equals(charge.get("provider"))) {
            dispatch("novapay", "refund.completed", (String) charge.get("reference"), (String) charge.get("id"),
                    NovaPayController.refundView(refund, charge), false);
            return;
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("chargeId", charge.get("id"));
        data.put("refundId", refund.get("id"));
        data.put("reference", charge.get("reference"));
        data.put("amountCents", refund.get("amount_cents"));
        data.put("currency", charge.get("currency"));
        data.put("status", "SUCCEEDED");
        dispatch("payflow", "refund.succeeded", (String) charge.get("reference"), (String) charge.get("id"), data, false);
    }

    private void dispatch(String provider, String type, String reference, String chargeId, Map<String, Object> data, boolean isCharge) {
        String mode = settings.get("webhookMode");
        long delay = Long.parseLong(settings.get("webhookDelayMs"));
        String id = create(provider, type, reference, chargeId, data, "DROP".equals(mode) ? "DROPPED" : "SCHEDULED");
        switch (mode) {
            case "DROP" -> log.info("webhook {} {} descartado (modo DROP)", type, id);
            case "DUPLICATE" -> {
                schedule(id, delay);
                schedule(id, delay);   // mesma entrega, ao mesmo tempo
            }
            case "DELAY" -> schedule(id, Math.max(delay, 8000));
            case "OUT_OF_ORDER" -> {
                schedule(id, delay);
                if (isCharge) {
                    Map<String, Object> processing = new LinkedHashMap<>(data);
                    boolean nova = "novapay".equals(provider);
                    processing.put(nova ? "state" : "status", nova ? "PENDING" : "PROCESSING");
                    String pid = create(provider, nova ? "payment.pending" : "charge.processing", reference, chargeId, processing, "SCHEDULED");
                    schedule(pid, delay + 1500);   // o evento ANTERIOR chega DEPOIS
                }
            }
            default -> schedule(id, delay);
        }
    }

    private String create(String provider, String type, String reference, String chargeId, Map<String, Object> data, String status) {
        boolean nova = "novapay".equals(provider);
        String id = (nova ? "nev_" : "evt_") + UUID.randomUUID().toString().replace("-", "").substring(0, 14);
        Map<String, Object> ev = new LinkedHashMap<>();
        if (nova) {
            ev.put("event_id", id);
            ev.put("topic", type);
            ev.put("occurred_at", Instant.now().toEpochMilli());
            ev.put("resource", data);
        } else {
            ev.put("id", id);
            ev.put("type", type);
            ev.put("created", Instant.now().toString());
            ev.put("data", data);
        }
        try {
            jdbc.update("insert into webhook_events(id, type, reference, charge_id, payload, status, provider) values (?,?,?,?,?,?,?)",
                    id, type, reference, chargeId, om.writeValueAsString(ev), status, provider);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        return id;
    }

    public void schedule(String eventId, long delayMs) {
        scheduler.schedule(() -> deliver(eventId, null, 0), delayMs, TimeUnit.MILLISECONDS);
    }

    /** tamper: null = normal · "signature" = corpo alterado com assinatura antiga · "amount" = valor alterado e assinado. */
    public Map<String, Object> deliver(String eventId, String tamper, int attempt) {
        List<Map<String, Object>> rows = jdbc.queryForList("select payload, provider from webhook_events where id = ?", eventId);
        if (rows.isEmpty()) throw new IllegalArgumentException("Evento não encontrado: " + eventId);
        String body = (String) rows.get(0).get("payload");
        boolean nova = "novapay".equals(rows.get(0).get("provider"));
        String t = nova ? String.valueOf(Instant.now().toEpochMilli()) : String.valueOf(Instant.now().getEpochSecond());
        String signature = nova ? signNova(novaSecret, t, body) : sign(t, body);
        if (tamper != null) {
            body = nova ? body.replaceFirst("\"value\":\"[0-9.]+\"", "\"value\":\"0.01\"")
                        : body.replaceFirst("\"amountCents\":(\\d+)", "\"amountCents\":1");
            if ("amount".equals(tamper)) signature = nova ? signNova(novaSecret, t, body) : sign(t, body);
        }
        int status;
        String error = null;
        try {
            HttpRequest.Builder rb = HttpRequest.newBuilder(URI.create(nova ? novaUrl : url)).timeout(Duration.ofSeconds(10))
                    .header("Content-Type", "application/json");
            if (nova) rb.header("X-NovaPay-Timestamp", t).header("X-NovaPay-Signature", "sha256=" + signature);
            else rb.header("PSP-Signature", "t=" + t + ",v1=" + signature);
            HttpRequest req = rb.POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8)).build();
            HttpResponse<String> res = http.send(req, HttpResponse.BodyHandlers.ofString());
            status = res.statusCode();
            if (status >= 300) error = res.body();
        } catch (Exception e) {
            status = 0;
            error = e.getClass().getSimpleName() + ": " + e.getMessage();
        }
        jdbc.update("""
                update webhook_events set deliveries = deliveries + 1, last_http = ?, last_error = ?,
                       status = case when ? between 200 and 299 then 'DELIVERED' else 'FAILED' end,
                       delivered_at = case when ? between 200 and 299 then now() else delivered_at end
                where id = ?
                """, status, error, status, status, eventId);
        log.info("webhook {} entregue: HTTP {} (tentativa {})", eventId, status, attempt + 1);
        if (tamper == null && (status == 0 || status >= 500) && attempt < 3) {
            scheduler.schedule(() -> deliver(eventId, null, attempt + 1), 2000L * (attempt + 1), TimeUnit.MILLISECONDS);
        }
        return Map.of("eventId", eventId, "httpStatus", status, "error", error == null ? "" : error);
    }

    private String sign(String t, String body) {
        return sign(secret, t, body);
    }

    /** Assinatura NovaPay: base64(HMAC-SHA256(segredo, timestamp_ms + ":" + corpo)). Outro formato, mesma ideia. */
    static String signNova(String secret, String ts, String body) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return Base64.getEncoder().encodeToString(mac.doFinal((ts + ":" + body).getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** Assinatura no formato do header PSP-Signature: v1 = HMAC-SHA256(segredo, t + "." + corpo) em hexadecimal. */
    static String sign(String secret, String t, String body) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal((t + "." + body).getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
