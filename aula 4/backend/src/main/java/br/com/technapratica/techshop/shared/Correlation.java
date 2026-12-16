package br.com.technapratica.techshop.shared;

import org.slf4j.MDC;

import java.util.UUID;
import java.util.function.Supplier;

/** correlationId acompanha uma compra de ponta a ponta: HTTP, logs, outbox, Kafka e timeline. */
public final class Correlation {
    public static final String HEADER = "X-Correlation-Id";
    public static final String MDC_KEY = "correlationId";

    private Correlation() {}

    public static String current() {
        String c = MDC.get(MDC_KEY);
        return c != null ? c : null;
    }

    public static String currentOrNew() {
        String c = current();
        return c != null ? c : newId();
    }

    public static String newId() {
        return "corr-" + UUID.randomUUID().toString().substring(0, 8);
    }

    public static <T> T with(String id, Supplier<T> action) {
        String previous = MDC.get(MDC_KEY);
        if (id != null) MDC.put(MDC_KEY, id);
        try {
            return action.get();
        } finally {
            if (previous == null) MDC.remove(MDC_KEY); else MDC.put(MDC_KEY, previous);
        }
    }

    public static void run(String id, Runnable action) {
        with(id, () -> { action.run(); return null; });
    }
}
