package br.com.technapratica.techshop.lab;

/** Chaves de configuração do laboratório (tabela lab_settings, alteráveis em tempo real pela interface). */
public final class S {
    private S() {}

    public static final String INVENTORY_STRATEGY = "inventory.strategy";       // NAIVE | ATOMIC | OPTIMISTIC | PESSIMISTIC
    public static final String IDEMPOTENCY = "idempotency.enabled";              // true = corrigido, false = modo didático vulnerável
    public static final String PSP_TIMEOUT_MS = "psp.timeout_ms";
    public static final String EVENTS_MODE = "events.mode";                      // OUTBOX | DUAL_WRITE
    public static final String DUAL_WRITE_CRASH = "dualwrite.crash_after_commit";
    public static final String OUTBOX_WORKER = "outbox.worker";                  // RUNNING | STOPPED
    public static final String OUTBOX_FAIL = "outbox.fail_publish";
    public static final String SAGA_MODE = "saga.default_mode";                  // ORCHESTRATED | CHOREOGRAPHED
    public static final String SAGA_CRASH = "saga.crash_after_reserve";
    public static final String RESERVATION_TTL = "reservation.ttl_seconds";
    public static final String RECON_AUTO = "reconciliation.auto";
    public static final String RECON_MIN_AGE = "reconciliation.min_age_seconds";
    public static final String ANALYTICS_DELAY = "analytics.delay_ms";
    public static final String ANALYTICS_PAUSED = "analytics.paused";
    public static final String LEDGER_FAIL = "ledger.fail_consumer";
    public static final String PSP_DEFAULT_PROVIDER = "psp.default_provider";   // payflow | novapay: sem Flagsmith, ou flag desligada
    public static final String FLAGSMITH_DOWN = "flagsmith.simulate_down";      // true = roteador trata o Flagsmith como fora do ar
    public static final String PSP_STICKY = "psp.sticky_routing";               // true = provedor fixo no Payment Intent (corrigido)
    public static final String LEGACY_TRANSLATION = "mobile.legacy_translation";
}
