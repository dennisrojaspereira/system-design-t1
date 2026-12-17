package br.com.technapratica.techshop.payments.acl;

import br.com.technapratica.techshop.payments.PspExceptions;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Fachada da camada anticorrupção: o domínio fala com "o PSP do intent", sem conhecer contratos.
 * Consultas da reconciliação e do painel financeiro somam TODOS os provedores: uma cobrança duplicada
 * pode estar em um PSP diferente do que o intent registra.
 */
@Component
public class PaymentGateway {
    private final Map<String, PspAdapter> adapters = new LinkedHashMap<>();

    public PaymentGateway(List<PspAdapter> adapters) {
        adapters.forEach(a -> this.adapters.put(a.provider(), a));
    }

    public boolean supports(String provider) {
        return provider != null && adapters.containsKey(provider);
    }

    public PspAdapter adapter(String provider) {
        PspAdapter a = adapters.get(provider == null ? "payflow" : provider);
        if (a == null) throw new PspExceptions.Rejected("provedor desconhecido: " + provider);
        return a;
    }

    public Collection<PspAdapter> all() {
        return adapters.values();
    }

    public String displayName(String provider) {
        PspAdapter a = adapters.get(provider);
        return a == null ? String.valueOf(provider) : a.displayName();
    }

    public GatewayCharge charge(String provider, String idempotencyKey, ChargeRequest request) {
        return adapter(provider).charge(idempotencyKey, request);
    }

    public GatewayRefund refund(String provider, String idempotencyKey, String chargeId, long amountCents, String currency) {
        return adapter(provider).refund(idempotencyKey, chargeId, amountCents, currency);
    }

    public List<GatewayCharge> chargesByReference(String reference) {
        List<GatewayCharge> out = new ArrayList<>();
        for (PspAdapter a : adapters.values()) out.addAll(a.chargesByReference(reference));
        return out;
    }

    public List<GatewayCharge> allCharges() {
        List<GatewayCharge> out = new ArrayList<>();
        for (PspAdapter a : adapters.values()) out.addAll(a.allCharges());
        return out;
    }

    public List<GatewayRefund> allRefunds() {
        List<GatewayRefund> out = new ArrayList<>();
        for (PspAdapter a : adapters.values()) out.addAll(a.allRefunds());
        return out;
    }

    public InboundWebhook verifyWebhook(String provider, String rawBody, Map<String, String> headers) {
        return adapter(provider).verifyWebhook(rawBody, headers);
    }
}
