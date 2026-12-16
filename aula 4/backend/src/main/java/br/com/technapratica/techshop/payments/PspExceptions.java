package br.com.technapratica.techshop.payments;

public final class PspExceptions {
    private PspExceptions() {}

    /** Falha de COMUNICAÇÃO sem resposta: o PSP pode ou não ter processado. Resultado desconhecido. */
    public static class Timeout extends RuntimeException {
        public Timeout(String m) { super(m); }
    }

    /** O PSP recusou atender (503/conexão recusada): nada foi processado. Seguro tentar de novo. */
    public static class Unavailable extends RuntimeException {
        public Unavailable(String m) { super(m); }
    }

    public static class Rejected extends RuntimeException {
        public Rejected(String m) { super(m); }
    }
}
