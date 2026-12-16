package br.com.technapratica.techshop.saga;

import br.com.technapratica.techshop.orders.Order;
import br.com.technapratica.techshop.orders.OrderLifecycle;
import br.com.technapratica.techshop.orders.OrderRepository;
import br.com.technapratica.techshop.payments.PaymentSignals;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * Encaminha os resultados de pagamento. Pedido orquestrado → o orquestrador reage na hora.
 * Pedido coreografado → ninguém é chamado aqui: o consumidor de pedidos reage ao evento no Kafka.
 */
@Component
public class SagaRouter {
    private final OrderRepository orders;
    private final Orchestrator orchestrator;
    private final OrderLifecycle lifecycle;

    public SagaRouter(OrderRepository orders, Orchestrator orchestrator, OrderLifecycle lifecycle) {
        this.orders = orders;
        this.orchestrator = orchestrator;
        this.lifecycle = lifecycle;
    }

    @EventListener
    public void on(PaymentSignals.Succeeded s) {
        Order o = orders.get(s.orderId());
        if (o.orchestrated()) orchestrator.onPaymentSucceeded(s.orderId(), s.chargeId(), s.source());
    }

    @EventListener
    public void on(PaymentSignals.Failed s) {
        Order o = orders.get(s.orderId());
        if (o.orchestrated()) orchestrator.onPaymentFailed(s.orderId(), s.reason());
    }

    @EventListener
    public void on(PaymentSignals.Refunded s) {
        lifecycle.onRefundConfirmed(s.orderId(), s.mainCharge());
    }
}
