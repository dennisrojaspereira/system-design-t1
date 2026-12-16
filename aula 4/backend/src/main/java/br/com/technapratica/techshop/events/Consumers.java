package br.com.technapratica.techshop.events;

import br.com.technapratica.techshop.inventory.InventoryService;
import br.com.technapratica.techshop.inventory.ReservationResult;
import br.com.technapratica.techshop.lab.LabSettings;
import br.com.technapratica.techshop.lab.S;
import br.com.technapratica.techshop.ledger.LedgerService;
import br.com.technapratica.techshop.orders.Order;
import br.com.technapratica.techshop.orders.OrderLifecycle;
import br.com.technapratica.techshop.orders.OrderRepository;
import br.com.technapratica.techshop.orders.OrderStatus;
import br.com.technapratica.techshop.payments.PaymentsService;
import br.com.technapratica.techshop.saga.SagaStore;
import br.com.technapratica.techshop.shared.Money;
import br.com.technapratica.techshop.shared.Tx;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Consumidores dos módulos. Na saga COREOGRAFADA eles são o fluxo:
 * OrderCreated → inventory reserva → StockReserved → payments cobra → PaymentConfirmed → orders confirma.
 * Na saga ORQUESTRADA eles só fazem projeções (ledger, notificações, analytics): o orquestrador é o dono do fluxo.
 */
@Component
public class Consumers {
    private final ConsumerSupport support;
    private final OrderRepository orders;
    private final OrderLifecycle lifecycle;
    private final InventoryService inventory;
    private final PaymentsService payments;
    private final LedgerService ledger;
    private final SagaStore sagas;
    private final DomainEvents events;
    private final LabSettings settings;
    private final JdbcTemplate jdbc;
    private final Tx tx;

    public Consumers(ConsumerSupport support, OrderRepository orders, OrderLifecycle lifecycle, InventoryService inventory,
                     PaymentsService payments, LedgerService ledger, SagaStore sagas, DomainEvents events, LabSettings settings,
                     JdbcTemplate jdbc, Tx tx) {
        this.support = support;
        this.orders = orders;
        this.lifecycle = lifecycle;
        this.inventory = inventory;
        this.payments = payments;
        this.ledger = ledger;
        this.sagas = sagas;
        this.events = events;
        this.settings = settings;
        this.jdbc = jdbc;
        this.tx = tx;
    }

    private Optional<Order> choreographed(EventEnvelope e) {
        if (!"CHOREOGRAPHED".equals(e.sagaMode())) return Optional.empty();
        return orders.find(e.orderUuid());
    }

    // ---------------- Inventory ----------------
    @KafkaListener(id = "inventory", groupId = "inventory-service", autoStartup = "${techshop.kafka.enabled}",
            topics = {Topics.ORDER_CREATED, Topics.ORDER_CANCELLED})
    public void inventory(ConsumerRecord<String, String> rec) {
        support.outsideTx("inventory-service", rec, e -> {
            Optional<Order> maybe = choreographed(e);
            if (maybe.isEmpty()) return null;
            Order o = maybe.get();
            if ("OrderCreated".equals(e.eventType())) {
                if (!OrderStatus.CREATED.equals(o.status())) return null;
                sagas.step(o.id(), "RESERVE_STOCK", "STARTED", "inventory-service", "reagiu a OrderCreated");
                ReservationResult r = inventory.reserve(o.id(), o.sku(), o.quantity(), null);
                if (!r.reserved()) {
                    sagas.step(o.id(), "RESERVE_STOCK", "FAILED", "inventory-service", r.detail());
                    lifecycle.cancel(o.id(), "SEM_ESTOQUE", false, "inventory-service");
                    return "sem estoque → OrderCancelled";
                }
                tx.run(() -> {
                    orders.transition(o.id(), Set.of(OrderStatus.CREATED), OrderStatus.RESERVED, null);
                    sagas.step(o.id(), "RESERVE_STOCK", "DONE", "inventory-service", r.detail());
                    events.publish("StockReserved", o.id(), o.sagaMode(), Map.of(
                            "sku", o.sku(), "quantity", o.quantity(), "reservationId", r.reservationId().toString()));
                });
                return "estoque reservado → StockReserved";
            }
            if ("OrderCancelled".equals(e.eventType())) {
                Boolean released = tx.call(() -> inventory.release(o.id(), "RELEASED"));
                if (Boolean.TRUE.equals(released)) {
                    sagas.step(o.id(), "RELEASE_STOCK", "COMPENSATED", "inventory-service", "reagiu a OrderCancelled");
                    return "estoque devolvido (compensação)";
                }
            }
            return null;
        });
    }

    // ---------------- Payments ----------------
    @KafkaListener(id = "payments", groupId = "payments-service", autoStartup = "${techshop.kafka.enabled}",
            topics = {Topics.STOCK_RESERVED})
    public void payments(ConsumerRecord<String, String> rec) {
        support.outsideTx("payments-service", rec, e -> {
            Optional<Order> maybe = choreographed(e);
            if (maybe.isEmpty() || !OrderStatus.ACTIVE.contains(maybe.get().status())) return null;
            UUID id = maybe.get().id();
            sagas.step(id, "REQUEST_PAYMENT", "STARTED", "payments-service", "reagiu a StockReserved");
            PaymentsService.PayResult r = payments.pay(id, "payments-service");
            if (r.outcome() == PaymentsService.Outcome.SUCCEEDED) {
                sagas.step(id, "REQUEST_PAYMENT", "DONE", "payments-service", "cobrança " + r.chargeId() + " → PaymentConfirmed");
            }
            if (r.outcome() == PaymentsService.Outcome.UNKNOWN || r.outcome() == PaymentsService.Outcome.UNAVAILABLE) {
                sagas.step(id, "REQUEST_PAYMENT", "WAITING", "payments-service", r.message());
                sagas.status(id, "WAITING_PAYMENT", r.message());
            }
            return "pagamento: " + r.outcome();
        });
    }

    // ---------------- Orders ----------------
    @KafkaListener(id = "orders", groupId = "orders-service", autoStartup = "${techshop.kafka.enabled}",
            topics = {Topics.PAYMENT_CONFIRMED, Topics.PAYMENT_FAILED, Topics.REFUND_CONFIRMED})
    public void orders(ConsumerRecord<String, String> rec) {
        support.outsideTx("orders-service", rec, e -> {
            Optional<Order> maybe = choreographed(e);
            if (maybe.isEmpty()) return null;
            UUID id = maybe.get().id();
            return switch (e.eventType()) {
                case "PaymentConfirmed" -> {
                    if (Boolean.TRUE.equals(e.data().get("extraCharge"))) yield null;
                    yield lifecycle.onPaymentSucceeded(id, e.str("chargeId"), "orders-service");
                }
                case "PaymentFailed" -> {
                    sagas.step(id, "REQUEST_PAYMENT", "FAILED", "orders-service", e.str("reason"));
                    yield lifecycle.cancel(id, e.str("reason"), false, "orders-service") ? "pedido cancelado → OrderCancelled" : null;
                }
                case "RefundConfirmed" -> {
                    lifecycle.onRefundConfirmed(id, Boolean.TRUE.equals(e.data().get("mainCharge")));
                    yield "pedido marcado como estornado";
                }
                default -> null;
            };
        });
    }

    // ---------------- Ledger ----------------
    @KafkaListener(id = "ledger", groupId = "ledger-service", autoStartup = "${techshop.kafka.enabled}",
            topics = {Topics.PAYMENT_CONFIRMED, Topics.REFUND_CONFIRMED})
    public void ledger(ConsumerRecord<String, String> rec) {
        if (settings.bool(S.LEDGER_FAIL)) {
            throw new IllegalStateException("Falha simulada no consumidor do ledger (banco do ledger fora do ar)");
        }
        support.inTx("ledger-service", rec, e -> {
            long amount = e.num("amountCents");
            if (amount <= 0) throw new IllegalArgumentException("Evento inválido: valor " + amount + " não pode ser lançado");
            boolean idem = settings.bool(S.IDEMPOTENCY);
            UUID intentId = UUID.fromString(e.str("intentId"));
            String customer = e.str("customerId");
            String currency = e.str("currency");
            if ("PaymentConfirmed".equals(e.eventType())) {
                String key = idem ? "charge:" + e.str("chargeId") : "event:" + e.eventId();
                boolean posted = ledger.postPayment(key, intentId, e.str("chargeId"), customer, amount, currency,
                        "Compra · pedido " + e.orderId().substring(0, 8) + " · cobrança " + e.str("chargeId"));
                if (!posted) return "lançamento já existia (chave " + key + ")";
                ledger.timelinePosted("Ledger: DÉBITO wallet:" + customer + " / CRÉDITO merchant:techshop",
                        e.orderUuid(), Money.format(amount) + " · chave " + key);
                return "lançado " + Money.format(amount) + " (chave " + key + ")";
            }
            if ("RefundConfirmed".equals(e.eventType())) {
                String key = idem ? "refund:" + e.str("refundId") : "event:" + e.eventId();
                boolean posted = ledger.postRefund(key, intentId, e.str("pspRefundId"), customer, amount, currency,
                        "Estorno · pedido " + e.orderId().substring(0, 8) + " · cobrança " + e.str("chargeId"));
                if (!posted) return "estorno já lançado (chave " + key + ")";
                ledger.timelinePosted("Ledger: lançamento compensatório do estorno",
                        e.orderUuid(), "DÉBITO merchant:techshop / CRÉDITO wallet:" + customer + " · " + Money.format(amount));
                return "estorno lançado " + Money.format(amount);
            }
            return null;
        });
    }

    // ---------------- Notifications ----------------
    @KafkaListener(id = "notifications", groupId = "notifications-service", autoStartup = "${techshop.kafka.enabled}",
            topics = {Topics.PAYMENT_CONFIRMED, Topics.ORDER_CANCELLED, Topics.REFUND_CONFIRMED})
    public void notifications(ConsumerRecord<String, String> rec) {
        support.inTx("notifications-service", rec, e -> {
            String customer = e.str("customerId");
            if (customer == null || Boolean.TRUE.equals(e.data().get("extraCharge"))) return null;
            if (orders.find(e.orderUuid()).isEmpty()) return null;
            String msg = switch (e.eventType()) {
                case "PaymentConfirmed" -> "Pagamento de " + Money.format(e.num("amountCents")) + " confirmado. Seu pedido está a caminho!";
                case "OrderCancelled" -> "Seu pedido foi cancelado (" + e.str("reason") + ").";
                case "RefundConfirmed" -> "Estorno de " + Money.format(e.num("amountCents")) + " devolvido à sua carteira.";
                default -> null;
            };
            if (msg == null) return null;
            int n = jdbc.update("insert into notifications(id, event_id, customer_id, channel, message) values (?,?,?, 'push', ?) on conflict (event_id) do nothing",
                    UUID.randomUUID(), e.eventId(), customer, msg);
            return n == 1 ? "notificação para " + customer : null;
        });
    }

    // ---------------- Analytics (projeção reconstruível, sem deduplicação) ----------------
    @KafkaListener(id = "analytics", groupId = "analytics-service", autoStartup = "${techshop.kafka.enabled}", concurrency = "3",
            topics = {Topics.ORDER_CREATED, Topics.STOCK_RESERVED, Topics.PAYMENT_CONFIRMED, Topics.PAYMENT_FAILED,
                    Topics.ORDER_CANCELLED, Topics.REFUND_REQUESTED, Topics.REFUND_CONFIRMED})
    public void analytics(ConsumerRecord<String, String> rec) throws InterruptedException {
        int delay = settings.integer(S.ANALYTICS_DELAY);
        if (delay > 0) Thread.sleep(delay);
        String type = Topics.BY_TYPE.entrySet().stream().filter(en -> en.getValue().equals(rec.topic()))
                .map(Map.Entry::getKey).findFirst().orElse(rec.topic());
        jdbc.update("""
                insert into analytics_counters(event_type, total) values (?, 1)
                on conflict (event_type) do update set total = analytics_counters.total + 1, updated_at = now()
                """, type);
        jdbc.update("insert into consumed_log(consumer_group, event_type, topic, kafka_partition, kafka_offset, result) values ('analytics-service',?,?,?,?, 'APPLIED')",
                type, rec.topic(), rec.partition(), rec.offset());
    }
}
