package br.com.technapratica.fakepsp;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** O formato da assinatura é um contrato com o backend: mudar aqui quebra a validação do webhook. */
class WebhookSignatureTest {

    @Test
    void signatureMatchesKnownHmacSha256Vector() {
        // Vetor calculado fora do Java (Python hmac): HMAC-SHA256("key", "The quick brown fox jumps over the lazy.dog")
        assertThat(Webhooks.sign("key", "The quick brown fox jumps over the lazy", "dog"))
                .isEqualTo("641c1e417a1e36e6f605dadc5ddba1f7dcfc292de504797772e856b70f9c379b");
        assertThat(Webhooks.sign("key", "1700000000", "{}")).hasSize(64).matches("[0-9a-f]+");
    }

    @Test
    void changingBodyTimestampOrSecretChangesSignature() {
        String base = Webhooks.sign("whsec", "1700000000", "{\"amountCents\":10000}");
        assertThat(Webhooks.sign("whsec", "1700000000", "{\"amountCents\":10000}")).isEqualTo(base);
        assertThat(Webhooks.sign("whsec", "1700000001", "{\"amountCents\":10000}")).isNotEqualTo(base);
        assertThat(Webhooks.sign("whsec", "1700000000", "{\"amountCents\":1}")).isNotEqualTo(base);
        assertThat(Webhooks.sign("outro", "1700000000", "{\"amountCents\":10000}")).isNotEqualTo(base);
    }
}
