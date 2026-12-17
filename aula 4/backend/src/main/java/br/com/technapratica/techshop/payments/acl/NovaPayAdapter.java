package br.com.technapratica.techshop.payments.acl;

import br.com.technapratica.techshop.lab.LabSettings;
import br.com.technapratica.techshop.payments.PspExceptions;
import br.com.technapratica.techshop.shared.Correlation;
import br.com.technapratica.techshop.shared.Hashing;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.util.StreamUtils;
import org.springframework.web.client.RestClient;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Adaptador do NovaPay (/novapay/v2). Aqui está o trabalho da camada anticorrupção:
 * <pre>
 *  NovaPay                                   TechShop (domínio)
 *  amount {"value": "100.00", "currency"}  → amountCents 10000 (BigDecimal exato; 3 casas = erro)
 *  X-Request-Id                            ← Idempotency-Key do Payment Intent
 *  state AUTHORIZED / REFUSED              → APPROVED / DECLINED
 *  HTTP 200 + REFUSED                      → recusa financeira (o PayFlow usa 402)
 *  HTTP 429 + Retry-After                  → PspExceptions.Unavailable (nada processado)
 *  HTTP 409 REQUEST_ID_CONFLICT            → PspExceptions.Rejected
 *  {"data": [...], "has_more"}             → List
 *  payment.authorized / refund.completed   → PAYMENT_SUCCEEDED / REFUND_SUCCEEDED
 *  X-NovaPay-Signature sha256=base64(...)  → webhook verificado
 * </pre>
 */
@Component
public class NovaPayAdapter extends HttpPspSupport implements PspAdapter {

    private final ObjectMapper om;
    private final String secret;

    public NovaPayAdapter(RestClient.Builder builder, ObjectMapper om, LabSettings settings,
                          @Value("${techshop.psp.novapay-base-url:${techshop.psp.base-url}/novapay/v2}") String baseUrl,
                          @Value("${techshop.psp.novapay-webhook-secret}") String secret) {
        super(builder, settings, baseUrl);
        this.om = om;
        this.secret = secret;
    }

    @Override
    public String provider() {
        return "novapay";
    }

    @Override
    public String displayName() {
        return "NovaPay";
    }

    @Override
    public GatewayCharge charge(String idempotencyKey, ChargeRequest r) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("merchant_order", r.reference());
        body.put("payer", Map.of("id", r.customer()));
        body.put("amount", money(r.amountCents(), r.currency()));
        body.put("statement_descriptor", "TECHSHOP");
        return call(() -> paymentClient().post().uri("/payments")
                .header("X-Request-Id", idempotencyKey)
                .header(Correlation.HEADER, Correlation.currentOrNew())
                .body(body)
                .exchange((req, res) -> {
                    int s = res.getStatusCode().value();
                    String text = StreamUtils.copyToString(res.getBody(), StandardCharsets.UTF_8);
                    if (s == 200 || s == 201) {
                        boolean replayed = "true".equalsIgnoreCase(res.getHeaders().getFirst("X-Idempotent-Replay"));
                        GatewayCharge c = toCharge(om.readTree(text), replayed);
                        if (!c.approved() && !GatewayCharge.DECLINED.equals(c.status())) {
                            // Estado intermediário: o resultado financeiro ainda é desconhecido, igual a um timeout.
                            throw new PspExceptions.Timeout("NovaPay respondeu estado " + c.status());
                        }
                        return c;
                    }
                    throw error("NovaPay", s, text, res.getHeaders().getFirst("Retry-After"));
                }));
    }

    @Override
    public GatewayRefund refund(String idempotencyKey, String chargeId, long amountCents, String currency) {
        return call(() -> paymentClient().post().uri("/payments/{id}/refunds", chargeId)
                .header("X-Request-Id", idempotencyKey)
                .header(Correlation.HEADER, Correlation.currentOrNew())
                .body(Map.of("amount", money(amountCents, currency)))
                .exchange((req, res) -> {
                    int s = res.getStatusCode().value();
                    String text = StreamUtils.copyToString(res.getBody(), StandardCharsets.UTF_8);
                    if (s == 200 || s == 201) {
                        boolean replayed = "true".equalsIgnoreCase(res.getHeaders().getFirst("X-Idempotent-Replay"));
                        return toRefund(om.readTree(text), replayed);
                    }
                    throw error("NovaPay", s, text, res.getHeaders().getFirst("Retry-After"));
                }));
    }

    @Override
    public List<GatewayCharge> chargesByReference(String reference) {
        return list("/payments?merchant_order=" + reference).stream().map(n -> toCharge(n, false)).toList();
    }

    @Override
    public List<GatewayCharge> allCharges() {
        return list("/payments").stream().map(n -> toCharge(n, false)).toList();
    }

    @Override
    public List<GatewayRefund> allRefunds() {
        return list("/refunds").stream().map(n -> toRefund(n, false)).toList();
    }

    /** X-NovaPay-Timestamp (epoch ms) + X-NovaPay-Signature: sha256=base64(HMAC_SHA256(segredo, ts + ":" + corpo)). */
    @Override
    public InboundWebhook verifyWebhook(String rawBody, Map<String, String> headers) {
        String ts = headers.get("x-novapay-timestamp");
        String sig = headers.get("x-novapay-signature");
        if (ts == null || sig == null || !sig.startsWith("sha256=")
                || !Hashing.constantTimeEquals(sign(secret, ts, rawBody), sig.substring("sha256=".length()))) {
            throw new InboundWebhook.Rejected(401, "INVALID_SIGNATURE", "Assinatura NovaPay inválida: corpo alterado ou segredo errado");
        }
        long ageMs;
        try {
            ageMs = Math.abs(Instant.now().toEpochMilli() - Long.parseLong(ts));
        } catch (NumberFormatException e) {
            throw new InboundWebhook.Rejected(401, "INVALID_SIGNATURE", "X-NovaPay-Timestamp inválido");
        }
        if (ageMs > 300_000) throw new InboundWebhook.Rejected(401, "EXPIRED_SIGNATURE", "Assinatura fora da janela de 5 minutos (replay?)");

        JsonNode ev = PayFlowAdapter.parse(om, rawBody);
        String topic = ev.path("topic").asText();
        JsonNode res = ev.path("resource");
        InboundWebhook.Kind kind = switch (topic) {
            case "payment.authorized" -> InboundWebhook.Kind.PAYMENT_SUCCEEDED;
            case "payment.refused" -> InboundWebhook.Kind.PAYMENT_FAILED;
            case "payment.pending" -> InboundWebhook.Kind.PAYMENT_PROCESSING;
            case "refund.completed" -> InboundWebhook.Kind.REFUND_SUCCEEDED;
            default -> InboundWebhook.Kind.UNKNOWN;
        };
        long cents;
        try {
            cents = toCents(res.path("amount").path("value").asText(null));
        } catch (IllegalArgumentException e) {
            throw new InboundWebhook.Rejected(422, "AMOUNT_MISMATCH", "Valor inválido no webhook NovaPay: " + e.getMessage());
        }
        return new InboundWebhook(provider(), ev.path("event_id").asText(), kind, topic, res.path("merchant_order").asText(null),
                res.path("payment_id").asText(null), res.path("refund_id").asText(null),
                cents, res.path("amount").path("currency").asText(""));
    }

    // ---------------------------------------------------------------- tradução

    /** "100.00" → 10000. Sem arredondamento: mais de 2 casas é erro, não "quase igual". */
    public static long toCents(String value) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException("valor ausente");
        try {
            return new BigDecimal(value).movePointRight(2).longValueExact();
        } catch (ArithmeticException | NumberFormatException e) {
            throw new IllegalArgumentException("valor não representável em centavos: " + value);
        }
    }

    public static Map<String, Object> money(long cents, String currency) {
        return Map.of("value", BigDecimal.valueOf(cents, 2).toPlainString(), "currency", currency);
    }

    static String mapState(String state) {
        return switch (state) {
            case "AUTHORIZED" -> GatewayCharge.APPROVED;
            case "REFUSED" -> GatewayCharge.DECLINED;
            default -> "PENDING";
        };
    }

    public static String sign(String secret, String ts, String body) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return Base64.getEncoder().encodeToString(mac.doFinal((ts + ":" + body).getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private GatewayCharge toCharge(JsonNode n, boolean replayed) {
        JsonNode amount = n.path("amount");
        return new GatewayCharge(provider(), n.path("payment_id").asText(), n.path("merchant_order").asText(null),
                n.path("payer").path("id").asText(null), toCents(amount.path("value").asText()), amount.path("currency").asText(),
                mapState(n.path("state").asText()), n.path("request_id").asText(null), n.path("created_at").asText(null),
                replayed, n.path("refunded_amount").isMissingNode() ? 0 : toCents(n.path("refunded_amount").path("value").asText("0")));
    }

    private GatewayRefund toRefund(JsonNode n, boolean replayed) {
        return new GatewayRefund(provider(), n.path("refund_id").asText(), n.path("payment_id").asText(),
                toCents(n.path("amount").path("value").asText()),
                "COMPLETED".equals(n.path("state").asText()) ? "SUCCEEDED" : "FAILED",
                n.path("request_id").asText(null), n.path("created_at").asText(null), replayed);
    }

    private List<JsonNode> list(String uri) {
        return call(() -> queryClient.get().uri(uri).header(Correlation.HEADER, Correlation.currentOrNew())
                .exchange((req, res) -> {
                    int s = res.getStatusCode().value();
                    String text = StreamUtils.copyToString(res.getBody(), StandardCharsets.UTF_8);
                    if (s >= 400) throw error("NovaPay", s, text, null);
                    List<JsonNode> out = new ArrayList<>();
                    om.readTree(text).path("data").forEach(out::add);
                    return out;
                }));
    }

    private static RuntimeException error(String name, int s, String text, String retryAfter) {
        if (s == 429) return new PspExceptions.Unavailable(name + " HTTP 429 (limite de requisições, Retry-After " + retryAfter + " s)");
        if (s >= 500) return new PspExceptions.Unavailable(name + " HTTP " + s);
        return new PspExceptions.Rejected(name + " HTTP " + s + ": " + text);
    }
}
