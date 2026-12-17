package br.com.technapratica.techshop.observability;

import br.com.technapratica.techshop.reconciliation.ReconciliationService;
import br.com.technapratica.techshop.payments.acl.GatewayCharge;
import br.com.technapratica.techshop.payments.acl.PaymentGateway;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Atualiza os gauges de negócio a partir do estado real (banco + PSP). */
@Component
public class MetricsRefresher {
    private final JdbcTemplate jdbc;
    private final LabMetrics metrics;
    private final ReconciliationService reconciliation;
    private final PaymentGateway psp;
    private final boolean enabled;

    public MetricsRefresher(JdbcTemplate jdbc, LabMetrics metrics, ReconciliationService reconciliation, PaymentGateway psp,
                            @Value("${techshop.jobs.enabled}") boolean enabled) {
        this.jdbc = jdbc;
        this.metrics = metrics;
        this.reconciliation = reconciliation;
        this.psp = psp;
        this.enabled = enabled;
    }

    @Scheduled(fixedDelay = 3000, initialDelay = 5000)
    void refresh() {
        if (!enabled) return;
        Map<String, Object> p = jdbc.queryForMap("""
                select count(*) as n, coalesce(extract(epoch from now() - min(updated_at)), 0)::bigint as oldest
                from payment_intents where status in ('UNKNOWN', 'PROCESSING')
                """);
        metrics.paymentsPending.set(((Number) p.get("n")).longValue());
        metrics.paymentsPendingOldestSeconds.set(((Number) p.get("oldest")).longValue());
        Long outbox = jdbc.queryForObject("select count(*) from outbox_events where status = 'PENDING'", Long.class);
        metrics.outboxPending.set(outbox == null ? 0 : outbox);
        Long imbalance = jdbc.queryForObject("""
                select coalesce(sum(case when direction = 'DEBIT' then amount_cents else -amount_cents end), 0) from ledger_entries
                """, Long.class);
        metrics.ledgerImbalanceCents.set(imbalance == null ? 0 : imbalance);
        try {
            List<Map<String, Object>> div = reconciliation.divergences();
            metrics.financialDivergences.set(div.size());
            metrics.divergenceAmountCents.set(div.stream().mapToLong(d -> Math.abs(((Number) d.get("differenceCents")).longValue())).sum());
            Map<String, Integer> approvedByRef = new HashMap<>();
            for (GatewayCharge c : psp.allCharges()) {
                if ("APPROVED".equals(c.status())) approvedByRef.merge(c.reference(), 1, Integer::sum);
            }
            metrics.pspDuplicateCharges.set(approvedByRef.values().stream().filter(n -> n > 1).count());
        } catch (Exception ignored) {
            // PSP indisponível: mantém o último valor
        }
    }
}
