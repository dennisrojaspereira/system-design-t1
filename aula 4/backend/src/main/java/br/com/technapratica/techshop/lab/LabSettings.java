package br.com.technapratica.techshop.lab;

import jakarta.annotation.PostConstruct;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

@Service
public class LabSettings {
    public static final Map<String, String> DEFAULTS;
    static {
        Map<String, String> d = new LinkedHashMap<>();
        d.put(S.INVENTORY_STRATEGY, "ATOMIC");
        d.put(S.IDEMPOTENCY, "true");
        d.put(S.PSP_TIMEOUT_MS, "2000");
        d.put(S.EVENTS_MODE, "OUTBOX");
        d.put(S.DUAL_WRITE_CRASH, "false");
        d.put(S.OUTBOX_WORKER, "RUNNING");
        d.put(S.OUTBOX_FAIL, "false");
        d.put(S.SAGA_MODE, "ORCHESTRATED");
        d.put(S.SAGA_CRASH, "false");
        d.put(S.RESERVATION_TTL, "600");
        d.put(S.RECON_AUTO, "true");
        d.put(S.RECON_MIN_AGE, "15");
        d.put(S.ANALYTICS_DELAY, "0");
        d.put(S.ANALYTICS_PAUSED, "false");
        d.put(S.LEDGER_FAIL, "false");
        d.put(S.LEGACY_TRANSLATION, "true");
        d.put(S.PSP_DEFAULT_PROVIDER, "payflow");
        d.put(S.PSP_STICKY, "true");
        d.put(S.FLAGSMITH_DOWN, "false");
        DEFAULTS = Collections.unmodifiableMap(d);
    }

    private final JdbcTemplate jdbc;
    private final Map<String, String> cache = new ConcurrentHashMap<>();

    public LabSettings(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @PostConstruct
    public synchronized void reload() {
        cache.clear();
        cache.putAll(DEFAULTS);
        jdbc.query("select setting_key, setting_value from lab_settings",
                rs -> { cache.put(rs.getString(1), rs.getString(2)); });
    }

    /** Instante do último reset do laboratório. Eventos produzidos antes dele pertencem a dados que não existem mais. */
    private volatile java.time.Instant resetEpoch = java.time.Instant.EPOCH;

    public java.time.Instant resetEpoch() {
        return resetEpoch;
    }

    public void markReset() {
        resetEpoch = java.time.Instant.now();
    }

    public String get(String key) {
        return cache.getOrDefault(key, DEFAULTS.get(key));
    }

    public boolean bool(String key) {
        return Boolean.parseBoolean(get(key));
    }

    public int integer(String key) {
        return Integer.parseInt(get(key));
    }

    public void set(String key, String value) {
        if (!DEFAULTS.containsKey(key)) throw new IllegalArgumentException("Configuração desconhecida: " + key);
        if (value == null) throw new IllegalArgumentException("Valor obrigatório para " + key);
        jdbc.update("""
                insert into lab_settings(setting_key, setting_value) values (?, ?)
                on conflict (setting_key) do update set setting_value = excluded.setting_value, updated_at = now()
                """, key, value);
        cache.put(key, value);
    }

    public Map<String, String> all() {
        Map<String, String> m = new LinkedHashMap<>();
        DEFAULTS.keySet().forEach(k -> m.put(k, get(k)));
        return m;
    }

    public synchronized void resetDefaults() {
        jdbc.update("delete from lab_settings");
        reload();
    }
}
