package br.com.technapratica.techshop.scenarios;

import br.com.technapratica.techshop.lab.S;
import br.com.technapratica.techshop.support.LabTestBase;
import br.com.technapratica.techshop.support.StubPsp.Mode;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;

/** LAB 03, 04 e 05: timeout, retry, chave de idempotência e webhooks. */
@Tag("idempotency")
class IdempotencyTest extends LabTestBase {

    @Test
    void sameKeyReturnsSameOrderWithoutChargingTwice() {
        String k = key("buy");
        var first = checkout("lia", "HEADPHONE-001", k);
        var second = checkout("lia", "HEADPHONE-001", k);
        assertThat(second.getBody().get("orderId")).isEqualTo(first.getBody().get("orderId"));
        assertThat(second.getHeaders().getFirst("Idempotent-Replayed")).isEqualTo("true");
        assertThat(jdbc.queryForObject("select count(*) from orders", Integer.class)).isEqualTo(1);
        assertThat(PSP.approvedCharges()).isEqualTo(1);
    }

    @Test
    void sameKeyWithDifferentBodyIsRejected() {
        String k = key("buy");
        checkout("lia", "HEADPHONE-001", k);
        var other = checkout("lia", "CHARGER-065", k);
        assertThat(other.getStatusCode().value()).isEqualTo(422);
    }

    @Test
    void concurrentRequestsWithSameKeyCreateOneOrder() {
        String k = key("buy");
        List<CompletableFuture<ResponseEntity<Map<String, Object>>>> fs = new ArrayList<>();
        for (int i = 0; i < 6; i++) fs.add(CompletableFuture.supplyAsync(() -> checkout("lia", "CHARGER-065", k)));
        fs.forEach(CompletableFuture::join);
        assertThat(jdbc.queryForObject("select count(*) from orders", Integer.class)).isEqualTo(1);
        assertThat(PSP.approvedCharges()).isEqualTo(1);
    }

    @Test
    void timeoutThenRetryReusesThePspKey() {
        PSP.nextCharge(Mode.TIMEOUT);
        var r = checkout("lia", "HEADPHONE-001", key("buy"));
        assertThat(payment(r).get("status")).isEqualTo("UNKNOWN");
        Object orderId = r.getBody().get("orderId");
        String intentId = (String) payment(r).get("intentId");

        var retry = pay(orderId, "pay-" + orderId);
        assertThat(payment(retry).get("status")).isEqualTo("SUCCEEDED");
        assertThat(retry.getBody().get("status")).isEqualTo("CONFIRMED");
        assertThat(PSP.chargesFor(intentId)).as("cobranças no PSP para o intent").hasSize(1);
        assertThat(jdbc.queryForList("select distinct psp_idempotency_key from payment_attempts", String.class))
                .containsExactly("pi_" + intentId);
    }

    @Test
    void withoutIdempotencyTheRetryChargesTwice() {
        // Modo didático vulnerável: documenta o bug que a correção evita.
        settings.set(S.IDEMPOTENCY, "false");
        PSP.nextCharge(Mode.TIMEOUT);
        var r = checkout("lia", "HEADPHONE-001", key("buy"));
        String intentId = (String) payment(r).get("intentId");
        pay(r.getBody().get("orderId"), key("pay"));
        assertThat(PSP.chargesFor(intentId)).hasSize(2);
    }

    @Test
    void webhookIsAppliedOnceEvenWhenDeliveredTwice() {
        PSP.nextCharge(Mode.TIMEOUT);
        var r = checkout("lia", "HEADPHONE-001", key("buy"));
        String intentId = (String) payment(r).get("intentId");
        String chargeId = (String) PSP.chargesFor(intentId).get(0).get("id");

        var first = webhook("evt_1", "charge.succeeded", intentId, chargeId, 10000, SECRET);
        var dup = webhook("evt_1", "charge.succeeded", intentId, chargeId, 10000, SECRET);
        assertThat(first.getStatusCode().is2xxSuccessful()).isTrue();
        assertThat(dup.getStatusCode().is2xxSuccessful()).isTrue();
        assertThat(dup.getBody().get("result")).isEqualTo("DUPLICATE");
        assertThat(jdbc.queryForObject("select status from payment_intents where id = ?::uuid", String.class, intentId)).isEqualTo("SUCCEEDED");

        // Um "processing" atrasado não faz o pagamento regredir.
        webhook("evt_0", "charge.processing", intentId, chargeId, 10000, SECRET);
        assertThat(jdbc.queryForObject("select status from payment_intents where id = ?::uuid", String.class, intentId)).isEqualTo("SUCCEEDED");

        drainEvents(() -> balance("lia") == 40000 && merchant() == 10000);
        assertThat(jdbc.queryForObject("select count(*) from ledger_transactions where type = 'PAYMENT'", Integer.class)).isEqualTo(1);
    }

    @Test
    void webhookWithBadSignatureOrAmountIsRejected() {
        var r = checkout("lia", "HEADPHONE-001", key("buy"));
        String intentId = (String) payment(r).get("intentId");
        String chargeId = (String) payment(r).get("chargeId");
        assertThat(webhook("evt_x", "charge.succeeded", intentId, chargeId, 10000, "segredo-errado").getStatusCode().value()).isEqualTo(401);
        assertThat(webhook("evt_y", "charge.succeeded", intentId, chargeId, 1, SECRET).getStatusCode().value()).isEqualTo(422);
    }

    @Test
    void refundWithSameKeyRefundsOnce() {
        var r = checkout("lia", "HEADPHONE-001", key("buy"));
        Object orderId = r.getBody().get("orderId");
        String k = "refund-" + orderId;
        refund(orderId, k);
        refund(orderId, k);
        refund(orderId, key("outra-chave"));
        assertThat(PSP.refundsByKey).hasSize(1);
        // PaymentConfirmed e RefundConfirmed estão em tópicos diferentes: a ordem entre eles não é garantida.
        drainEvents(() -> jdbc.queryForObject("select count(*) from ledger_transactions where type in ('PAYMENT','REFUND')", Integer.class) == 2);
        assertThat(balance("lia")).isEqualTo(50000);
        assertThat(merchant()).isZero();
        assertThat(ledgerImbalance()).isZero();
    }

    @Test
    void refundTimeoutIsRetriedWithSameKeyByReconciliation() {
        var r = checkout("lia", "HEADPHONE-001", key("buy"));
        Object orderId = r.getBody().get("orderId");
        drainEvents(() -> balance("lia") == 40000);
        PSP.nextRefund(Mode.TIMEOUT);
        refund(orderId, "refund-" + orderId);
        assertThat(jdbc.queryForObject("select status from refunds", String.class)).isEqualTo("PENDING");

        await(java.time.Duration.ofSeconds(15), () -> {
            reconciliation.run("teste", 0, true);
            return "SUCCEEDED".equals(jdbc.queryForObject("select status from refunds", String.class));
        });
        assertThat(PSP.refundsByKey).hasSize(1);
        drainEvents(() -> jdbc.queryForObject("select count(*) from ledger_transactions where type = 'REFUND'", Integer.class) == 1);
        assertThat(balance("lia")).isEqualTo(50000);
    }

    @org.springframework.beans.factory.annotation.Autowired
    br.com.technapratica.techshop.reconciliation.ReconciliationService reconciliation;
}
