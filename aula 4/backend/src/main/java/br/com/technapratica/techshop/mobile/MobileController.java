package br.com.technapratica.techshop.mobile;

import br.com.technapratica.techshop.checkout.CheckoutService;
import br.com.technapratica.techshop.lab.LabSettings;
import br.com.technapratica.techshop.lab.S;
import br.com.technapratica.techshop.shared.Money;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * API consumida pelos aplicativos móveis. O backend novo atende apps antigos:
 * <ul>
 *   <li>Contrato v1 (app 1.x): {orderId, status, total} com o vocabulário antigo de status.</li>
 *   <li>Contrato v2 (app 2.x): os mesmos campos + campos novos OPCIONAIS (totalAmount, statusDetail, nextAction...).</li>
 *   <li>Estados novos (ex.: REFUND_PENDING) são traduzidos para app antigo quando mobile.legacy_translation=true.
 *       Desligue para ver o leitor tolerante do app antigo lidando com um status que ele não conhece.</li>
 * </ul>
 */
@RestController
@RequestMapping("/api/mobile")
public class MobileController {
    public record MobileCheckout(String customerId, String sku) {}

    private static final Set<String> V1_STATUSES = Set.of("CREATED", "PENDING", "CONFIRMED", "CANCELLED");

    private final CheckoutService checkout;
    private final LabSettings settings;

    public MobileController(CheckoutService checkout, LabSettings settings) {
        this.checkout = checkout;
        this.settings = settings;
    }

    @PostMapping("/checkout")
    public Map<String, Object> buy(@RequestBody MobileCheckout req, @RequestHeader(value = "X-App-Version", defaultValue = "1.0.0") String appVersion) {
        var cmd = new CheckoutService.CheckoutCommand(req.customerId(), req.sku() == null ? "CHARGER-065" : req.sku(), 1, null, appVersion, null);
        var r = checkout.checkout(cmd, null);
        @SuppressWarnings("unchecked")
        Map<String, Object> view = (Map<String, Object>) r.body();
        return render(view, appVersion);
    }

    @GetMapping("/orders/{id}")
    public Map<String, Object> get(@PathVariable UUID id, @RequestHeader(value = "X-App-Version", defaultValue = "1.0.0") String appVersion) {
        return render(checkout.view(id), appVersion);
    }

    private Map<String, Object> render(Map<String, Object> view, String appVersion) {
        int major = parseMajor(appVersion);
        String status = (String) view.get("status");
        long amount = ((Number) view.get("amountCents")).longValue();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("orderId", view.get("orderId"));
        if (major < 2) {
            String legacy = switch (status) {
                case "RESERVED", "PAYMENT_PENDING" -> "PENDING";
                default -> status;
            };
            if (settings.bool(S.LEGACY_TRANSLATION) && !V1_STATUSES.contains(legacy)) {
                legacy = switch (legacy) {
                    case "REFUND_PENDING", "REFUNDED" -> "CANCELLED";
                    default -> "PENDING";
                };
            }
            out.put("status", legacy);
            out.put("total", Money.toDecimal(amount));    // contrato v1: número em reais
            out.put("contract", "v1");
        } else {
            out.put("status", status);
            out.put("total", Money.toDecimal(amount));    // mantido por compatibilidade
            out.put("totalAmount", Map.of("amountCents", amount, "currency", view.get("currency")));
            out.put("statusDetail", detail(status, (String) view.get("cancelReason")));
            out.put("nextAction", Set.of("PAYMENT_PENDING", "RESERVED").contains(status) ? "RETRY_PAYMENT" : "NONE");
            out.put("checkoutVersion", view.get("checkoutVersion"));
            @SuppressWarnings("unchecked")
            Map<String, Object> res = (Map<String, Object>) view.get("reservation");
            if (res != null && "RESERVED".equals(res.get("status"))) out.put("reservationExpiresAt", res.get("expires_at"));
            out.put("contract", "v2");
        }
        out.put("servedTo", "app " + appVersion);
        return out;
    }

    private static String detail(String status, String reason) {
        return switch (status) {
            case "CONFIRMED" -> "Pagamento aprovado";
            case "PAYMENT_PENDING" -> "Pagamento em análise: não cobre de novo, nós avisamos";
            case "CANCELLED" -> "Pedido cancelado" + (reason == null ? "" : " (" + reason + ")");
            case "REFUND_PENDING" -> "Estorno em andamento";
            case "REFUNDED" -> "Valor devolvido à carteira";
            default -> "Processando";
        };
    }

    private static int parseMajor(String v) {
        try {
            return Integer.parseInt(v.split("\\.")[0]);
        } catch (Exception e) {
            return 1;
        }
    }
}
