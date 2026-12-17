package br.com.technapratica.techshop.payments;

import java.time.Instant;
import java.util.UUID;

public record PaymentIntent(UUID id, UUID orderId, String customerId, long amountCents, String currency, String status,
                            String pspIdempotencyKey, String pspChargeId, String lastError, String checkoutVersion,
                            Instant createdAt, Instant updatedAt, String pspProvider) {}
