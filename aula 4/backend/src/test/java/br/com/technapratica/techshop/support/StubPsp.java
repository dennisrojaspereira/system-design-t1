package br.com.technapratica.techshop.support;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executors;

/**
 * PSP de teste em memória (servidor HTTP do próprio JDK). Implementa o mesmo contrato do fake-psp:
 * idempotência por chave, consulta por referência e estornos, com falhas programáveis por chamada.
 * TIMEOUT = cobra e só responde depois do timeout do cliente (a resposta "se perde").
 */
public class StubPsp {
    public enum Mode { APPROVE, TIMEOUT, DECLINE, UNAVAILABLE }

    private final ObjectMapper om = new ObjectMapper();
    private final HttpServer server;
    public final Map<String, Map<String, Object>> chargesByKey = new ConcurrentHashMap<>();
    public final Map<String, Map<String, Object>> refundsByKey = new ConcurrentHashMap<>();
    private final Queue<Mode> nextCharges = new ConcurrentLinkedQueue<>();
    private final Queue<Mode> nextRefunds = new ConcurrentLinkedQueue<>();
    public volatile long timeoutSleepMs = 1500;

    public StubPsp() {
        try {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 50);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        server.setExecutor(Executors.newCachedThreadPool());
        server.createContext("/v1/charges", this::charges);
        server.createContext("/v1/refunds", this::refunds);
        server.createContext("/admin", ex -> {
            if (ex.getRequestURI().getPath().endsWith("/reset")) reset();
            send(ex, 200, ex.getRequestURI().getPath().endsWith("/webhooks") ? List.of() : Map.of());
        });
        server.start();
    }

    public String baseUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    public void reset() {
        chargesByKey.clear();
        refundsByKey.clear();
        nextCharges.clear();
        nextRefunds.clear();
    }

    public void nextCharge(Mode... modes) {
        nextCharges.addAll(List.of(modes));
    }

    public void nextRefund(Mode... modes) {
        nextRefunds.addAll(List.of(modes));
    }

    public List<Map<String, Object>> chargesFor(String reference) {
        return chargesByKey.values().stream().filter(c -> reference.equals(c.get("reference"))).toList();
    }

    public long approvedCharges() {
        return chargesByKey.values().stream().filter(c -> "APPROVED".equals(c.get("status"))).count();
    }

    private void charges(HttpExchange ex) throws IOException {
        if (ex.getRequestMethod().equals("GET")) {
            String q = Optional.ofNullable(ex.getRequestURI().getQuery()).orElse("");
            List<Map<String, Object>> all = new ArrayList<>(chargesByKey.values());
            if (q.startsWith("reference=")) {
                String ref = q.substring("reference=".length());
                all = all.stream().filter(c -> ref.equals(c.get("reference"))).toList();
            }
            send(ex, 200, all.stream().map(c -> view(c, false)).toList());
            return;
        }
        String key = ex.getRequestHeaders().getFirst("Idempotency-Key");
        @SuppressWarnings("unchecked")
        Map<String, Object> body = om.readValue(ex.getRequestBody(), Map.class);
        Map<String, Object> existing = chargesByKey.get(key);
        if (existing != null) {
            send(ex, "APPROVED".equals(existing.get("status")) ? 200 : 402, view(existing, true));
            return;
        }
        Mode mode = Optional.ofNullable(nextCharges.poll()).orElse(Mode.APPROVE);
        if (mode == Mode.UNAVAILABLE) {
            send(ex, 503, Map.of("error", "unavailable"));
            return;
        }
        Map<String, Object> charge = new LinkedHashMap<>();
        charge.put("id", "ch_" + UUID.randomUUID().toString().substring(0, 12));
        charge.put("reference", body.get("reference"));
        charge.put("customer", body.get("customer"));
        charge.put("amountCents", ((Number) body.get("amountCents")).longValue());
        charge.put("currency", body.get("currency"));
        charge.put("status", mode == Mode.DECLINE ? "DECLINED" : "APPROVED");
        charge.put("idempotencyKey", key);
        charge.put("createdAt", Instant.now().toString());
        charge.put("refundedCents", 0L);
        Map<String, Object> raced = chargesByKey.putIfAbsent(key, charge);
        if (raced != null) charge = raced;
        if (mode == Mode.TIMEOUT) sleep(timeoutSleepMs);
        send(ex, "APPROVED".equals(charge.get("status")) ? 200 : 402, view(charge, false));
    }

    private void refunds(HttpExchange ex) throws IOException {
        if (ex.getRequestMethod().equals("GET")) {
            send(ex, 200, new ArrayList<>(refundsByKey.values()));
            return;
        }
        String key = ex.getRequestHeaders().getFirst("Idempotency-Key");
        @SuppressWarnings("unchecked")
        Map<String, Object> body = om.readValue(ex.getRequestBody(), Map.class);
        Map<String, Object> existing = refundsByKey.get(key);
        if (existing != null) {
            Map<String, Object> v = new LinkedHashMap<>(existing);
            v.put("replayed", true);
            send(ex, 200, v);
            return;
        }
        Mode mode = Optional.ofNullable(nextRefunds.poll()).orElse(Mode.APPROVE);
        if (mode == Mode.UNAVAILABLE) {
            send(ex, 503, Map.of("error", "unavailable"));
            return;
        }
        String chargeId = (String) body.get("chargeId");
        long amount = ((Number) body.get("amountCents")).longValue();
        Map<String, Object> refund = new LinkedHashMap<>();
        refund.put("id", "rf_" + UUID.randomUUID().toString().substring(0, 12));
        refund.put("chargeId", chargeId);
        refund.put("amountCents", amount);
        refund.put("status", "SUCCEEDED");
        refund.put("idempotencyKey", key);
        refund.put("createdAt", Instant.now().toString());
        refund.put("replayed", false);
        if (refundsByKey.putIfAbsent(key, refund) == null) {
            chargesByKey.values().stream().filter(c -> chargeId.equals(c.get("id")))
                    .forEach(c -> c.put("refundedCents", ((Number) c.get("refundedCents")).longValue() + amount));
        }
        if (mode == Mode.TIMEOUT) sleep(timeoutSleepMs);
        send(ex, 200, refundsByKey.get(key));
    }

    private Map<String, Object> view(Map<String, Object> c, boolean replayed) {
        Map<String, Object> v = new LinkedHashMap<>(c);
        v.put("replayed", replayed);
        return v;
    }

    private void send(HttpExchange ex, int status, Object body) throws IOException {
        byte[] bytes = om.writeValueAsString(body).getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/json");
        try {
            ex.sendResponseHeaders(status, bytes.length);
            ex.getResponseBody().write(bytes);
        } catch (IOException ignored) {
            // cliente desistiu (timeout): exatamente o cenário que queremos simular
        } finally {
            ex.close();
        }
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
