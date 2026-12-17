package br.com.technapratica.techshop.payments;

import br.com.technapratica.techshop.payments.acl.InboundWebhook;
import org.junit.jupiter.api.Test;

import static br.com.technapratica.techshop.payments.PaymentStatus.*;
import static org.assertj.core.api.Assertions.assertThat;

/** A máquina de estados não regride: um webhook "processing" atrasado não desfaz um "succeeded". */
class PaymentStatusTest {

    @Test
    void ranksOnlyMoveForward() {
        assertThat(rank(SUCCEEDED)).isGreaterThan(rank(PROCESSING));
        assertThat(rank(PROCESSING)).isGreaterThan(rank(REQUIRES_PAYMENT));
        assertThat(rank(REFUND_PENDING)).isGreaterThan(rank(SUCCEEDED));
        assertThat(rank(REFUNDED)).isGreaterThan(rank(REFUND_PENDING));
    }

    @Test
    void webhookKindsMapToIntentStates() {
        assertThat(fromWebhook(InboundWebhook.Kind.PAYMENT_SUCCEEDED)).isEqualTo(SUCCEEDED);
        assertThat(fromWebhook(InboundWebhook.Kind.PAYMENT_PROCESSING)).isEqualTo(PROCESSING);
        assertThat(fromWebhook(InboundWebhook.Kind.PAYMENT_FAILED)).isEqualTo(FAILED);
        assertThat(fromWebhook(InboundWebhook.Kind.UNKNOWN)).isNull();
    }

    @Test
    void paidAndOpenSetsAreDisjoint() {
        assertThat(PAID).doesNotContainAnyElementsOf(OPEN);
        assertThat(OPEN).contains(UNKNOWN);
    }
}
