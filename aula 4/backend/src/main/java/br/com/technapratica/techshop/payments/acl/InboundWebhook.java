package br.com.technapratica.techshop.payments.acl;

/**
 * Webhook já verificado (assinatura e janela de tempo) e traduzido para o vocabulário do domínio.
 * {@code originalType} é o nome do evento no provedor, só para exibição.
 */
public record InboundWebhook(String provider, String eventId, Kind kind, String originalType, String reference, String chargeId,
                             String refundId, long amountCents, String currency) {

    public enum Kind { PAYMENT_SUCCEEDED, PAYMENT_FAILED, PAYMENT_PROCESSING, REFUND_SUCCEEDED, UNKNOWN }

    /** Assinatura inválida, fora da janela ou corpo malformado: o webhook não entra no domínio. */
    public static class Rejected extends RuntimeException {
        private final int httpStatus;
        private final String code;

        public Rejected(int httpStatus, String code, String message) {
            super(message);
            this.httpStatus = httpStatus;
            this.code = code;
        }

        public int httpStatus() { return httpStatus; }
        public String code() { return code; }
    }
}
