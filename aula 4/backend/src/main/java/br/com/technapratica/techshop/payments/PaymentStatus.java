package br.com.technapratica.techshop.payments;

import java.util.Map;
import java.util.Set;

/**
 * Máquina de estados do Payment Intent.
 * <pre>
 * REQUIRES_PAYMENT → PROCESSING → SUCCEEDED → REFUND_PENDING → REFUNDED
 *                          ├──→ UNKNOWN (timeout: o PSP pode ter cobrado) ──→ SUCCEEDED | REQUIRES_PAYMENT
 *                          └──→ FAILED (recusa financeira)
 * </pre>
 * O "rank" impede regressão: um evento atrasado de rank menor nunca desfaz um estado mais avançado.
 */
public final class PaymentStatus {
    private PaymentStatus() {}

    public static final String REQUIRES_PAYMENT = "REQUIRES_PAYMENT";
    public static final String PROCESSING = "PROCESSING";
    public static final String UNKNOWN = "UNKNOWN";
    public static final String SUCCEEDED = "SUCCEEDED";
    public static final String FAILED = "FAILED";
    public static final String CANCELLED = "CANCELLED";
    public static final String REFUND_PENDING = "REFUND_PENDING";
    public static final String REFUNDED = "REFUNDED";

    public static final Set<String> PAID = Set.of(SUCCEEDED, REFUND_PENDING, REFUNDED);
    public static final Set<String> OPEN = Set.of(REQUIRES_PAYMENT, PROCESSING, UNKNOWN);

    private static final Map<String, Integer> RANK = Map.of(
            REQUIRES_PAYMENT, 0, PROCESSING, 1, UNKNOWN, 1, CANCELLED, 1,
            FAILED, 2, SUCCEEDED, 2, REFUND_PENDING, 3, REFUNDED, 4);

    public static int rank(String status) {
        return RANK.getOrDefault(status, 0);
    }

    /** Status que um evento do PSP quer aplicar. */
    /** Estado-alvo de um webhook já traduzido pela ACL (independe do provedor). */
    public static String fromWebhook(br.com.technapratica.techshop.payments.acl.InboundWebhook.Kind kind) {
        return switch (kind) {
            case PAYMENT_PROCESSING -> PROCESSING;
            case PAYMENT_SUCCEEDED -> SUCCEEDED;
            case PAYMENT_FAILED -> FAILED;
            case REFUND_SUCCEEDED -> REFUNDED;
            case UNKNOWN -> null;
        };
    }
}
