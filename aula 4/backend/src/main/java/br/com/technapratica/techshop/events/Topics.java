package br.com.technapratica.techshop.events;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Um tópico por tipo de evento. Chave da mensagem = orderId → ordem garantida por pedido dentro da partição. */
public final class Topics {
    private Topics() {}

    public static final String ORDER_CREATED = "techshop.order-created";
    public static final String STOCK_RESERVED = "techshop.stock-reserved";
    public static final String PAYMENT_CONFIRMED = "techshop.payment-confirmed";
    public static final String PAYMENT_FAILED = "techshop.payment-failed";
    public static final String ORDER_CANCELLED = "techshop.order-cancelled";
    public static final String REFUND_REQUESTED = "techshop.refund-requested";
    public static final String REFUND_CONFIRMED = "techshop.refund-confirmed";
    public static final String DLT_SUFFIX = ".DLT";
    public static final int PARTITIONS = 3;

    public static final Map<String, String> BY_TYPE = new LinkedHashMap<>();
    static {
        BY_TYPE.put("OrderCreated", ORDER_CREATED);
        BY_TYPE.put("StockReserved", STOCK_RESERVED);
        BY_TYPE.put("PaymentConfirmed", PAYMENT_CONFIRMED);
        BY_TYPE.put("PaymentFailed", PAYMENT_FAILED);
        BY_TYPE.put("OrderCancelled", ORDER_CANCELLED);
        BY_TYPE.put("RefundRequested", REFUND_REQUESTED);
        BY_TYPE.put("RefundConfirmed", REFUND_CONFIRMED);
    }

    public static String of(String eventType) {
        String t = BY_TYPE.get(eventType);
        if (t == null) throw new IllegalArgumentException("Tipo de evento sem tópico: " + eventType);
        return t;
    }

    public static List<String> all() {
        return List.copyOf(BY_TYPE.values());
    }

    public static List<String> dlts() {
        return all().stream().map(t -> t + DLT_SUFFIX).toList();
    }
}
