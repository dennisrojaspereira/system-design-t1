package br.com.technapratica.techshop.shared;

import java.math.BigDecimal;
import java.math.RoundingMode;

/** Dinheiro sempre em centavos (long). BigDecimal só na borda, para exibir. */
public final class Money {
    private Money() {}

    public static String format(long cents) {
        BigDecimal v = BigDecimal.valueOf(cents).divide(BigDecimal.valueOf(100), 2, RoundingMode.UNNECESSARY);
        return "R$ " + v.toPlainString().replace('.', ',');
    }

    public static BigDecimal toDecimal(long cents) {
        return BigDecimal.valueOf(cents).movePointLeft(2);
    }
}
