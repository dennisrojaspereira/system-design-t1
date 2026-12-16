package br.com.technapratica.techshop.payments;

import java.util.UUID;

/**
 * Sinais internos (ApplicationEvent, síncronos, depois do COMMIT). Desacoplam Payments de quem coordena a saga:
 * Payments não sabe se o pedido é orquestrado ou coreografado.
 */
public final class PaymentSignals {
    private PaymentSignals() {}

    public record Succeeded(UUID orderId, UUID intentId, String chargeId, String source) {}

    public record Failed(UUID orderId, UUID intentId, String reason, String source) {}

    public record Refunded(UUID orderId, UUID intentId, boolean mainCharge) {}
}
