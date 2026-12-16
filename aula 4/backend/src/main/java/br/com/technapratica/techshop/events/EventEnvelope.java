package br.com.technapratica.techshop.events;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

/** Envelope comum: eventId (deduplicação), correlationId (rastreio), orderId (chave/ordem) e sagaMode. */
public record EventEnvelope(UUID eventId, String eventType, Instant occurredAt, String correlationId,
                            String orderId, String sagaMode, boolean idempotent, Map<String, Object> data) {

    public String str(String key) {
        Object v = data == null ? null : data.get(key);
        return v == null ? null : v.toString();
    }

    public long num(String key) {
        Object v = data == null ? null : data.get(key);
        if (v instanceof Number n) return n.longValue();
        if (v == null) throw new IllegalArgumentException("Campo obrigatório ausente: " + key);
        return Long.parseLong(v.toString());
    }

    public UUID orderUuid() {
        return UUID.fromString(orderId);
    }
}
