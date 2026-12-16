package br.com.technapratica.techshop.lab;

import br.com.technapratica.techshop.shared.Correlation;
import br.com.technapratica.techshop.shared.Tx;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Linha do tempo do laboratório: cada passo real do backend vira um evento persistido
 * (tabela timeline_events) e transmitido por SSE para a interface.
 * Grava em transação própria (REQUIRES_NEW): o que tentou acontecer fica visível mesmo se a operação fizer rollback.
 */
@Service
public class Timeline {
    private static final Logger log = LoggerFactory.getLogger(Timeline.class);

    public static final RowMapper<TimelineEvent> MAPPER = (rs, i) -> new TimelineEvent(
            rs.getLong("id"), rs.getTimestamp("at").toInstant(), rs.getString("type"), rs.getString("component"),
            rs.getString("flow"), rs.getString("title"), rs.getString("detail"), rs.getString("level"),
            rs.getString("correlation_id"), rs.getString("order_id"), rs.getString("payment_attempt_id"),
            rs.getString("event_id"), rs.getString("customer_id"));

    private final JdbcTemplate jdbc;
    private final Tx tx;
    private final List<SseEmitter> emitters = new CopyOnWriteArrayList<>();

    public Timeline(JdbcTemplate jdbc, Tx tx) {
        this.jdbc = jdbc;
        this.tx = tx;
    }

    public Builder event(String type, String component) {
        return new Builder(type, component);
    }

    public final class Builder {
        private final String type;
        private final String component;
        private String flow, title, detail, level = "info", correlationId, orderId, attemptId, eventId, customerId;

        private Builder(String type, String component) {
            this.type = type;
            this.component = component;
            this.title = type;
        }

        public Builder title(String v) { this.title = v; return this; }
        public Builder detail(String v) { this.detail = v; return this; }
        /** Caminho percorrido, ex.: "checkout>inventory>postgres". A interface acende esses componentes. */
        public Builder flow(String v) { this.flow = v; return this; }
        public Builder warn() { this.level = "warn"; return this; }
        public Builder error() { this.level = "error"; return this; }
        public Builder success() { this.level = "success"; return this; }
        public Builder order(Object v) { this.orderId = v == null ? null : v.toString(); return this; }
        public Builder attempt(Object v) { this.attemptId = v == null ? null : v.toString(); return this; }
        public Builder eventId(Object v) { this.eventId = v == null ? null : v.toString(); return this; }
        public Builder customer(String v) { this.customerId = v; return this; }
        public Builder correlation(String v) { this.correlationId = v; return this; }

        public void emit() {
            record(this);
        }
    }

    private void record(Builder b) {
        String corr = b.correlationId != null ? b.correlationId : Correlation.current();
        try {
            TimelineEvent ev = tx.callNew(() -> jdbc.queryForObject("""
                    insert into timeline_events(type, component, flow, title, detail, level, correlation_id, order_id,
                                                payment_attempt_id, event_id, customer_id)
                    values (?,?,?,?,?,?,?,?,?,?,?) returning *
                    """, MAPPER, b.type, b.component, b.flow, b.title, b.detail, b.level, corr, b.orderId,
                    b.attemptId, b.eventId, b.customerId));
            log.info("timeline type={} component={} title=\"{}\" orderId={} detail=\"{}\"",
                    b.type, b.component, b.title, b.orderId, b.detail);
            broadcast(ev);
        } catch (Exception e) {
            log.warn("Falha ao gravar timeline: {}", e.getMessage());
        }
    }

    public List<TimelineEvent> recent(int limit) {
        return jdbc.query("select * from timeline_events order by id desc limit ?", MAPPER, limit);
    }

    public SseEmitter subscribe() {
        SseEmitter emitter = new SseEmitter(0L);
        emitters.add(emitter);
        emitter.onCompletion(() -> emitters.remove(emitter));
        emitter.onTimeout(() -> emitters.remove(emitter));
        emitter.onError(e -> emitters.remove(emitter));
        try {
            emitter.send(SseEmitter.event().name("hello").data("{\"ok\":true}"));
        } catch (Exception e) {
            emitters.remove(emitter);
        }
        return emitter;
    }

    /** Avisa a interface para recarregar o estado (ex.: depois de um reset). */
    public void broadcastSignal(String name) {
        for (SseEmitter e : emitters) {
            try {
                e.send(SseEmitter.event().name(name).data("{}"));
            } catch (Exception ex) {
                emitters.remove(e);
            }
        }
    }

    private void broadcast(TimelineEvent ev) {
        for (SseEmitter e : emitters) {
            try {
                e.send(SseEmitter.event().name("timeline").data(ev, MediaType.APPLICATION_JSON));
            } catch (Exception ex) {
                emitters.remove(e);
            }
        }
    }

    @Scheduled(fixedRate = 15000)
    void heartbeat() {
        for (SseEmitter e : emitters) {
            try {
                e.send(SseEmitter.event().comment("keep-alive"));
            } catch (Exception ex) {
                emitters.remove(e);
            }
        }
    }
}
