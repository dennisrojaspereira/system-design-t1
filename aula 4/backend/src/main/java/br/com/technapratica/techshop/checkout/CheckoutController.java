package br.com.technapratica.techshop.checkout;

import br.com.technapratica.techshop.orders.Order;
import br.com.technapratica.techshop.orders.OrderRepository;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;
import java.util.UUID;

@RestController
public class CheckoutController {
    public record CheckoutRequest(String customerId, String sku, Integer quantity, String sagaMode) {}

    private final CheckoutService checkout;
    private final IdempotencyService idempotency;
    private final OrderRepository orders;

    public CheckoutController(CheckoutService checkout, IdempotencyService idempotency, OrderRepository orders) {
        this.checkout = checkout;
        this.idempotency = idempotency;
        this.orders = orders;
    }

    @PostMapping("/api/checkout")
    public ResponseEntity<Object> checkout(@RequestBody CheckoutRequest req,
                                           @RequestHeader(value = "Idempotency-Key", required = false) String key,
                                           @RequestHeader(value = "X-App-Version", required = false) String appVersion,
                                           @RequestHeader(value = "X-Lab-Race", required = false) String raceId) {
        var cmd = new CheckoutService.CheckoutCommand(req.customerId(), req.sku() == null ? "HEADPHONE-001" : req.sku(),
                req.quantity() == null ? 1 : req.quantity(), req.sagaMode(), appVersion, raceId);
        return idempotency.execute("checkout", key, req, existing -> checkout.checkout(cmd, existing));
    }

    @PostMapping("/api/orders/{id}/pay")
    public ResponseEntity<Object> pay(@PathVariable UUID id, @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        return idempotency.execute("pay:" + id, key, Map.of("orderId", id.toString()), existing -> checkout.pay(id));
    }

    @PostMapping("/api/orders/{id}/refund")
    public ResponseEntity<Object> refund(@PathVariable UUID id, @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        return idempotency.execute("refund:" + id, key, Map.of("orderId", id.toString()), existing -> checkout.refund(id));
    }

    @GetMapping("/api/orders/{id}")
    public Map<String, Object> get(@PathVariable UUID id) {
        return checkout.view(id);
    }

    @GetMapping("/api/orders")
    public List<Map<String, Object>> recent(@RequestParam(defaultValue = "15") int limit) {
        return orders.recent(Math.min(limit, 100)).stream().map(Order::id).map(checkout::view).toList();
    }
}
