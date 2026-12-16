package br.com.technapratica.techshop.payments;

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
    void pspEventsMapToIntentStates() {
        assertThat(fromPspEvent("charge.succeeded")).isEqualTo(SUCCEEDED);
        assertThat(fromPspEvent("charge.processing")).isEqualTo(PROCESSING);
        assertThat(fromPspEvent("charge.failed")).isEqualTo(FAILED);
        assertThat(fromPspEvent("algo.novo")).isNull();
    }

    @Test
    void paidAndOpenSetsAreDisjoint() {
        assertThat(PAID).doesNotContainAnyElementsOf(OPEN);
        assertThat(OPEN).contains(UNKNOWN);
    }
}
