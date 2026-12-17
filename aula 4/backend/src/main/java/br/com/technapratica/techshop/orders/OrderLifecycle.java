package br.com.technapratica.techshop.orders;

import br.com.technapratica.techshop.events.DomainEvents;
import br.com.technapratica.techshop.inventory.InventoryService;
import br.com.technapratica.techshop.lab.Timeline;
import br.com.technapratica.techshop.observability.LabMetrics;
import br.com.technapratica.techshop.payments.IntentRepository;
import br.com.technapratica.techshop.payments.PaymentIntent;
import br.com.technapratica.techshop.payments.PaymentsService;
import br.com.technapratica.techshop.saga.SagaStore;
import br.com.technapratica.techshop.shared.Tx;
import org.springframework.stereotype.Service;

import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Regras de ciclo de vida do pedido. As mesmas regras são chamadas pelo orquestrador (síncrono)
 * e pelos consumidores da saga coreografada (eventos): muda QUEM decide quando, não O QUE acontece.
 */
@Service
public class OrderLifecycle {
    private final OrderRepository orders;
    private final InventoryService inventory;
    private final PaymentsService payments;
    private final IntentRepository intents;
    private final SagaStore sagas;
    private final DomainEvents events;
    private final Timeline timeline;
    private final LabMetrics metrics;
    private final Tx tx;

    public OrderLifecycle(OrderRepository orders, InventoryService inventory, PaymentsService payments, IntentRepository intents,
                          SagaStore sagas, DomainEvents events, Timeline timeline, LabMetrics metrics, Tx tx) {
        this.orders = orders;
        this.inventory = inventory;
        this.payments = payments;
        this.intents = intents;
        this.sagas = sagas;
        this.events = events;
        this.timeline = timeline;
        this.metrics = metrics;
        this.tx = tx;
    }

    /** Pagamento confirmado: confirma o pedido ou, se ele já foi cancelado, inicia o estorno (compensação). */
    public String onPaymentSucceeded(UUID orderId, String chargeId, String actor) {
        Order o = orders.get(orderId);
        if (Set.of(OrderStatus.CONFIRMED, OrderStatus.REFUND_PENDING, OrderStatus.REFUNDED).contains(o.status())) return null;
        if (OrderStatus.ACTIVE.contains(o.status())) {
            Boolean ok = tx.call(() -> {
                if (orders.transition(orderId, OrderStatus.ACTIVE, OrderStatus.CONFIRMED, null) == 0) return false;
                inventory.confirm(orderId);
                sagas.step(orderId, "CONFIRM_ORDER", "DONE", actor, "Pedido confirmado; reserva convertida em venda");
                sagas.status(orderId, "COMPLETED", null);
                return true;
            });
            if (Boolean.TRUE.equals(ok)) {
                timeline.event("ORDER_CONFIRMED", "checkout").flow("checkout>postgres").order(orderId).customer(o.customerId()).success()
                        .title("Pedido confirmado (" + o.customerId() + ")").detail("Saga concluída por " + actor).emit();
                return "pedido confirmado";
            }
            o = orders.get(orderId);   // perdeu a corrida para a expiração
        }
        if (OrderStatus.CANCELLED.equals(o.status())) {
            PaymentIntent in = intents.findByOrder(orderId).orElseThrow();
            String charge = chargeId != null ? chargeId : in.pspChargeId();
            timeline.event("COMPENSATION", "checkout").flow("checkout>payments>psp").order(orderId).warn()
                    .title("Pagamento chegou depois do cancelamento → estorno")
                    .detail("Pedido cancelado (" + o.cancelReason() + "), mas o PSP cobrou " + charge + ". Compensação: devolver o dinheiro.")
                    .emit();
            sagas.step(orderId, "REFUND_LATE_PAYMENT", "STARTED", actor, "Pedido " + o.cancelReason() + " e cobrança " + charge);
            sagas.status(orderId, "REFUNDING", null);
            payments.requestRefund(in.id(), charge, in.amountCents(), "PEDIDO_CANCELADO_ANTES_DA_CONFIRMACAO");
            return "estorno solicitado";
        }
        return null;
    }

    public boolean cancel(UUID orderId, String reason, boolean releaseStockInline, String actor) {
        Boolean ok = tx.call(() -> {
            if (orders.transition(orderId, OrderStatus.ACTIVE, OrderStatus.CANCELLED, reason) == 0) return false;
            Order o = orders.get(orderId);
            if (releaseStockInline && inventory.release(orderId, "RELEASED")) {
                sagas.step(orderId, "RELEASE_STOCK", "COMPENSATED", actor, "Estoque devolvido");
            }
            payments.cancelOpenIntent(orderId);
            sagas.step(orderId, "CANCEL_ORDER", "COMPENSATED", actor, reason);
            sagas.status(orderId, "COMPENSATED", reason);
            events.publish("OrderCancelled", orderId, o.sagaMode(), Map.of(
                    "reason", reason, "customerId", o.customerId(), "sku", o.sku(), "quantity", o.quantity()));
            return true;
        });
        if (Boolean.TRUE.equals(ok)) {
            timeline.event("ORDER_CANCELLED", "checkout").flow("checkout>postgres>outbox").order(orderId).warn()
                    .title("Pedido cancelado: " + reason).detail("Compensação executada por " + actor).emit();
        }
        return Boolean.TRUE.equals(ok);
    }

    /** Reserva vencida: devolve o estoque e cancela o pedido. O pagamento pode continuar DESCONHECIDO. */
    public boolean expire(UUID orderId) {
        String[] paymentStatus = new String[1];
        Boolean ok = tx.call(() -> {
            if (!inventory.release(orderId, "EXPIRED")) return false;
            Order o = orders.get(orderId);
            int rows = orders.transition(orderId, OrderStatus.ACTIVE, OrderStatus.CANCELLED, "RESERVA_EXPIRADA");
            paymentStatus[0] = intents.findByOrder(orderId).map(PaymentIntent::status).orElse("sem pagamento");
            payments.cancelOpenIntent(orderId);
            sagas.step(orderId, "EXPIRE_RESERVATION", "COMPENSATED", "reservation-expiry-job", "TTL vencido; estoque devolvido");
            sagas.status(orderId, "COMPENSATED", "RESERVA_EXPIRADA");
            if (rows > 0) {
                events.publish("OrderCancelled", orderId, o.sagaMode(), Map.of(
                        "reason", "RESERVA_EXPIRADA", "customerId", o.customerId(), "sku", o.sku(), "quantity", o.quantity()));
            }
            return true;
        });
        if (Boolean.TRUE.equals(ok)) {
            metrics.reservationExpired();
            timeline.event("RESERVATION_EXPIRED", "inventory").flow("inventory>postgres").order(orderId).warn()
                    .title("Reserva expirada: estoque devolvido")
                    .detail("Pedido cancelado. Pagamento: " + paymentStatus[0]
                            + ("UNKNOWN".equals(paymentStatus[0]) ? " — o PSP pode ter cobrado; a reconciliação vai descobrir." : ""))
                    .emit();
        }
        return Boolean.TRUE.equals(ok);
    }

    public void onRefundConfirmed(UUID orderId, boolean mainCharge) {
        if (!mainCharge) return;
        int rows = orders.transition(orderId, Set.of(OrderStatus.CONFIRMED, OrderStatus.REFUND_PENDING, OrderStatus.CANCELLED),
                OrderStatus.REFUNDED, null);
        if (rows > 0) {
            sagas.step(orderId, "REFUND", "DONE", "payments", "Dinheiro devolvido ao cliente");
            if ("REFUNDING".equals(sagas.statusOf(orderId))) sagas.status(orderId, "COMPENSATED", null);
        }
    }
}
