package br.com.technapratica.techshop.payments.acl;

import java.util.List;
import java.util.Map;

/**
 * Porta da camada anticorrupção: o que o domínio de pagamentos precisa de um PSP, na linguagem do domínio.
 * Cada provedor tem um adaptador que traduz requisições, respostas, erros e webhooks.
 * <p>
 * Contrato de erros (igual para todos os provedores):
 * {@link br.com.technapratica.techshop.payments.PspExceptions.Timeout} = resultado desconhecido;
 * {@link br.com.technapratica.techshop.payments.PspExceptions.Unavailable} = nada foi processado, seguro repetir;
 * {@link br.com.technapratica.techshop.payments.PspExceptions.Rejected} = requisição inválida.
 */
public interface PspAdapter {

    /** Identificador estável do provedor, gravado no Payment Intent: payflow | novapay. */
    String provider();

    String displayName();

    /** Recusa financeira volta como {@link GatewayCharge} com status DECLINED, nunca como exceção. */
    GatewayCharge charge(String idempotencyKey, ChargeRequest request);

    GatewayRefund refund(String idempotencyKey, String chargeId, long amountCents, String currency);

    List<GatewayCharge> chargesByReference(String reference);

    List<GatewayCharge> allCharges();

    List<GatewayRefund> allRefunds();

    /** Verifica a assinatura no formato do provedor e traduz o evento. Lança {@link InboundWebhook.Rejected}. */
    InboundWebhook verifyWebhook(String rawBody, Map<String, String> headers);
}
