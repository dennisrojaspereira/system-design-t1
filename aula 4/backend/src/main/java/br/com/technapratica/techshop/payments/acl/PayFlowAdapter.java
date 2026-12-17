package br.com.technapratica.techshop.payments.acl;

import br.com.technapratica.techshop.lab.LabSettings;
import br.com.technapratica.techshop.payments.PspExceptions;
import br.com.technapratica.techshop.shared.Correlation;
import br.com.technapratica.techshop.shared.Hashing;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.util.StreamUtils;
import org.springframework.web.client.RestClient;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Adaptador do PayFlow (API /v1, o PSP original da aula). O contrato é parecido com o nosso modelo, mas mesmo assim
 * a tradução é explícita: o domínio nunca vê os DTOs do provedor.
 */
@Component
public class PayFlowAdapter extends HttpPspSupport implements PspAdapter {

    @JsonIgnoreProperties(ignoreUnknown = true)
    record PfCharge(String id, String reference, String customer, long amountCents, String currency, String status,
                    String idempotencyKey, String createdAt, boolean replayed, long refundedCents) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    record PfRefund(String id, String chargeId, long amountCents, String status, String idempotencyKey, String createdAt,
                    boolean replayed) {}

    private final ObjectMapper om;
    private final String secret;

    public PayFlowAdapter(RestClient.Builder builder, ObjectMapper om, LabSettings settings,
                          @Value("${techshop.psp.base-url}") String baseUrl,
                          @Value("${techshop.psp.webhook-secret}") String secret) {
        super(builder, settings, baseUrl);
        this.om = om;
        this.secret = secret;
    }

    @Override
    public String provider() {
        return "payflow";
    }

    @Override
    public String displayName() {
        return "PayFlow";
    }

    @Override
    public GatewayCharge charge(String idempotencyKey, ChargeRequest r) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("reference", r.reference());
        body.put("customer", r.customer());
        body.put("amountCents", r.amountCents());
        body.put("currency", r.currency());
        body.put("description", r.description());
        return call(() -> paymentClient().post().uri("/v1/charges")
                .header("Idempotency-Key", idempotencyKey)
                .header(Correlation.HEADER, Correlation.currentOrNew())
                .body(body)
                .exchange((req, res) -> {
                    int s = res.getStatusCode().value();
                    String text = StreamUtils.copyToString(res.getBody(), StandardCharsets.UTF_8);
                    // PayFlow: aprovado = 200/201, recusado pelo emissor = 402 (com a cobrança no corpo).
                    if (s == 200 || s == 201 || s == 402) return toDomain(om.readValue(text, PfCharge.class));
                    if (s >= 500) throw new PspExceptions.Unavailable("PayFlow HTTP " + s);
                    throw new PspExceptions.Rejected("PayFlow HTTP " + s + ": " + text);
                }));
    }

    @Override
    public GatewayRefund refund(String idempotencyKey, String chargeId, long amountCents, String currency) {
        return call(() -> paymentClient().post().uri("/v1/refunds")
                .header("Idempotency-Key", idempotencyKey)
                .header(Correlation.HEADER, Correlation.currentOrNew())
                .body(Map.of("chargeId", chargeId, "amountCents", amountCents))
                .exchange((req, res) -> {
                    int s = res.getStatusCode().value();
                    String text = StreamUtils.copyToString(res.getBody(), StandardCharsets.UTF_8);
                    if (s == 200 || s == 201) return toDomain(om.readValue(text, PfRefund.class));
                    if (s >= 500) throw new PspExceptions.Unavailable("PayFlow HTTP " + s);
                    throw new PspExceptions.Rejected("PayFlow HTTP " + s + ": " + text);
                }));
    }

    @Override
    public List<GatewayCharge> chargesByReference(String reference) {
        return call(() -> query("/v1/charges?reference=" + reference, new TypeReference<List<PfCharge>>() {}))
                .stream().map(this::toDomain).toList();
    }

    @Override
    public List<GatewayCharge> allCharges() {
        return call(() -> query("/v1/charges", new TypeReference<List<PfCharge>>() {})).stream().map(this::toDomain).toList();
    }

    @Override
    public List<GatewayRefund> allRefunds() {
        return call(() -> query("/v1/refunds", new TypeReference<List<PfRefund>>() {})).stream().map(this::toDomain).toList();
    }

    /** PSP-Signature: t=&lt;epoch s&gt;,v1=hex(HMAC_SHA256(segredo, t + "." + corpo)); janela de 5 minutos. */
    @Override
    public InboundWebhook verifyWebhook(String rawBody, Map<String, String> headers) {
        String header = headers.get("psp-signature");
        String t = null, v1 = null;
        if (header != null) {
            for (String part : header.split(",")) {
                String[] kv = part.trim().split("=", 2);
                if (kv.length == 2 && kv[0].equals("t")) t = kv[1];
                if (kv.length == 2 && kv[0].equals("v1")) v1 = kv[1];
            }
        }
        String expected = t == null ? null : Hashing.hmacSha256(secret, t + "." + rawBody);
        if (t == null || !Hashing.constantTimeEquals(expected, v1)) {
            throw new InboundWebhook.Rejected(401, "INVALID_SIGNATURE", "Assinatura inválida: corpo alterado ou segredo errado");
        }
        if (Math.abs(Instant.now().getEpochSecond() - Long.parseLong(t)) > 300) {
            throw new InboundWebhook.Rejected(401, "EXPIRED_SIGNATURE", "Assinatura fora da janela de 5 minutos (replay?)");
        }
        JsonNode ev = parse(om, rawBody);
        String type = ev.path("type").asText();
        JsonNode data = ev.path("data");
        InboundWebhook.Kind kind = switch (type) {
            case "charge.succeeded" -> InboundWebhook.Kind.PAYMENT_SUCCEEDED;
            case "charge.failed" -> InboundWebhook.Kind.PAYMENT_FAILED;
            case "charge.processing" -> InboundWebhook.Kind.PAYMENT_PROCESSING;
            case "refund.succeeded" -> InboundWebhook.Kind.REFUND_SUCCEEDED;
            default -> InboundWebhook.Kind.UNKNOWN;
        };
        return new InboundWebhook(provider(), ev.path("id").asText(), kind, type, data.path("reference").asText(null),
                data.path("chargeId").asText(null), data.path("refundId").asText(null),
                data.path("amountCents").asLong(-1), data.path("currency").asText(""));
    }

    static JsonNode parse(ObjectMapper om, String raw) {
        try {
            return om.readTree(raw);
        } catch (Exception e) {
            throw new InboundWebhook.Rejected(400, "MALFORMED", "JSON inválido");
        }
    }

    private GatewayCharge toDomain(PfCharge c) {
        return new GatewayCharge(provider(), c.id(), c.reference(), c.customer(), c.amountCents(), c.currency(),
                "APPROVED".equals(c.status()) ? GatewayCharge.APPROVED : GatewayCharge.DECLINED,
                c.idempotencyKey(), c.createdAt(), c.replayed(), c.refundedCents());
    }

    private GatewayRefund toDomain(PfRefund r) {
        return new GatewayRefund(provider(), r.id(), r.chargeId(), r.amountCents(), r.status(), r.idempotencyKey(),
                r.createdAt(), r.replayed());
    }

    private <T> T query(String uri, TypeReference<T> type) {
        return queryClient.get().uri(uri).header(Correlation.HEADER, Correlation.currentOrNew())
                .exchange((req, res) -> {
                    int s = res.getStatusCode().value();
                    String text = StreamUtils.copyToString(res.getBody(), StandardCharsets.UTF_8);
                    if (s >= 500) throw new PspExceptions.Unavailable("PayFlow HTTP " + s);
                    if (s >= 400) throw new PspExceptions.Rejected("PayFlow HTTP " + s + ": " + text);
                    return om.readValue(text, type);
                });
    }
}
