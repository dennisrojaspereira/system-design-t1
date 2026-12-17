package br.com.technapratica.techshop.orders;

import java.time.Instant;
import java.util.UUID;

public record Order(UUID id, String customerId, String sku, int quantity, long amountCents, String currency,
                    String status, String cancelReason, String sagaMode, String checkoutVersion,
                    String correlationId, String appVersion, Instant createdAt, Instant updatedAt) {

    public boolean orchestrated() {
        return "ORCHESTRATED".equals(sagaMode);
    }
}
