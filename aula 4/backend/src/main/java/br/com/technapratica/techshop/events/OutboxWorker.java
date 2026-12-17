package br.com.technapratica.techshop.events;

import br.com.technapratica.techshop.lab.LabSettings;
import br.com.technapratica.techshop.lab.S;
import br.com.technapratica.techshop.lab.Timeline;
import br.com.technapratica.techshop.shared.Tx;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * Worker da Transactional Outbox. A cada 500 ms pega até 20 eventos PENDING (FOR UPDATE SKIP LOCKED permite
 * vários workers), publica no Kafka e marca PUBLISHED. Falha → retry com backoff exponencial.
 * Se um evento de um pedido falha, os seguintes do mesmo pedido esperam: preserva a ordem por chave.
 */
@Component
public class OutboxWorker {
    private final JdbcTemplate jdbc;
    private final KafkaTemplate<String, String> kafka;
    private final LabSettings settings;
    private final Timeline timeline;
    private final Tx tx;
    private final boolean enabled;

    public OutboxWorker(JdbcTemplate jdbc, KafkaTemplate<String, String> kafka, LabSettings settings, Timeline timeline,
                        Tx tx, @Value("${techshop.jobs.enabled}") boolean jobs, @Value("${techshop.kafka.enabled}") boolean kafkaEnabled) {
        this.jdbc = jdbc;
        this.kafka = kafka;
        this.settings = settings;
        this.timeline = timeline;
        this.tx = tx;
        this.enabled = jobs && kafkaEnabled;
    }

    public boolean running() {
        return "RUNNING".equals(settings.get(S.OUTBOX_WORKER));
    }

    @Scheduled(fixedDelay = 500, initialDelay = 3000)
    void tick() {
        if (enabled && running()) publishBatch();
    }

    public int publishBatch() {
        Integer n = tx.call(() -> {
            List<Map<String, Object>> rows = jdbc.queryForList("""
                    select id, event_type, topic, message_key, payload::text as payload, attempts, correlation_id
                    from outbox_events
                    where status = 'PENDING' and next_attempt_at <= now()
                    order by created_at
                    limit 20
                    for update skip locked
                    """);
            Set<String> blockedKeys = new HashSet<>();
            int ok = 0;
            for (Map<String, Object> row : rows) {
                String key = (String) row.get("message_key");
                if (blockedKeys.contains(key)) continue;
                Object id = row.get("id");
                String type = (String) row.get("event_type");
                String topic = (String) row.get("topic");
                String corr = (String) row.get("correlation_id");
                try {
                    if (settings.bool(S.OUTBOX_FAIL)) throw new IllegalStateException("falha simulada: broker indisponível");
                    ProducerRecord<String, String> rec = new ProducerRecord<>(topic, key, (String) row.get("payload"));
                    rec.headers().add("eventId", id.toString().getBytes(StandardCharsets.UTF_8));
                    rec.headers().add("eventType", type.getBytes(StandardCharsets.UTF_8));
                    if (corr != null) rec.headers().add("correlationId", corr.getBytes(StandardCharsets.UTF_8));
                    var result = kafka.send(rec).get(5, TimeUnit.SECONDS);
                    int partition = result.getRecordMetadata().partition();
                    long offset = result.getRecordMetadata().offset();
                    jdbc.update("""
                            update outbox_events set status = 'PUBLISHED', published_at = now(), attempts = attempts + 1,
                                   kafka_partition = ?, kafka_offset = ?, last_error = null where id = ?
                            """, partition, offset, id);
                    timeline.event("EVENT_PUBLISHED", "kafka").flow("outbox>kafka").order(key).eventId(id).correlation(corr)
                            .title("Evento publicado: " + type)
                            .detail(topic + " · partição " + partition + " · offset " + offset + " · chave " + key.substring(0, 8))
                            .emit();
                    ok++;
                } catch (Exception e) {
                    blockedKeys.add(key);
                    int attempts = ((Number) row.get("attempts")).intValue() + 1;
                    long backoff = Math.min(30_000L, 500L * (1L << Math.min(attempts, 6)));
                    String msg = rootMessage(e);
                    jdbc.update("""
                            update outbox_events set attempts = ?, last_error = ?,
                                   next_attempt_at = now() + (? * interval '1 millisecond') where id = ?
                            """, attempts, msg, backoff, id);
                    timeline.event("OUTBOX_RETRY", "outbox").flow("outbox>kafka").order(key).eventId(id).correlation(corr).warn()
                            .title("Falha ao publicar " + type + " (tentativa " + attempts + ")")
                            .detail(msg + " · nova tentativa em " + backoff + " ms").emit();
                }
            }
            return ok;
        });
        return n == null ? 0 : n;
    }

    private static String rootMessage(Throwable e) {
        Throwable t = e;
        while (t.getCause() != null) t = t.getCause();
        return t.getClass().getSimpleName() + ": " + t.getMessage();
    }

    public long pending() {
        Long n = jdbc.queryForObject("select count(*) from outbox_events where status = 'PENDING'", Long.class);
        return n == null ? 0 : n;
    }

    public void stop() {
        settings.set(S.OUTBOX_WORKER, "STOPPED");
        timeline.event("WORKER_STOPPED", "outbox").warn().title("Worker da outbox interrompido")
                .detail("Eventos continuam sendo gravados na outbox, mas ninguém publica no Kafka.").emit();
    }

    public void start() {
        settings.set(S.OUTBOX_WORKER, "RUNNING");
        timeline.event("WORKER_STARTED", "outbox").success().title("Worker da outbox reiniciado")
                .detail(pending() + " evento(s) pendente(s) serão publicados a partir da tabela outbox_events.").emit();
    }

    /** "Reprocessar evento": volta um evento publicado para PENDING. Mesmo eventId → consumidores deduplicam. */
    public boolean republish(String id) {
        int rows = jdbc.update("update outbox_events set status = 'PENDING', next_attempt_at = now() where id = ?::uuid", id);
        if (rows == 1) {
            timeline.event("EVENT_REPUBLISH", "outbox").flow("outbox>kafka").eventId(id).warn()
                    .title("Evento reenviado para o Kafka (mesmo eventId)")
                    .detail("At-least-once na prática: consumidores idempotentes devem ignorar a segunda entrega.").emit();
        }
        return rows == 1;
    }
}
