package br.com.technapratica.techshop.lab;

import java.time.Instant;

public record TimelineEvent(long id, Instant at, String type, String component, String flow, String title,
                            String detail, String level, String correlationId, String orderId,
                            String paymentAttemptId, String eventId, String customerId) {}
