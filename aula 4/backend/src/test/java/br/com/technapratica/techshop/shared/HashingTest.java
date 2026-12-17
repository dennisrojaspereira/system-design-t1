package br.com.technapratica.techshop.shared;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class HashingTest {

    @Test
    void bucketIsDeterministicAndBetween0And99() {
        for (String c : new String[]{"lia", "rafa", "cliente-1", "cliente-2"}) {
            int b = Hashing.bucket("checkout_v2", c);
            assertThat(b).isBetween(0, 99).isEqualTo(Hashing.bucket("checkout_v2", c));
        }
    }

    @Test
    void rolloutGrowsMonotonicallyWithPercentage() {
        // Quem recebe com 10% continua recebendo com 50%: o bucket não muda, só o limite.
        int inside10 = 0, inside50 = 0;
        for (int i = 0; i < 2000; i++) {
            int b = Hashing.bucket("checkout_v2", "cliente-" + i);
            if (b < 10) inside10++;
            if (b < 50) inside50++;
        }
        assertThat(inside10).isBetween(120, 290);
        assertThat(inside50).isBetween(850, 1150).isGreaterThan(inside10);
    }

    @Test
    void hmacDependsOnSecretAndBody() {
        String a = Hashing.hmacSha256("s1", "123.{\"id\":1}");
        assertThat(a).isEqualTo(Hashing.hmacSha256("s1", "123.{\"id\":1}"));
        assertThat(a).isNotEqualTo(Hashing.hmacSha256("s2", "123.{\"id\":1}"));
        assertThat(a).isNotEqualTo(Hashing.hmacSha256("s1", "123.{\"id\":2}"));
    }

    @Test
    void constantTimeEqualsHandlesNulls() {
        assertThat(Hashing.constantTimeEquals("abc", "abc")).isTrue();
        assertThat(Hashing.constantTimeEquals("abc", "abd")).isFalse();
        assertThat(Hashing.constantTimeEquals(null, "abc")).isFalse();
    }

    @Test
    void moneyIsFormattedFromCents() {
        assertThat(Money.format(10000)).isEqualTo("R$ 100,00");
        assertThat(Money.format(5)).isEqualTo("R$ 0,05");
        assertThat(Money.toDecimal(12345).toPlainString()).isEqualTo("123.45");
    }
}
