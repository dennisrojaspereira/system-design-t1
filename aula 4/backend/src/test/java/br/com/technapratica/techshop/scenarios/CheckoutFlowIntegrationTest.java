package br.com.technapratica.techshop.scenarios;

import br.com.technapratica.techshop.lab.S;
import br.com.technapratica.techshop.reconciliation.ReconciliationService;
import br.com.technapratica.techshop.saga.Orchestrator;
import br.com.technapratica.techshop.support.LabTestBase;
import br.com.technapratica.techshop.support.StubPsp.Mode;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.time.Duration;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** Fluxos completos com PostgreSQL + Kafka reais: LAB 01, 06, 07, 09, 10 e 11. */
@Tag("integration")
class CheckoutFlowIntegrationTest extends LabTestBase {

    @Autowired ReconciliationService reconciliation;
    @Autowired Orchestrator orchestrator;

    @Test
    void happyPathPostsBalancedLedgerThroughOutboxAndKafka() {
        var r = checkout("lia", "HEADPHONE-001", key("buy"));
        assertThat(r.getBody().get("status")).isEqualTo("CONFIRMED");
        assertThat(outbox.pending()).as("eventos gravados na outbox, ainda não publicados").isPositive();

        drainEvents(() -> balance("lia") == 40000 && merchant() == 10000);
        assertThat(held("lia")).as(() -> "holds: " + jdbc.queryForList("select * from wallet_holds")
                + " intents: " + jdbc.queryForList("select id, order_id, status from payment_intents")).isZero();
        assertThat(ledgerImbalance()).isZero();
        assertThat(jdbc.queryForObject("select count(*) from processed_events where consumer_group = 'ledger-service'", Integer.class)).isPositive();
    }

    @Test
    void republishedEventIsDeduplicatedByConsumers() {
        checkout("lia", "HEADPHONE-001", key("buy"));
        drainEvents(() -> balance("lia") == 40000);
        String eventId = jdbc.queryForObject("select id::text from outbox_events where event_type = 'PaymentConfirmed'", String.class);
        assertThat(outbox.republish(eventId)).isTrue();
        drainEvents(() -> jdbc.queryForObject("""
                select count(*) from consumed_log where consumer_group = 'ledger-service' and result = 'DUPLICATE'
                """, Integer.class) > 0);
        assertThat(balance("lia")).isEqualTo(40000);
        assertThat(jdbc.queryForObject("select count(*) from ledger_transactions where type = 'PAYMENT'", Integer.class)).isEqualTo(1);
    }

    @Test
    void dualWriteCrashLosesTheEventButOutboxDoesNot() {
        settings.set(S.EVENTS_MODE, "DUAL_WRITE");
        settings.set(S.DUAL_WRITE_CRASH, "true");
        checkout("lia", "HEADPHONE-001", key("buy"));
        assertThat(outbox.pending()).isZero();
        assertThat(reconciliation.divergences()).as("PSP cobrou, ledger não registrou").isNotEmpty();

        cleanLabAgain();
        settings.set(S.OUTBOX_WORKER, "STOPPED");
        checkout("lia", "HEADPHONE-001", key("buy"));
        assertThat(outbox.pending()).as("evento guardado na outbox enquanto o worker está parado").isPositive();
        settings.set(S.OUTBOX_WORKER, "RUNNING");
        drainEvents(() -> balance("lia") == 40000);
        assertThat(reconciliation.divergences()).isEmpty();
    }

    @Test
    void reconciliationRefundsDuplicateCharge() {
        settings.set(S.IDEMPOTENCY, "false");
        PSP.nextCharge(Mode.TIMEOUT);
        var r = checkout("lia", "HEADPHONE-001", key("buy"));
        String intentId = (String) payment(r).get("intentId");
        pay(r.getBody().get("orderId"), key("pay"));
        assertThat(PSP.chargesFor(intentId)).hasSize(2);

        settings.set(S.IDEMPOTENCY, "true");
        await(Duration.ofSeconds(30), () -> {
            reconciliation.run("teste", 0, true);
            outbox.publishBatch();
            return PSP.refundsByKey.size() == 1 && reconciliation.divergences().isEmpty();
        });
        assertThat(jdbc.queryForObject("select count(*) from reconciliation_findings where type = 'DUPLICATE_CHARGE'", Integer.class)).isPositive();
        drainEvents(() -> balance("lia") == 40000 && merchant() == 10000);
        assertThat(ledgerImbalance()).isZero();
    }

    @Test
    void declinedPaymentCompensatesTheSaga() {
        PSP.nextCharge(Mode.DECLINE);
        var r = checkout("lia", "HEADPHONE-001", key("buy"));
        assertThat(r.getBody().get("status")).isEqualTo("CANCELLED");
        assertThat(jdbc.queryForObject("select available from inventory where sku = 'HEADPHONE-001'", Integer.class)).isEqualTo(1);
        assertThat(held("lia")).isZero();
    }

    @Test
    void orchestratedSagaResumesAfterCrash() {
        settings.set(S.SAGA_CRASH, "true");
        var r = checkout("lia", "HEADPHONE-001", key("buy"));
        UUID orderId = UUID.fromString((String) r.getBody().getOrDefault("orderId",
                jdbc.queryForObject("select id::text from orders", String.class)));
        assertThat(jdbc.queryForObject("select status from saga_instances where order_id = ?", String.class, orderId)).isEqualTo("RUNNING");

        assertThat(orchestrator.recover("teste", 0)).isEqualTo(1);
        assertThat(jdbc.queryForObject("select status from orders where id = ?", String.class, orderId)).isEqualTo("CONFIRMED");
        assertThat(jdbc.queryForObject("select status from saga_instances where order_id = ?", String.class, orderId)).isEqualTo("COMPLETED");
    }

    @Test
    void choreographedSagaCompletesThroughEvents() {
        var r = post("/api/checkout", java.util.Map.of("customerId", "rafa", "sku", "HEADPHONE-001", "sagaMode", "CHOREOGRAPHED"), key("buy"));
        Object orderId = r.getBody().get("orderId");
        drainEvents(() -> "CONFIRMED".equals(jdbc.queryForObject("select status from orders where id = ?::uuid", String.class, orderId))
                && balance("rafa") == 40000);
        assertThat(jdbc.queryForObject("select mode from saga_instances where order_id = ?::uuid", String.class, orderId)).isEqualTo("CHOREOGRAPHED");
        assertThat(PSP.approvedCharges()).isEqualTo(1);
    }

    @Test
    void lostPaymentAfterExpiredReservationIsRefunded() {
        // LAB 11: Lia sofre timeout, a reserva expira, Rafa compra; a reconciliação acha a cobrança da Lia e estorna.
        PSP.nextCharge(Mode.TIMEOUT);
        var lia = checkout("lia", "HEADPHONE-001", key("buy"));
        Object liaOrder = lia.getBody().get("orderId");
        jdbc.update("update inventory_reservations set expires_at = now() - interval '1 second' where order_id = ?::uuid", liaOrder);
        sagaJobsExpire();
        assertThat(jdbc.queryForObject("select status from orders where id = ?::uuid", String.class, liaOrder)).isIn("CANCELLED", "EXPIRED");

        var rafa = checkout("rafa", "HEADPHONE-001", key("buy"));
        assertThat(rafa.getBody().get("status")).isEqualTo("CONFIRMED");

        await(Duration.ofSeconds(30), () -> {
            reconciliation.run("teste", 0, true);
            outbox.publishBatch();
            return PSP.refundsByKey.size() == 1 && reconciliation.divergences().isEmpty();
        });
        drainEvents(() -> jdbc.queryForObject("select count(*) from ledger_transactions where type in ('PAYMENT','REFUND')", Integer.class) == 3
                && balance("lia") == 50000 && balance("rafa") == 40000 && merchant() == 10000);
        assertThat(ledgerImbalance()).isZero();
    }

    @Autowired br.com.technapratica.techshop.inventory.InventoryService inventory;
    @Autowired br.com.technapratica.techshop.orders.OrderLifecycle lifecycle;

    /** O que o job de expiração faz a cada segundo (jobs ficam desligados nos testes). */
    private void sagaJobsExpire() {
        inventory.dueReservations().forEach(lifecycle::expire);
    }

    private void cleanLabAgain() {
        PSP.reset();
        lab.reset(true);
        settings.set(S.PSP_TIMEOUT_MS, "600");
        settings.set(S.RECON_AUTO, "false");
    }
}
