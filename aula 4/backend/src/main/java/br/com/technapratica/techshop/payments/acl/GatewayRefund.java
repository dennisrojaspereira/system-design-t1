package br.com.technapratica.techshop.payments.acl;

/** Estorno no modelo do TechShop. status: SUCCEEDED | FAILED. */
public record GatewayRefund(String provider, String id, String chargeId, long amountCents, String status, String idempotencyKey,
                            String createdAt, boolean replayed) {}
