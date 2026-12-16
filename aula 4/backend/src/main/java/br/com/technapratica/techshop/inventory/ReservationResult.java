package br.com.technapratica.techshop.inventory;

import java.time.Instant;
import java.util.UUID;

public record ReservationResult(boolean reserved, String strategy, int stockRead, int rowsAffected,
                                UUID reservationId, Instant expiresAt, String detail) {}
