package br.com.technapratica.techshop.payments.acl;

import br.com.technapratica.techshop.flags.FlagsmithClient;
import br.com.technapratica.techshop.lab.LabSettings;
import br.com.technapratica.techshop.lab.S;
import br.com.technapratica.techshop.observability.LabMetrics;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Decide QUAL PSP atende um cliente. Quem decide é o Flagsmith (flag multivariada psp_provider, rollout por porcentagem);
 * o roteador só garante que a resposta seja um provedor conhecido e que o checkout nunca pare por causa do Flagsmith:
 * <ul>
 *   <li>flag desligada → todos no provedor padrão (kill switch do PSP novo);</li>
 *   <li>Flagsmith fora do ar ou lento → provedor padrão (fallback), sem erro para o cliente;</li>
 *   <li>valor desconhecido na flag → provedor padrão.</li>
 * </ul>
 * A decisão vale para o PRIMEIRO pagamento do intent. Os retries usam o provedor gravado no intent (ver PaymentsService):
 * a Idempotency-Key só protege dentro do mesmo PSP.
 */
@Component
public class PspRouter {

    public record Decision(String provider, String source, String detail) {}

    private final FlagsmithClient flagsmith;
    private final PaymentGateway gateway;
    private final LabSettings settings;
    private final LabMetrics metrics;

    public PspRouter(FlagsmithClient flagsmith, PaymentGateway gateway, LabSettings settings, LabMetrics metrics) {
        this.flagsmith = flagsmith;
        this.gateway = gateway;
        this.settings = settings;
        this.metrics = metrics;
    }

    public Decision decide(String customerId) {
        Decision d = evaluate(customerId);
        metrics.pspRoute(d.provider(), d.source());
        return d;
    }

    private Decision evaluate(String customerId) {
        String fallback = defaultProvider();
        if (!flagsmith.configured()) {
            return new Decision(fallback, "default", "Flagsmith não configurado: provedor padrão " + fallback);
        }
        try {
            if (settings.bool(S.FLAGSMITH_DOWN)) throw new FlagsmithClient.Unavailable("queda simulada no painel de falhas");
            FlagsmithClient.Evaluation e = flagsmith.evaluate(FlagsmithClient.PSP_FLAG, customerId);
            if (!e.enabled()) {
                return new Decision(fallback, "flag-off", "Flag " + FlagsmithClient.PSP_FLAG + " desligada no Flagsmith: todos no " + fallback);
            }
            if (e.value() == null || !gateway.supports(e.value())) {
                return new Decision(fallback, "fallback", "Valor desconhecido na flag (" + e.value() + "): usando " + fallback);
            }
            return new Decision(e.value(), "flagsmith", "Flagsmith: " + FlagsmithClient.PSP_FLAG + " = " + e.value() + " para " + customerId);
        } catch (FlagsmithClient.Unavailable ex) {
            return new Decision(fallback, "fallback", "Flagsmith indisponível (" + ex.getMessage() + "): usando " + fallback);
        }
    }

    public String defaultProvider() {
        String p = settings.get(S.PSP_DEFAULT_PROVIDER);
        return gateway.supports(p) ? p : "payflow";
    }

    /** Estado para a interface: rollout atual e para onde Lia e Rafa iriam agora. */
    public Map<String, Object> status() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("flagsmithConfigured", flagsmith.configured());
        m.put("flagsmithReady", flagsmith.adminReady());
        m.put("flagsmithUrl", flagsmith.url());
        m.put("flagsmithError", flagsmith.lastError());
        m.put("defaultProvider", defaultProvider());
        m.put("sticky", settings.bool(S.PSP_STICKY));
        m.put("flagsmithDown", settings.bool(S.FLAGSMITH_DOWN));
        try {
            m.put("rollout", flagsmith.adminReady() ? flagsmith.rollout() : null);
        } catch (RuntimeException e) {
            m.put("rollout", null);
            m.put("flagsmithError", e.getMessage());
        }
        Map<String, Object> preview = new LinkedHashMap<>();
        for (String c : new String[]{"lia", "rafa"}) preview.put(c, evaluate(c));
        m.put("preview", preview);
        return m;
    }
}
