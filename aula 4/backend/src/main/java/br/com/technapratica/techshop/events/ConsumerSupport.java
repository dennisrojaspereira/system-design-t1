package br.com.technapratica.techshop.events;

import br.com.technapratica.techshop.lab.LabSettings;
import br.com.technapratica.techshop.lab.S;
import br.com.technapratica.techshop.lab.Timeline;
import br.com.technapratica.techshop.observability.LabMetrics;
import br.com.technapratica.techshop.shared.Correlation;
import br.com.technapratica.techshop.shared.Tx;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.function.Function;

/**
 * Consumidor idempotente. Entrega é at-least-once: o mesmo evento pode chegar de novo (rebalance, retry,
 * reprocessamento). A tabela processed_events (consumer_group, event_id) garante efeito único.
 */
@Component
public class ConsumerSupport {
    private final ObjectMapper om;
    private final JdbcTemplate jdbc;
    private final LabSettings settings;
    private final Timeline timeline;
    private final LabMetrics metrics;
    private final Tx tx;

    public ConsumerSupport(ObjectMapper om, JdbcTemplate jdbc, LabSettings settings, Timeline timeline, LabMetrics metrics, Tx tx) {
        this.om = om;
        this.jdbc = jdbc;
        this.settings = settings;
        this.timeline = timeline;
        this.metrics = metrics;
        this.tx = tx;
    }

    public EventEnvelope parse(ConsumerRecord<String, String> rec) {
        try {
            return om.readValue(rec.value(), EventEnvelope.class);
        } catch (Exception e) {
            throw new IllegalArgumentException("Mensagem ilegível em " + rec.topic() + ": " + e.getMessage(), e);
        }
    }

    /** Efeito só no banco: marca de processado e efeito na MESMA transação. */
    public void inTx(String group, ConsumerRecord<String, String> rec, Function<EventEnvelope, String> effect) {
        EventEnvelope ev = parse(rec);
        Correlation.run(ev.correlationId(), () -> {
            boolean dedup = settings.bool(S.IDEMPOTENCY);
            String[] detail = new String[1];
            Boolean applied = tx.call(() -> {
                if (staleAfterReset(ev)) return null;
                if (dedup && !markProcessed(group, ev)) return false;
                detail[0] = effect.apply(ev);
                return true;
            });
            if (applied == null) {
                logStale(group, rec, ev);
                return;
            }
            record(group, rec, ev, applied, detail[0]);
        });
    }

    /**
     * Efeito que chama sistemas externos (PSP): não pode ficar dentro de uma transação aberta.
     * Checa → executa (o efeito é idempotente pela chave de negócio) → marca.
     */
    public void outsideTx(String group, ConsumerRecord<String, String> rec, Function<EventEnvelope, String> effect) {
        EventEnvelope ev = parse(rec);
        Correlation.run(ev.correlationId(), () -> {
            boolean dedup = settings.bool(S.IDEMPOTENCY);
            if (staleAfterReset(ev)) {
                logStale(group, rec, ev);
                return;
            }
            if (dedup) {
                Integer seen = jdbc.queryForObject("select count(*) from processed_events where consumer_group = ? and event_id = ?",
                        Integer.class, group, ev.eventId());
                if (seen != null && seen > 0) {
                    record(group, rec, ev, false, null);
                    return;
                }
            }
            String detail = effect.apply(ev);
            if (dedup) markProcessed(group, ev);
            record(group, rec, ev, true, detail);
        });
    }

    /** Evento produzido antes do último reset do laboratório: refere-se a dados que foram apagados. */
    private boolean staleAfterReset(EventEnvelope ev) {
        return ev.occurredAt() != null && ev.occurredAt().isBefore(settings.resetEpoch());
    }

    private void logStale(String group, ConsumerRecord<String, String> rec, EventEnvelope ev) {
        jdbc.update("""
                insert into consumed_log(consumer_group, event_id, event_type, topic, kafka_partition, kafka_offset, result, detail)
                values (?,?,?,?,?,?,'SKIPPED','evento anterior ao reset do laboratório')
                """, group, ev.eventId().toString(), ev.eventType(), rec.topic(), rec.partition(), rec.offset());
    }

    private boolean markProcessed(String group, EventEnvelope ev) {
        return jdbc.update("insert into processed_events(consumer_group, event_id, event_type) values (?,?,?) on conflict do nothing",
                group, ev.eventId(), ev.eventType()) == 1;
    }

    private void record(String group, ConsumerRecord<String, String> rec, EventEnvelope ev, boolean applied, String detail) {
        String result = !applied ? "DUPLICATE" : (detail == null ? "SKIPPED" : "APPLIED");
        jdbc.update("""
                insert into consumed_log(consumer_group, event_id, event_type, topic, kafka_partition, kafka_offset, result, detail)
                values (?,?,?,?,?,?,?,?)
                """, group, ev.eventId().toString(), ev.eventType(), rec.topic(), rec.partition(), rec.offset(), result, detail);
        metrics.consumed(group, result);
        String component = componentOf(group);
        if ("DUPLICATE".equals(result)) {
            timeline.event("EVENT_DUPLICATE", component).flow("kafka>" + component).order(ev.orderId()).eventId(ev.eventId()).warn()
                    .title(group + ": evento duplicado ignorado (" + ev.eventType() + ")")
                    .detail("event_id já está em processed_events · partição " + rec.partition() + " · offset " + rec.offset()).emit();
        } else if ("APPLIED".equals(result)) {
            timeline.event("EVENT_CONSUMED", component).flow("kafka>" + component).order(ev.orderId()).eventId(ev.eventId())
                    .title(group + " consumiu " + ev.eventType())
                    .detail(detail + " · partição " + rec.partition() + " · offset " + rec.offset()).emit();
        }
    }

    public static String componentOf(String group) {
        return switch (group) {
            case "inventory-service" -> "inventory";
            case "payments-service" -> "payments";
            case "ledger-service" -> "ledger";
            case "orders-service" -> "checkout";
            default -> "kafka";
        };
    }
}
