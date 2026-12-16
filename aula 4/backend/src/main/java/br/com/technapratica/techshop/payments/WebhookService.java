package br.com.technapratica.techshop.payments;

import br.com.technapratica.techshop.lab.LabSettings;
import br.com.technapratica.techshop.lab.S;
import br.com.technapratica.techshop.lab.Timeline;
import br.com.technapratica.techshop.observability.LabMetrics;
import br.com.technapratica.techshop.shared.Hashing;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/**
 * Recebe os webhooks do fake-psp. Ordem das defesas (modo corrigido):
 * 1) assinatura HMAC + janela de tempo, 2) referência, valor e moeda batem com o intent,
 * 3) deduplicação persistente por event_id, 4) máquina de estados sem regressão.
 */
@Service
public class WebhookService {

    public record Result(int httpStatus, String result, String message) {}

    private final ObjectMapper om;
    private final JdbcTemplate jdbc;
    private final IntentRepository intents;
    private final PaymentsService payments;
    private final LabSettings settings;
    private final Timeline timeline;
    private final LabMetrics metrics;
    private final String secret;

    public WebhookService(ObjectMapper om, JdbcTemplate jdbc, IntentRepository intents, PaymentsService payments,
                          LabSettings settings, Timeline timeline, LabMetrics metrics,
                          @Value("${techshop.psp.webhook-secret}") String secret) {
        this.om = om;
        this.jdbc = jdbc;
        this.intents = intents;
        this.payments = payments;
        this.settings = settings;
        this.timeline = timeline;
        this.metrics = metrics;
        this.secret = secret;
    }

    public Result handle(String rawBody, String signatureHeader) {
        // 1. Assinatura: t=<epoch>,v1=<hmac(t + "." + body)>
        String t = null, v1 = null;
        if (signatureHeader != null) {
            for (String part : signatureHeader.split(",")) {
                String[] kv = part.trim().split("=", 2);
                if (kv.length == 2 && kv[0].equals("t")) t = kv[1];
                if (kv.length == 2 && kv[0].equals("v1")) v1 = kv[1];
            }
        }
        String expected = t == null ? null : Hashing.hmacSha256(secret, t + "." + rawBody);
        if (t == null || !Hashing.constantTimeEquals(expected, v1)) {
            return reject(null, null, null, 401, "INVALID_SIGNATURE", "Assinatura inválida: corpo alterado ou segredo errado");
        }
        long age = Math.abs(Instant.now().getEpochSecond() - Long.parseLong(t));
        if (age > 300) return reject(null, null, null, 401, "EXPIRED_SIGNATURE", "Assinatura fora da janela de 5 minutos (replay?)");

        JsonNode ev;
        try {
            ev = om.readTree(rawBody);
        } catch (Exception e) {
            return reject(null, null, null, 400, "MALFORMED", "JSON inválido");
        }
        String eventId = ev.path("id").asText();
        String type = ev.path("type").asText();
        JsonNode data = ev.path("data");
        String reference = data.path("reference").asText(null);
        String chargeId = data.path("chargeId").asText(null);

        // 2. Referência, valor e moeda
        Optional<PaymentIntent> maybe = Optional.empty();
        try {
            if (reference != null) maybe = intents.find(UUID.fromString(reference));
        } catch (IllegalArgumentException ignored) {
            // referência que não é UUID
        }
        if (maybe.isEmpty()) return reject(eventId, type, reference, 422, "UNKNOWN_REFERENCE", "Referência desconhecida: " + reference);
        PaymentIntent intent = maybe.get();
        long amount = data.path("amountCents").asLong(-1);
        String currency = data.path("currency").asText("");
        if (amount != intent.amountCents() || !currency.equals(intent.currency())) {
            return reject(eventId, type, reference, 422, "AMOUNT_MISMATCH",
                    "Valor/moeda divergentes: webhook " + amount + " " + currency + " ≠ intent " + intent.amountCents() + " " + intent.currency());
        }

        boolean idem = settings.bool(S.IDEMPOTENCY);
        // 3. Deduplicação persistente
        if (idem) {
            int inserted = jdbc.update("""
                    insert into webhook_events(event_id, type, reference, payload, result) values (?,?,?, ?::jsonb, 'PROCESSING')
                    on conflict (event_id) do nothing
                    """, eventId, type, reference, rawBody);
            if (inserted == 0) {
                receipt(eventId, type, reference, "DUPLICATE", "evento já processado");
                metrics.webhook("duplicate");
                timeline.event("WEBHOOK_DUPLICATE", "payments").flow("psp>payments>postgres").order(intent.orderId()).eventId(eventId)
                        .title("Webhook duplicado ignorado: " + type)
                        .detail("event_id " + eventId + " já está em webhook_events (UNIQUE). Respondemos 200 para o PSP parar de reenviar.").emit();
                return new Result(200, "DUPLICATE", "Evento já processado");
            }
        }
        receipt(eventId, type, reference, "RECEIVED", null);
        metrics.webhook("received");
        timeline.event("WEBHOOK_RECEIVED", "payments").flow("psp>payments").order(intent.orderId()).eventId(eventId)
                .title("Webhook recebido: " + type)
                .detail("assinatura válida · valor e moeda conferidos · intent " + intent.status()
                        + (idem ? "" : " · SEM deduplicação (modo vulnerável)")).emit();

        String result;
        try {
            // 4. Máquina de estados sem regressão
            String target = PaymentStatus.fromPspEvent(type);
            PaymentIntent current = intents.get(intent.id());
            if (target != null && idem && PaymentStatus.rank(target) < PaymentStatus.rank(current.status())) {
                result = "IGNORED_REGRESSION";
                timeline.event("WEBHOOK_OUT_OF_ORDER", "payments").order(intent.orderId()).eventId(eventId).warn()
                        .title("Evento fora de ordem ignorado: " + type)
                        .detail("Intent já está " + current.status() + "; aplicar " + target + " seria regressão de estado.").emit();
            } else {
                result = switch (type) {
                    case "charge.succeeded" -> payments.confirmCharge(intent.id(), chargeId, "webhook") ? "APPLIED" : "NO_EFFECT";
                    case "charge.failed" -> payments.failCharge(intent.id(), "RECUSADO_PELO_PSP", "webhook") ? "APPLIED" : "NO_EFFECT";
                    case "charge.processing" -> processing(intent, idem);
                    case "refund.succeeded" -> payments.confirmRefundByCharge(chargeId, data.path("refundId").asText(), "webhook")
                            ? "APPLIED" : "NO_EFFECT";
                    default -> "IGNORED_TYPE";
                };
            }
        } catch (RuntimeException e) {
            // Falhou ao aplicar: remove a marca de deduplicação para o PSP poder reenviar.
            if (idem) jdbc.update("delete from webhook_events where event_id = ?", eventId);
            throw e;
        }
        if (idem) jdbc.update("update webhook_events set result = ? where event_id = ?", result, eventId);
        return new Result(200, result, "ok");
    }

    private String processing(PaymentIntent intent, boolean idem) {
        if (!idem) {
            // Modo vulnerável: aplica o status do evento sem olhar o estado atual → regressão
            int rows = jdbc.update("update payment_intents set status = 'PROCESSING', updated_at = now() where id = ?", intent.id());
            if (rows > 0) {
                timeline.event("STATE_REGRESSION", "payments").order(intent.orderId()).error()
                        .title("Regressão de estado: intent voltou para PROCESSING")
                        .detail("Evento atrasado aplicado sem máquina de estados (modo vulnerável).").emit();
            }
            return "APPLIED_BLINDLY";
        }
        return "NO_EFFECT";
    }

    private Result reject(String eventId, String type, String reference, int status, String code, String message) {
        receipt(eventId, type, reference, code, message);
        metrics.webhook("rejected");
        timeline.event("WEBHOOK_REJECTED", "payments").flow("psp>payments").eventId(eventId).error()
                .title("Webhook rejeitado (" + code + ")").detail(message).emit();
        return new Result(status, code, message);
    }

    private void receipt(String eventId, String type, String reference, String result, String detail) {
        jdbc.update("insert into webhook_receipts(event_id, type, reference, result, detail) values (?,?,?,?,?)",
                eventId, type, reference, result, detail);
    }
}
