package br.com.technapratica.techshop.saga;

import br.com.technapratica.techshop.events.DomainEvents;
import br.com.technapratica.techshop.inventory.InventoryService;
import br.com.technapratica.techshop.inventory.ReservationResult;
import br.com.technapratica.techshop.lab.LabSettings;
import br.com.technapratica.techshop.lab.S;
import br.com.technapratica.techshop.lab.Timeline;
import br.com.technapratica.techshop.orders.Order;
import br.com.technapratica.techshop.orders.OrderLifecycle;
import br.com.technapratica.techshop.orders.OrderRepository;
import br.com.technapratica.techshop.orders.OrderStatus;
import br.com.technapratica.techshop.payments.PaymentsService;
import br.com.technapratica.techshop.shared.Tx;
import org.springframework.stereotype.Service;

import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Saga ORQUESTRADA: um coordenador conhece todos os passos e chama cada módulo em ordem.
 * 1. criar pedido → 2. reservar estoque → 3. solicitar pagamento → 4. confirmar | compensar.
 * Cada passo é persistido em saga_steps; depois de uma queda, {@link #recover} retoma do passo certo.
 */
@Service
public class Orchestrator {
    public static final String ACTOR = "orquestrador";

    private final OrderRepository orders;
    private final InventoryService inventory;
    private final PaymentsService payments;
    private final OrderLifecycle lifecycle;
    private final SagaStore sagas;
    private final DomainEvents events;
    private final LabSettings settings;
    private final Timeline timeline;
    private final Tx tx;

    public Orchestrator(OrderRepository orders, InventoryService inventory, PaymentsService payments, OrderLifecycle lifecycle,
                        SagaStore sagas, DomainEvents events, LabSettings settings, Timeline timeline, Tx tx) {
        this.orders = orders;
        this.inventory = inventory;
        this.payments = payments;
        this.lifecycle = lifecycle;
        this.sagas = sagas;
        this.events = events;
        this.settings = settings;
        this.timeline = timeline;
        this.tx = tx;
    }

    public PaymentsService.PayResult run(UUID orderId, String raceId) {
        Order o = orders.get(orderId);
        sagas.step(orderId, "RESERVE_STOCK", "STARTED", ACTOR, null);
        ReservationResult r = inventory.reserve(orderId, o.sku(), o.quantity(), raceId);
        if (!r.reserved()) {
            sagas.step(orderId, "RESERVE_STOCK", "FAILED", ACTOR, r.detail());
            lifecycle.cancel(orderId, "SEM_ESTOQUE", false, ACTOR);
            return null;
        }
        markReserved(o, r.reservationId() == null ? null : r.reservationId().toString(), r.detail());
        if (settings.bool(S.SAGA_CRASH)) {
            settings.set(S.SAGA_CRASH, "false");
            timeline.event("SAGA_CRASH", "checkout").order(orderId).error()
                    .title("Orquestrador caiu depois de reservar o estoque")
                    .detail("Saga fica RUNNING no passo RESERVE_STOCK. Reinicie o backend ou clique em \"Retomar sagas\".").emit();
            return null;
        }
        return requestPayment(orderId);
    }

    private void markReserved(Order o, String reservationId, String detail) {
        tx.run(() -> {
            orders.transition(o.id(), Set.of(OrderStatus.CREATED), OrderStatus.RESERVED, null);
            sagas.step(o.id(), "RESERVE_STOCK", "DONE", ACTOR, detail);
            events.publish("StockReserved", o.id(), o.sagaMode(), Map.of(
                    "sku", o.sku(), "quantity", o.quantity(), "reservationId", String.valueOf(reservationId)));
        });
    }

    public PaymentsService.PayResult requestPayment(UUID orderId) {
        sagas.step(orderId, "REQUEST_PAYMENT", "STARTED", ACTOR, null);
        PaymentsService.PayResult r = payments.pay(orderId, ACTOR);
        switch (r.outcome()) {
            case UNKNOWN, UNAVAILABLE -> {
                sagas.step(orderId, "REQUEST_PAYMENT", "WAITING", ACTOR, r.message());
                sagas.status(orderId, "WAITING_PAYMENT", r.message());
            }
            default -> { /* sucesso e falha chegam pelos sinais (SagaRouter) */ }
        }
        return r;
    }

    public void onPaymentSucceeded(UUID orderId, String chargeId, String source) {
        sagas.step(orderId, "REQUEST_PAYMENT", "DONE", ACTOR, "cobrança " + chargeId + " (" + source + ")");
        lifecycle.onPaymentSucceeded(orderId, chargeId, ACTOR);
    }

    public void onPaymentFailed(UUID orderId, String reason) {
        sagas.step(orderId, "REQUEST_PAYMENT", "FAILED", ACTOR, reason);
        sagas.status(orderId, "COMPENSATING", reason);
        timeline.event("COMPENSATION", "checkout").flow("checkout>inventory>postgres").order(orderId).warn()
                .title("Saga orquestrada: compensando").detail("Pagamento falhou (" + reason + "): liberar estoque e cancelar pedido").emit();
        lifecycle.cancel(orderId, reason, true, ACTOR);
    }

    /** Retoma sagas orquestradas paradas no meio. Chamado no startup, pelo botão e periodicamente. */
    public int recover(String trigger, int olderThanSeconds) {
        int n = 0;
        for (UUID orderId : sagas.stuckOrchestrated(olderThanSeconds)) {
            Order o = orders.get(orderId);
            timeline.event("SAGA_RECOVERED", "checkout").order(orderId).warn()
                    .title("Retomando saga orquestrada (" + trigger + ")")
                    .detail("Estado persistido: pedido " + o.status() + ". Continuando do próximo passo.").emit();
            if (OrderStatus.CREATED.equals(o.status())) {
                Map<String, Object> res = inventory.reservationOf(orderId);
                if (res != null && "RESERVED".equals(res.get("status"))) {
                    markReserved(o, String.valueOf(res.get("id")), "reserva já existia (recuperada)");
                    requestPayment(orderId);
                } else {
                    run(orderId, null);
                }
            } else {
                requestPayment(orderId);
            }
            n++;
        }
        return n;
    }
}
