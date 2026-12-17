package br.com.technapratica.techshop.payments.acl;

/**
 * Cobrança no modelo do TechShop, independente do provedor: valores em centavos, status APPROVED | DECLINED.
 * Nenhum formato de PSP (decimal em string, AUTHORIZED/REFUSED, payment_id...) passa daqui para dentro.
 */
public record GatewayCharge(String provider, String id, String reference, String customer, long amountCents, String currency,
                            String status, String idempotencyKey, String createdAt, boolean replayed, long refundedCents) {
    public static final String APPROVED = "APPROVED";
    public static final String DECLINED = "DECLINED";

    public boolean approved() {
        return APPROVED.equals(status);
    }
}
