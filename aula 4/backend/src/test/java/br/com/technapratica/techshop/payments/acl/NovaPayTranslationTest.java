package br.com.technapratica.techshop.payments.acl;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClient;

import java.time.Instant;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** A tradução da camada anticorrupção, sem rede: dinheiro, estados e webhooks do NovaPay. */
class NovaPayTranslationTest {

    private static final String SECRET = "nps_test";
    private final NovaPayAdapter adapter = new NovaPayAdapter(RestClient.builder(), new ObjectMapper(), null, "http://127.0.0.1:1", SECRET);

    @Test
    void decimalStringsBecomeExactCents() {
        assertThat(NovaPayAdapter.toCents("100.00")).isEqualTo(10000);
        assertThat(NovaPayAdapter.toCents("0.1")).isEqualTo(10);
        assertThat(NovaPayAdapter.toCents("7")).isEqualTo(700);
        assertThat(NovaPayAdapter.money(10000, "BRL")).containsEntry("value", "100.00").containsEntry("currency", "BRL");
        assertThat(NovaPayAdapter.money(5, "BRL")).containsEntry("value", "0.05");
    }

    @Test
    void moreThanTwoDecimalsIsRejectedNotRounded() {
        assertThatThrownBy(() -> NovaPayAdapter.toCents("100.001")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> NovaPayAdapter.toCents("cem reais")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> NovaPayAdapter.toCents(null)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void providerStatesMapToDomainStates() {
        assertThat(NovaPayAdapter.mapState("AUTHORIZED")).isEqualTo(GatewayCharge.APPROVED);
        assertThat(NovaPayAdapter.mapState("REFUSED")).isEqualTo(GatewayCharge.DECLINED);
        assertThat(NovaPayAdapter.mapState("PENDING")).isEqualTo("PENDING");
    }

    @Test
    void signedWebhookIsTranslatedToDomainVocabulary() {
        String body = """
                {"event_id":"nev_1","topic":"payment.authorized","occurred_at":1,"resource":{"payment_id":"np_pay_1",
                "merchant_order":"ref-1","amount":{"value":"100.00","currency":"BRL"},"state":"AUTHORIZED"}}""";
        InboundWebhook w = adapter.verifyWebhook(body, signed(body));
        assertThat(w.provider()).isEqualTo("novapay");
        assertThat(w.kind()).isEqualTo(InboundWebhook.Kind.PAYMENT_SUCCEEDED);
        assertThat(w.amountCents()).isEqualTo(10000);
        assertThat(w.reference()).isEqualTo("ref-1");
        assertThat(w.chargeId()).isEqualTo("np_pay_1");
    }

    @Test
    void tamperedOrExpiredWebhookNeverReachesTheDomain() {
        String body = """
                {"event_id":"nev_2","topic":"payment.authorized","resource":{"merchant_order":"r","amount":{"value":"100.00","currency":"BRL"}}}""";
        Map<String, String> h = signed(body);
        assertThatThrownBy(() -> adapter.verifyWebhook(body.replace("100.00", "1.00"), h))
                .isInstanceOfSatisfying(InboundWebhook.Rejected.class, e -> assertThat(e.code()).isEqualTo("INVALID_SIGNATURE"));

        String old = String.valueOf(Instant.now().minusSeconds(600).toEpochMilli());
        Map<String, String> expired = Map.of("x-novapay-timestamp", old,
                "x-novapay-signature", "sha256=" + NovaPayAdapter.sign(SECRET, old, body));
        assertThatThrownBy(() -> adapter.verifyWebhook(body, expired))
                .isInstanceOfSatisfying(InboundWebhook.Rejected.class, e -> assertThat(e.code()).isEqualTo("EXPIRED_SIGNATURE"));

        // Assinatura no formato do OUTRO provedor (PayFlow) não serve aqui.
        assertThatThrownBy(() -> adapter.verifyWebhook(body, Map.of("psp-signature", "t=1,v1=abc")))
                .isInstanceOf(InboundWebhook.Rejected.class);
    }

    private static Map<String, String> signed(String body) {
        String ts = String.valueOf(Instant.now().toEpochMilli());
        return Map.of("x-novapay-timestamp", ts, "x-novapay-signature", "sha256=" + NovaPayAdapter.sign(SECRET, ts, body));
    }
}
