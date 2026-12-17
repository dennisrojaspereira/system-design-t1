package br.com.technapratica.techshop.events;

import br.com.technapratica.techshop.lab.LabSettings;
import br.com.technapratica.techshop.lab.S;
import br.com.technapratica.techshop.lab.Timeline;
import br.com.technapratica.techshop.observability.LabMetrics;
import br.com.technapratica.techshop.shared.Correlation;
import br.com.technapratica.techshop.shared.Tx;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * Publicação de eventos de domínio. Dois modos:
 * <ul>
 *   <li>OUTBOX (correto) — o evento é gravado na tabela outbox_events NA MESMA transação da mudança de estado.
 *       Um worker publica depois. Commit e evento são atômicos.</li>
 *   <li>DUAL_WRITE (didático) — commit no banco e depois envio direto ao Kafka. Se o processo cair entre os dois,
 *       o banco mudou e o evento nunca existiu.</li>
 * </ul>
 */
@Service
public class DomainEvents {
    private final JdbcTemplate jdbc;
    private final ObjectMapper om;
    private final LabSettings settings;
    private final KafkaTemplate<String, String> kafka;
    private final Timeline timeline;
    private final LabMetrics metrics;

    public DomainEvents(JdbcTemplate jdbc, ObjectMapper om, LabSettings settings, KafkaTemplate<String, String> kafka,
                        Timeline timeline, LabMetrics metrics) {
        this.jdbc = jdbc;
        this.om = om;
        this.settings = settings;
        this.kafka = kafka;
        this.timeline = timeline;
        this.metrics = metrics;
    }

    /** Deve ser chamado dentro da transação que mudou o estado. */
    public UUID publish(String type, UUID orderId, String sagaMode, Map<String, Object> data) {
        UUID id = UUID.randomUUID();
        String corr = Correlation.currentOrNew();
        EventEnvelope env = new EventEnvelope(id, type, Instant.now(), corr, orderId.toString(), sagaMode,
                settings.bool(S.IDEMPOTENCY), data);
        String json;
        try {
            json = om.writeValueAsString(env);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        String topic = Topics.of(type);
        if ("DUAL_WRITE".equals(settings.get(S.EVENTS_MODE))) {
            boolean crash = settings.bool(S.DUAL_WRITE_CRASH);
            Tx.afterCommit(() -> dualWrite(id, type, topic, orderId, json, corr, crash));
        } else {
            jdbc.update("""
                    insert into outbox_events(id, aggregate_type, aggregate_id, event_type, topic, message_key, payload, correlation_id)
                    values (?, 'Order', ?, ?, ?, ?, ?::jsonb, ?)
                    """, id, orderId.toString(), type, topic, orderId.toString(), json, corr);
        }
        return id;
    }

    private void dualWrite(UUID id, String type, String topic, UUID orderId, String json, String corr, boolean crash) {
        if (crash) {
            metrics.eventLost();
            timeline.event("PROCESS_CRASH", "kafka").flow("checkout>postgres").order(orderId).eventId(id).error()
                    .title("Queda simulada entre o COMMIT e a publicação")
                    .detail(type + " foi confirmado no PostgreSQL, mas nunca chegou ao Kafka. Ninguém vai reagir a ele.")
                    .emit();
            return;
        }
        try {
            ProducerRecord<String, String> rec = new ProducerRecord<>(topic, orderId.toString(), json);
            rec.headers().add("eventId", id.toString().getBytes(StandardCharsets.UTF_8));
            rec.headers().add("eventType", type.getBytes(StandardCharsets.UTF_8));
            rec.headers().add("correlationId", corr.getBytes(StandardCharsets.UTF_8));
            var r = kafka.send(rec).get(5, TimeUnit.SECONDS);
            timeline.event("EVENT_PUBLISHED", "kafka").flow("checkout>kafka").order(orderId).eventId(id)
                    .title("Evento publicado direto (dual write): " + type)
                    .detail(topic + " · partição " + r.getRecordMetadata().partition() + " · offset " + r.getRecordMetadata().offset())
                    .emit();
        } catch (Exception e) {
            metrics.eventLost();
            timeline.event("EVENT_LOST", "kafka").flow("checkout>kafka").order(orderId).eventId(id).error()
                    .title("Kafka falhou depois do COMMIT: evento perdido (dual write)")
                    .detail(type + ": " + e.getMessage()).emit();
        }
    }
}
