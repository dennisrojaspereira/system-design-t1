package br.com.technapratica.techshop.observability;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/** Métricas de negócio expostas em /actuator/prometheus (prefixo techshop_). */
@Component
public class LabMetrics {
    private final MeterRegistry registry;
    private final Counter ordersCreated;
    private final Counter duplicateCharges;
    private final Counter refunds;
    private final Counter reservationsExpired;
    private final Counter reconciliationFailures;
    private final Counter eventsLost;

    public final AtomicLong paymentsPending = new AtomicLong();
    public final AtomicLong paymentsPendingOldestSeconds = new AtomicLong();
    public final AtomicLong outboxPending = new AtomicLong();
    public final AtomicLong financialDivergences = new AtomicLong();
    public final AtomicLong divergenceAmountCents = new AtomicLong();
    public final AtomicLong ledgerImbalanceCents = new AtomicLong();
    public final AtomicLong pspDuplicateCharges = new AtomicLong();
    private final Map<String, AtomicLong> lag = new ConcurrentHashMap<>();

    public LabMetrics(MeterRegistry registry) {
        this.registry = registry;
        ordersCreated = Counter.builder("techshop.orders.created").description("Pedidos criados").register(registry);
        duplicateCharges = Counter.builder("techshop.payments.duplicate.detected").description("Cobranças duplicadas detectadas pela reconciliação").register(registry);
        refunds = Counter.builder("techshop.refunds.confirmed").description("Estornos confirmados").register(registry);
        reservationsExpired = Counter.builder("techshop.reservations.expired").description("Reservas expiradas").register(registry);
        reconciliationFailures = Counter.builder("techshop.reconciliation.failures").description("Execuções de reconciliação que falharam").register(registry);
        eventsLost = Counter.builder("techshop.events.lost").description("Eventos perdidos no dual write").register(registry);

        Gauge.builder("techshop.payments.pending", paymentsPending, AtomicLong::get).description("Pagamentos com resultado ainda desconhecido").register(registry);
        Gauge.builder("techshop.payments.pending.oldest.seconds", paymentsPendingOldestSeconds, AtomicLong::get).description("Idade do pagamento pendente mais antigo").register(registry);
        Gauge.builder("techshop.outbox.pending", outboxPending, AtomicLong::get).description("Eventos aguardando publicação na outbox").register(registry);
        Gauge.builder("techshop.financial.divergences", financialDivergences, AtomicLong::get).description("Referências com PSP e ledger divergentes").register(registry);
        Gauge.builder("techshop.financial.divergence.amount.cents", divergenceAmountCents, AtomicLong::get).description("Soma absoluta das divergências").register(registry);
        Gauge.builder("techshop.ledger.imbalance.cents", ledgerImbalanceCents, AtomicLong::get).description("Débitos - créditos no ledger (deve ser 0)").register(registry);
        Gauge.builder("techshop.psp.duplicate.charges", pspDuplicateCharges, AtomicLong::get).description("Pedidos com mais de uma cobrança aprovada no PSP").register(registry);
    }

    public void orderCreated() { ordersCreated.increment(); }

    public void payment(String result) {
        Counter.builder("techshop.payments").tag("result", result).description("Resultados de chamadas de pagamento").register(registry).increment();
    }

    /** Decisão da ACL: qual PSP atendeu e quem decidiu (flagsmith, intent fixado, padrão, fallback). */
    public void pspRoute(String provider, String source) {
        Counter.builder("techshop.psp.routing").tag("provider", provider).tag("source", source)
                .description("Pagamentos roteados por provedor").register(registry).increment();
    }

    public void pspCall(String provider, String result) {
        Counter.builder("techshop.psp.calls").tag("provider", provider).tag("result", result)
                .description("Chamadas de cobrança por provedor e resultado").register(registry).increment();
    }

    public void webhook(String result) {
        Counter.builder("techshop.webhooks").tag("result", result).register(registry).increment();
    }

    public void consumed(String group, String result) {
        Counter.builder("techshop.events.consumed").tag("group", group).tag("result", result).register(registry).increment();
    }

    public void duplicateCharge() { duplicateCharges.increment(); }
    public void refund() { refunds.increment(); }
    public void reservationExpired() { reservationsExpired.increment(); }
    public void reconciliationFailure() { reconciliationFailures.increment(); }
    public void eventLost() { eventsLost.increment(); }

    public void lag(String group, long value) {
        lag.computeIfAbsent(group, g -> {
            AtomicLong a = new AtomicLong();
            Gauge.builder("techshop.kafka.consumer.lag", a, AtomicLong::get).tag("group", g)
                    .description("Mensagens ainda não consumidas pelo grupo").register(registry);
            return a;
        }).set(value);
    }
}
