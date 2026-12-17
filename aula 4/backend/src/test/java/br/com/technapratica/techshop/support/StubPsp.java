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
 * PSP de teste em memória (servidor HTTP do próprio JDK). Implementa os DOIS contratos do fake-psp — PayFlow (/v1) e
 * NovaPay (/novapay/v2) — com idempotência por chave (separada por provedor), consulta por referência e estornos,
 * e falhas programáveis por chamada (a fila de modos vale para os dois provedores).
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
        server.createContext("/novapay/v2/payments", this::novaPayments);
        server.createContext("/novapay/v2/refunds", this::novaRefunds);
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

    public long approvedCharges(String provider) {
        return chargesByKey.values().stream().filter(c -> "APPROVED".equals(c.get("status")) && provider.equals(c.get("provider"))).count();
    }

    public List<Map<String, Object>> refunds(String provider) {
        return refundsByKey.values().stream().filter(r -> provider.equals(r.get("provider"))).toList();
    }

    private void charges(HttpExchange ex) throws IOException {
        if (ex.getRequestMethod().equals("GET")) {
            String q = Optional.ofNullable(ex.getRequestURI().getQuery()).orElse("");
            List<Map<String, Object>> all = chargesByKey.values().stream().filter(c -> "payflow".equals(c.get("provider"))).toList();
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
        charge.put("provider", "payflow");
        Map<String, Object> raced = chargesByKey.putIfAbsent(key, charge);
        if (raced != null) charge = raced;
        if (mode == Mode.TIMEOUT) sleep(timeoutSleepMs);
        send(ex, "APPROVED".equals(charge.get("status")) ? 200 : 402, view(charge, false));
    }

    private void refunds(HttpExchange ex) throws IOException {
        if (ex.getRequestMethod().equals("GET")) {
            send(ex, 200, refunds("payflow"));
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
        refund.put("provider", "payflow");
        if (refundsByKey.putIfAbsent(key, refund) == null) {
            chargesByKey.values().stream().filter(c -> chargeId.equals(c.get("id")))
                    .forEach(c -> c.put("refundedCents", ((Number) c.get("refundedCents")).longValue() + amount));
        }
        if (mode == Mode.TIMEOUT) sleep(timeoutSleepMs);
        send(ex, 200, refundsByKey.get(key));
    }

    // ---------------- NovaPay: outro contrato ----------------

    @SuppressWarnings("unchecked")
    private void novaPayments(HttpExchange ex) throws IOException {
        String path = ex.getRequestURI().getPath();
        if (path.endsWith("/refunds")) {
            novaRefund(ex, path.split("/")[4]);
            return;
        }
        if (ex.getRequestMethod().equals("GET")) {
            String q = Optional.ofNullable(ex.getRequestURI().getQuery()).orElse("");
            List<Map<String, Object>> all = chargesByKey.values().stream().filter(c -> "novapay".equals(c.get("provider"))).toList();
            if (q.startsWith("merchant_order=")) {
                String ref = q.substring("merchant_order=".length());
                all = all.stream().filter(c -> ref.equals(c.get("reference"))).toList();
            }
            send(ex, 200, Map.of("data", all.stream().map(StubPsp::novaView).toList(), "has_more", false));
            return;
        }
        String key = "novapay:" + ex.getRequestHeaders().getFirst("X-Request-Id");
        Map<String, Object> body = om.readValue(ex.getRequestBody(), Map.class);
        Map<String, Object> existing = chargesByKey.get(key);
        if (existing != null) {
            ex.getResponseHeaders().add("X-Idempotent-Replay", "true");
            send(ex, 200, novaView(existing));
            return;
        }
        Mode mode = Optional.ofNullable(nextCharges.poll()).orElse(Mode.APPROVE);
        if (mode == Mode.UNAVAILABLE) {
            ex.getResponseHeaders().add("Retry-After", "1");
            send(ex, 429, Map.of("error", Map.of("code", "RATE_LIMITED")));
            return;
        }
        Map<String, Object> amount = (Map<String, Object>) body.get("amount");
        Map<String, Object> charge = new LinkedHashMap<>();
        charge.put("id", "np_pay_" + UUID.randomUUID().toString().substring(0, 12));
        charge.put("reference", body.get("merchant_order"));
        charge.put("customer", ((Map<String, Object>) body.get("payer")).get("id"));
        charge.put("amountCents", new java.math.BigDecimal((String) amount.get("value")).movePointRight(2).longValueExact());
        charge.put("currency", amount.get("currency"));
        charge.put("status", mode == Mode.DECLINE ? "DECLINED" : "APPROVED");
        charge.put("idempotencyKey", ex.getRequestHeaders().getFirst("X-Request-Id"));
        charge.put("createdAt", Instant.now().toString());
        charge.put("refundedCents", 0L);
        charge.put("provider", "novapay");
        Map<String, Object> raced = chargesByKey.putIfAbsent(key, charge);
        if (raced != null) charge = raced;
        if (mode == Mode.TIMEOUT) sleep(timeoutSleepMs);
        // Recusa também é HTTP 200: só o campo state diz o resultado.
        send(ex, "APPROVED".equals(charge.get("status")) ? 201 : 200, novaView(charge));
    }

    @SuppressWarnings("unchecked")
    private void novaRefund(HttpExchange ex, String paymentId) throws IOException {
        String key = "novapay:" + ex.getRequestHeaders().getFirst("X-Request-Id");
        Map<String, Object> body = om.readValue(ex.getRequestBody(), Map.class);
        if (refundsByKey.containsKey(key)) {
            ex.getResponseHeaders().add("X-Idempotent-Replay", "true");
            send(ex, 200, novaRefundView(refundsByKey.get(key)));
            return;
        }
        Mode mode = Optional.ofNullable(nextRefunds.poll()).orElse(Mode.APPROVE);
        if (mode == Mode.UNAVAILABLE) {
            send(ex, 429, Map.of("error", Map.of("code", "RATE_LIMITED")));
            return;
        }
        long amount = new java.math.BigDecimal((String) ((Map<String, Object>) body.get("amount")).get("value")).movePointRight(2).longValueExact();
        Map<String, Object> refund = new LinkedHashMap<>();
        refund.put("id", "np_ref_" + UUID.randomUUID().toString().substring(0, 12));
        refund.put("chargeId", paymentId);
        refund.put("amountCents", amount);
        refund.put("status", "SUCCEEDED");
        refund.put("idempotencyKey", ex.getRequestHeaders().getFirst("X-Request-Id"));
        refund.put("createdAt", Instant.now().toString());
        refund.put("provider", "novapay");
        if (refundsByKey.putIfAbsent(key, refund) == null) {
            chargesByKey.values().stream().filter(c -> paymentId.equals(c.get("id")))
                    .forEach(c -> c.put("refundedCents", ((Number) c.get("refundedCents")).longValue() + amount));
        }
        if (mode == Mode.TIMEOUT) sleep(timeoutSleepMs);
        send(ex, 201, novaRefundView(refundsByKey.get(key)));
    }

    private void novaRefunds(HttpExchange ex) throws IOException {
        send(ex, 200, Map.of("data", refunds("novapay").stream().map(StubPsp::novaRefundView).toList(), "has_more", false));
    }

    private static Map<String, Object> novaMoney(Object cents, Object currency) {
        return Map.of("value", java.math.BigDecimal.valueOf(((Number) cents).longValue(), 2).toPlainString(), "currency", String.valueOf(currency));
    }

    private static Map<String, Object> novaView(Map<String, Object> c) {
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("payment_id", c.get("id"));
        v.put("merchant_order", c.get("reference"));
        v.put("payer", Map.of("id", String.valueOf(c.get("customer"))));
        v.put("amount", novaMoney(c.get("amountCents"), c.get("currency")));
        v.put("refunded_amount", novaMoney(c.get("refundedCents"), c.get("currency")));
        v.put("state", "APPROVED".equals(c.get("status")) ? "AUTHORIZED" : "REFUSED");
        v.put("request_id", c.get("idempotencyKey"));
        v.put("created_at", c.get("createdAt"));
        return v;
    }

    private static Map<String, Object> novaRefundView(Map<String, Object> r) {
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("refund_id", r.get("id"));
        v.put("payment_id", r.get("chargeId"));
        v.put("amount", novaMoney(r.get("amountCents"), "BRL"));
        v.put("state", "COMPLETED");
        v.put("request_id", r.get("idempotencyKey"));
        v.put("created_at", r.get("createdAt"));
        return v;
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
