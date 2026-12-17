package br.com.technapratica.techshop.payments;

import br.com.technapratica.techshop.lab.LabSettings;
import br.com.technapratica.techshop.lab.S;
import br.com.technapratica.techshop.lab.Timeline;
import br.com.technapratica.techshop.observability.LabMetrics;
import br.com.technapratica.techshop.payments.acl.InboundWebhook;
import br.com.technapratica.techshop.payments.acl.PaymentGateway;
import br.com.technapratica.techshop.shared.Hashing;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Recebe os webhooks dos PSPs. Ordem das defesas (modo corrigido):
 * 1) assinatura HMAC + janela de tempo, no formato de cada provedor (feito pela ACL, que também traduz o evento), 2) referência, valor e moeda batem com o intent,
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
    private final PaymentGateway gateway;

    public WebhookService(ObjectMapper om, JdbcTemplate jdbc, IntentRepository intents, PaymentsService payments,
                          LabSettings settings, Timeline timeline, LabMetrics metrics,
                          PaymentGateway gateway) {
        this.om = om;
        this.jdbc = jdbc;
        this.intents = intents;
        this.payments = payments;
        this.settings = settings;
        this.timeline = timeline;
        this.metrics = metrics;
        this.gateway = gateway;
    }

    /** Compatibilidade: webhook do PayFlow só com o cabeçalho PSP-Signature. */
    public Result handle(String rawBody, String signatureHeader) {
        return handle("payflow", rawBody, signatureHeader == null ? Map.of() : Map.of("psp-signature", signatureHeader));
    }

    /**
     * @param provider de qual PSP veio (rota /webhooks/{provider}); a ACL verifica a assinatura no formato dele
     *                 e traduz o evento para o vocabulário do domínio. Daqui para baixo, o código é o mesmo para todos.
     */
    public Result handle(String provider, String rawBody, Map<String, String> headers) {
        // 1. Assinatura e tradução (camada anticorrupção)
        InboundWebhook ev;
        try {
            ev = gateway.verifyWebhook(provider, rawBody, headers);
        } catch (InboundWebhook.Rejected e) {
            return reject(null, null, null, e.httpStatus(), e.code(), gateway.displayName(provider) + ": " + e.getMessage());
        } catch (PspExceptions.Rejected e) {
            return reject(null, null, null, 404, "UNKNOWN_PROVIDER", e.getMessage());
        }
        String eventId = ev.eventId();
        String type = ev.originalType();
        String reference = ev.reference();
        String chargeId = ev.chargeId();

        // 2. Referência, valor e moeda
        Optional<PaymentIntent> maybe = Optional.empty();
        try {
            if (reference != null) maybe = intents.find(UUID.fromString(reference));
        } catch (IllegalArgumentException ignored) {
            // referência que não é UUID
        }
        if (maybe.isEmpty()) return reject(eventId, type, reference, 422, "UNKNOWN_REFERENCE", "Referência desconhecida: " + reference);
        PaymentIntent intent = maybe.get();
        long amount = ev.amountCents();
        String currency = ev.currency();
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
                timeline.event("WEBHOOK_DUPLICATE", "payments").flow("psp>acl>payments>postgres").order(intent.orderId()).eventId(eventId)
                        .title("Webhook duplicado ignorado: " + type)
                        .detail("event_id " + eventId + " já está em webhook_events (UNIQUE). Respondemos 200 para o PSP parar de reenviar.").emit();
                return new Result(200, "DUPLICATE", "Evento já processado");
            }
        }
        receipt(eventId, type, reference, "RECEIVED", null);
        metrics.webhook("received");
        timeline.event("WEBHOOK_RECEIVED", "payments").flow("psp>acl>payments").order(intent.orderId()).eventId(eventId)
                .title("Webhook " + gateway.displayName(provider) + " recebido: " + type)
                .detail("assinatura " + gateway.displayName(provider) + " válida · traduzido para " + ev.kind()
                        + " · · valor e moeda conferidos · intent " + intent.status()
                        + (idem ? "" : " · SEM deduplicação (modo vulnerável)")).emit();

        String result;
        try {
            // 4. Máquina de estados sem regressão
            String target = PaymentStatus.fromWebhook(ev.kind());
            PaymentIntent current = intents.get(intent.id());
            if (target != null && idem && PaymentStatus.rank(target) < PaymentStatus.rank(current.status())) {
                result = "IGNORED_REGRESSION";
                timeline.event("WEBHOOK_OUT_OF_ORDER", "payments").order(intent.orderId()).eventId(eventId).warn()
                        .title("Evento fora de ordem ignorado: " + type)
                        .detail("Intent já está " + current.status() + "; aplicar " + target + " seria regressão de estado.").emit();
            } else {
                String source = "webhook " + gateway.displayName(provider);
                result = switch (ev.kind()) {
                    case PAYMENT_SUCCEEDED -> payments.confirmCharge(intent.id(), chargeId, source) ? "APPLIED" : "NO_EFFECT";
                    case PAYMENT_FAILED -> payments.failCharge(intent.id(), "RECUSADO_PELO_PSP", source) ? "APPLIED" : "NO_EFFECT";
                    case PAYMENT_PROCESSING -> processing(intent, idem);
                    case REFUND_SUCCEEDED -> payments.confirmRefundByCharge(chargeId, ev.refundId(), source) ? "APPLIED" : "NO_EFFECT";
                    case UNKNOWN -> "IGNORED_TYPE";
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
        timeline.event("WEBHOOK_REJECTED", "payments").flow("psp>acl>payments").eventId(eventId).error()
                .title("Webhook rejeitado (" + code + ")").detail(message).emit();
        return new Result(status, code, message);
    }

    private void receipt(String eventId, String type, String reference, String result, String detail) {
        jdbc.update("insert into webhook_receipts(event_id, type, reference, result, detail) values (?,?,?,?,?)",
                eventId, type, reference, result, detail);
    }
}
