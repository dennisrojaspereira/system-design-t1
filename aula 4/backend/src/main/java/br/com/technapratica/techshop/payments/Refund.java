package br.com.technapratica.techshop.payments;

import java.util.UUID;

public record Refund(UUID id, UUID intentId, UUID orderId, String chargeId, long amountCents, String currency,
                     String status, String reason, String pspIdempotencyKey, String pspRefundId, int attempts, String pspProvider) {}
