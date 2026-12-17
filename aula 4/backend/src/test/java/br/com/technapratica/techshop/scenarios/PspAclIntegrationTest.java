package br.com.technapratica.techshop.scenarios;

import br.com.technapratica.techshop.lab.S;
import br.com.technapratica.techshop.payments.acl.NovaPayAdapter;
import br.com.technapratica.techshop.reconciliation.ReconciliationService;
import br.com.technapratica.techshop.support.LabTestBase;
import br.com.technapratica.techshop.support.StubPsp.Mode;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * LAB 12: camada anticorrupção com dois PSPs. Nos testes não há Flagsmith: o provedor padrão
 * (psp.default_provider) faz o papel da flag, o que também exercita o caminho de fallback do roteador.
 */
@Tag("integration")
class PspAclIntegrationTest extends LabTestBase {

    @Autowired ReconciliationService reconciliation;

    @Test
    void newProviderWorksEndToEndThroughTheAcl() {
        settings.set(S.PSP_DEFAULT_PROVIDER, "novapay");
        var r = checkout("lia", "HEADPHONE-001", key("buy"));
        assertThat(r.getBody().get("status")).isEqualTo("CONFIRMED");
        assertThat(payment(r).get("provider")).isEqualTo("novapay");
        assertThat(PSP.approvedCharges("novapay")).isEqualTo(1);
        assertThat(PSP.approvedCharges("payflow")).isZero();
        drainEvents(() -> balance("lia") == 40000 && merchant() == 10000);

        var refund = refund(r.getBody().get("orderId"), key("refund"));
        assertThat(refund.getStatusCode().is2xxSuccessful()).isTrue();
        assertThat(PSP.refunds("novapay")).as("o estorno vai ao PSP que cobrou").hasSize(1);
        drainEvents(() -> balance("lia") == 50000
                && jdbc.queryForObject("select count(*) from ledger_transactions where type = 'REFUND'", Integer.class) == 1);
        assertThat(ledgerImbalance()).isZero();
        assertThat(reconciliation.divergences()).isEmpty();
    }

    @Test
    void refusalWithHttp200IsADecline() {
        settings.set(S.PSP_DEFAULT_PROVIDER, "novapay");
        PSP.nextCharge(Mode.DECLINE);
        var declined = checkout("lia", "HEADPHONE-001", key("buy"));
        assertThat(payment(declined).get("status")).as("NovaPay responde 200 com state REFUSED").isEqualTo("FAILED");
        assertThat(held("lia")).isZero();
        assertThat(PSP.approvedCharges()).isZero();
    }

    @Test
    void rateLimitIsTranslatedToUnavailableAndRetryIsSafe() {
        settings.set(S.PSP_DEFAULT_PROVIDER, "novapay");
        PSP.nextCharge(Mode.UNAVAILABLE);
        var limited = checkout("rafa", "HEADPHONE-001", key("buy"));
        assertThat(payment(limited).get("status")).as("429 vira indisponível: nada cobrado").isEqualTo("REQUIRES_PAYMENT");
        assertThat(PSP.approvedCharges()).isZero();
        var retried = pay(limited.getBody().get("orderId"), key("pay"));
        assertThat(retried.getBody().get("status")).isEqualTo("CONFIRMED");
        assertThat(PSP.approvedCharges("novapay")).isEqualTo(1);
    }

    @Test
    void retryStaysOnTheProviderRecordedInTheIntent() {
        PSP.nextCharge(Mode.TIMEOUT);
        var r = checkout("lia", "HEADPHONE-001", key("buy"));
        assertThat(payment(r).get("status")).isEqualTo("UNKNOWN");
        assertThat(payment(r).get("provider")).isEqualTo("payflow");

        settings.set(S.PSP_DEFAULT_PROVIDER, "novapay");   // o rollout mudou durante o timeout
        var again = pay(r.getBody().get("orderId"), key("pay"));
        assertThat(again.getBody().get("status")).isEqualTo("CONFIRMED");
        assertThat(PSP.approvedCharges("payflow")).isEqualTo(1);
        assertThat(PSP.approvedCharges("novapay")).as("retry não muda de PSP").isZero();
        assertThat(jdbc.queryForList("select routing_source from payment_attempts order by attempt_no", String.class))
                .containsExactly("default", "sticky");
    }

    @Test
    void unstickyRetryChargesTwiceAcrossProvidersAndReconciliationRefunds() {
        settings.set(S.PSP_STICKY, "false");
        PSP.nextCharge(Mode.TIMEOUT);
        var r = checkout("lia", "HEADPHONE-001", key("buy"));
        String intentId = (String) payment(r).get("intentId");
        settings.set(S.PSP_DEFAULT_PROVIDER, "novapay");
        var again = pay(r.getBody().get("orderId"), key("pay"));
        assertThat(again.getBody().get("status")).isEqualTo("CONFIRMED");
        assertThat(PSP.approvedCharges("payflow") + PSP.approvedCharges("novapay"))
                .as("mesma chave pi_… em dois PSPs = duas cobranças").isEqualTo(2);
        assertThat(PSP.chargesFor(intentId)).hasSize(2);

        await(Duration.ofSeconds(30), () -> {
            reconciliation.run("teste", 0, true);
            outbox.publishBatch();
            return PSP.refunds("payflow").size() == 1 && reconciliation.divergences().isEmpty()
                    && jdbc.queryForObject("select count(*) from ledger_transactions where type = 'REFUND'", Integer.class) == 1;
        });
        drainEvents(() -> balance("lia") == 40000);
        assertThat(PSP.refunds("novapay")).as("a cobrança que vale fica").isEmpty();
        assertThat(ledgerImbalance()).isZero();
    }

    @Test
    void novaPayWebhookIsVerifiedAndTranslated() {
        settings.set(S.PSP_DEFAULT_PROVIDER, "novapay");
        PSP.nextCharge(Mode.TIMEOUT);
        var r = checkout("lia", "HEADPHONE-001", key("buy"));
        String intentId = (String) payment(r).get("intentId");
        String paymentId = (String) PSP.chargesFor(intentId).get(0).get("id");

        assertThat(novaWebhook("nev_x1", intentId, paymentId, "100.00", "segredo-errado").getStatusCode().value()).isEqualTo(401);
        assertThat(novaWebhook("nev_x2", intentId, paymentId, "1.00", "nps_techshop_lab_local").getStatusCode().value())
                .as("valor diferente do intent").isEqualTo(422);
        var ok = novaWebhook("nev_x3", intentId, paymentId, "100.00", "nps_techshop_lab_local");
        assertThat(ok.getBody().get("result")).isEqualTo("APPLIED");
        assertThat(novaWebhook("nev_x3", intentId, paymentId, "100.00", "nps_techshop_lab_local").getBody().get("result"))
                .isEqualTo("DUPLICATE");
        assertThat(jdbc.queryForObject("select status from payment_intents where id = ?::uuid", String.class, intentId)).isEqualTo("SUCCEEDED");
    }

    private ResponseEntity<Map<String, Object>> novaWebhook(String eventId, String reference, String paymentId, String value, String secret) {
        String body = """
                {"event_id":"%s","topic":"payment.authorized","occurred_at":%d,"resource":{"payment_id":"%s","merchant_order":"%s",\
                "amount":{"value":"%s","currency":"BRL"},"state":"AUTHORIZED"}}""".formatted(eventId, Instant.now().toEpochMilli(), paymentId, reference, value);
        String ts = String.valueOf(Instant.now().toEpochMilli());
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        h.add("X-NovaPay-Timestamp", ts);
        h.add("X-NovaPay-Signature", "sha256=" + NovaPayAdapter.sign(secret, ts, body));
        return http.exchange("/webhooks/novapay", HttpMethod.POST, new HttpEntity<>(body, h), new ParameterizedTypeReference<>() {});
    }
}
