package br.com.technapratica.techshop.orders;

import java.util.Set;

public final class OrderStatus {
    private OrderStatus() {}

    public static final String CREATED = "CREATED";
    public static final String RESERVED = "RESERVED";
    public static final String PAYMENT_PENDING = "PAYMENT_PENDING";
    public static final String CONFIRMED = "CONFIRMED";
    public static final String CANCELLED = "CANCELLED";
    public static final String REFUND_PENDING = "REFUND_PENDING";
    public static final String REFUNDED = "REFUNDED";

    /** Pedido ainda em andamento: pode ser confirmado ou cancelado. */
    public static final Set<String> ACTIVE = Set.of(CREATED, RESERVED, PAYMENT_PENDING);
}
