package br.com.technapratica.techshop.checkout;

import br.com.technapratica.techshop.events.DomainEvents;
import br.com.technapratica.techshop.flags.FeatureFlagService;
import br.com.technapratica.techshop.inventory.InventoryService;
import br.com.technapratica.techshop.lab.LabSettings;
import br.com.technapratica.techshop.lab.S;
import br.com.technapratica.techshop.lab.Timeline;
import br.com.technapratica.techshop.observability.LabMetrics;
import br.com.technapratica.techshop.orders.Order;
import br.com.technapratica.techshop.orders.OrderRepository;
import br.com.technapratica.techshop.orders.OrderStatus;
import br.com.technapratica.techshop.payments.PaymentsService;
import br.com.technapratica.techshop.saga.Orchestrator;
import br.com.technapratica.techshop.saga.SagaStore;
import br.com.technapratica.techshop.shared.Correlation;
import br.com.technapratica.techshop.shared.Money;
import br.com.technapratica.techshop.shared.NotFoundException;
import br.com.technapratica.techshop.shared.Tx;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Módulo Checkout: porta de entrada da compra. Cria o pedido e inicia a saga escolhida. */
@Service
public class CheckoutService {
    public record CheckoutCommand(String customerId, String sku, int quantity, String sagaMode, String appVersion, String raceId) {}

    private final JdbcTemplate jdbc;
    private final OrderRepository orders;
    private final SagaStore sagas;
    private final DomainEvents events;
    private final Orchestrator orchestrator;
    private final PaymentsService payments;
    private final InventoryService inventory;
    private final FeatureFlagService flags;
    private final LabSettings settings;
    private final Timeline timeline;
    private final LabMetrics metrics;
    private final Tx tx;

    public CheckoutService(JdbcTemplate jdbc, OrderRepository orders, SagaStore sagas, DomainEvents events, Orchestrator orchestrator,
                           PaymentsService payments, InventoryService inventory, FeatureFlagService flags, LabSettings settings,
                           Timeline timeline, LabMetrics metrics, Tx tx) {
        this.jdbc = jdbc;
        this.orders = orders;
        this.sagas = sagas;
        this.events = events;
        this.orchestrator = orchestrator;
        this.payments = payments;
        this.inventory = inventory;
        this.flags = flags;
        this.settings = settings;
        this.timeline = timeline;
        this.metrics = metrics;
        this.tx = tx;
    }

    public UUID createOrder(CheckoutCommand c) {
        if (c.quantity() <= 0) throw new IllegalArgumentException("Quantidade deve ser positiva");
        List<Map<String, Object>> customer = jdbc.queryForList("select id from customers where id = ?", c.customerId());
        if (customer.isEmpty()) throw new NotFoundException("Cliente não encontrado: " + c.customerId());
        List<Map<String, Object>> products = jdbc.queryForList("select name, price_cents, currency from products where sku = ?", c.sku());
        if (products.isEmpty()) throw new NotFoundException("Produto não encontrado: " + c.sku());
        Map<String, Object> p = products.get(0);
        String mode = c.sagaMode() == null || c.sagaMode().isBlank() ? settings.get(S.SAGA_MODE) : c.sagaMode().toUpperCase();
        if (!Set.of("ORCHESTRATED", "CHOREOGRAPHED").contains(mode)) throw new IllegalArgumentException("sagaMode inválido: " + mode);
        FeatureFlagService.Decision d = flags.evaluate("checkout_v2", c.customerId());
        String version = d.enabled() ? "v2" : "v1";
        long amount = ((Number) p.get("price_cents")).longValue() * c.quantity();
        UUID id = UUID.randomUUID();
        Order o = new Order(id, c.customerId(), c.sku(), c.quantity(), amount, (String) p.get("currency"), OrderStatus.CREATED, null,
                mode, version, Correlation.currentOrNew(), c.appVersion(), Instant.now(), Instant.now());
        tx.run(() -> {
            orders.insert(o);
            sagas.create(id, mode);
            sagas.step(id, "CREATE_ORDER", "DONE", "ORCHESTRATED".equals(mode) ? Orchestrator.ACTOR : "checkout", "Pedido criado");
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("customerId", c.customerId());
            data.put("sku", c.sku());
            data.put("quantity", c.quantity());
            data.put("amountCents", amount);
            data.put("currency", o.currency());
            data.put("checkoutVersion", version);
            events.publish("OrderCreated", id, mode, data);
        });
        metrics.orderCreated();
        timeline.event("ORDER_CREATED", "checkout").flow("checkout>postgres>outbox").order(id).customer(c.customerId())
                .title("Pedido criado (" + c.customerId() + ")")
                .detail(p.get("name") + " · " + Money.format(amount) + " · checkout " + version + " (" + d.reason() + ")").emit();
        timeline.event("SAGA_STARTED", "checkout").order(id)
                .title("ORCHESTRATED".equals(mode) ? "Saga orquestrada iniciada" : "Saga coreografada iniciada")
                .detail("ORCHESTRATED".equals(mode)
                        ? "O orquestrador vai chamar Inventory e Payments em sequência."
                        : "OrderCreated foi gravado na outbox; Inventory reage ao evento, depois Payments, depois Orders.")
                .emit();
        return id;
    }

    /** Fluxo completo usado pela API. existingOrderId != null quando é retry com a mesma Idempotency-Key. */
    public IdempotencyService.ApiResult checkout(CheckoutCommand c, String existingOrderId) {
        UUID id;
        String message = null;
        if (existingOrderId != null) {
            id = UUID.fromString(existingOrderId);
            Order o = orders.get(id);
            if (OrderStatus.ACTIVE.contains(o.status()) && o.orchestrated()) {
                message = orchestrator.requestPayment(id).message();
            }
        } else {
            id = createOrder(c);
            Order o = orders.get(id);
            if (o.orchestrated()) {
                PaymentsService.PayResult r = orchestrator.run(id, c.raceId());
                message = r == null ? null : r.message();
            }
        }
        return result(id, message);
    }

    /** "Pagar novamente": nova tentativa de pagamento do mesmo pedido. */
    public IdempotencyService.ApiResult pay(UUID orderId) {
        Order o = orders.get(orderId);
        PaymentsService.PayResult r = o.orchestrated() ? orchestrator.requestPayment(orderId) : payments.pay(orderId, "retry do cliente");
        return result(orderId, r.message());
    }

    public IdempotencyService.ApiResult refund(UUID orderId) {
        payments.refundOrder(orderId, "SOLICITADO_PELO_CLIENTE");
        return result(orderId, "Estorno solicitado");
    }

    private IdempotencyService.ApiResult result(UUID orderId, String message) {
        Map<String, Object> view = view(orderId);
        if (message != null) view.put("message", message);
        Order o = orders.get(orderId);
        boolean definitive = Set.of(OrderStatus.CONFIRMED, OrderStatus.CANCELLED, OrderStatus.REFUNDED).contains(o.status());
        int status = definitive ? 200 : 202;
        return new IdempotencyService.ApiResult(status, view, definitive, orderId.toString());
    }

    public Map<String, Object> view(UUID orderId) {
        Order o = orders.get(orderId);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("orderId", o.id());
        m.put("customerId", o.customerId());
        m.put("sku", o.sku());
        m.put("amountCents", o.amountCents());
        m.put("currency", o.currency());
        m.put("status", o.status());
        m.put("cancelReason", o.cancelReason());
        m.put("sagaMode", o.sagaMode());
        m.put("checkoutVersion", o.checkoutVersion());
        m.put("correlationId", o.correlationId());
        m.put("createdAt", o.createdAt());
        m.put("updatedAt", o.updatedAt());
        m.put("reservation", inventory.reservationOf(orderId));
        m.put("payment", payments.paymentView(orderId));
        m.put("saga", sagas.statusOf(orderId));
        return m;
    }
}
