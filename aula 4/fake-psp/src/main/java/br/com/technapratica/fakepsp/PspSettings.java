package br.com.technapratica.fakepsp;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;

/** Comportamento do PSP, persistido (sobrevive a restart) e alterável pela interface do laboratório. */
@Component
public class PspSettings {
    public static final Map<String, String> DEFAULTS = new LinkedHashMap<>();
    static {
        DEFAULTS.put("chargeMode", "APPROVE");        // APPROVE | DECLINE | DELAY | DROP | UNAVAILABLE
        DEFAULTS.put("chargeModeOnce", "true");       // volta para APPROVE depois de uma cobrança
        DEFAULTS.put("delayMs", "3500");              // DELAY: processa e responde depois disso
        DEFAULTS.put("dropHoldMs", "20000");          // DROP: processa e segura a resposta (o cliente desiste antes)
        DEFAULTS.put("webhookMode", "NORMAL");        // NORMAL | DUPLICATE | DROP | DELAY | OUT_OF_ORDER
        DEFAULTS.put("webhookDelayMs", "600");
        DEFAULTS.put("refundMode", "APPROVE");        // APPROVE | TIMEOUT | UNAVAILABLE
        DEFAULTS.put("refundModeOnce", "true");
    }

    private final JdbcTemplate jdbc;

    public PspSettings(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public synchronized Map<String, Object> all() {
        Map<String, Object> m = new LinkedHashMap<>();
        DEFAULTS.forEach((k, v) -> m.put(k, typed(get(k))));
        return m;
    }

    public synchronized String get(String key) {
        var l = jdbc.queryForList("select setting_value from psp_settings where setting_key = ?", String.class, key);
        return l.isEmpty() ? DEFAULTS.get(key) : l.get(0);
    }

    public synchronized void set(String key, String value) {
        if (!DEFAULTS.containsKey(key)) throw new IllegalArgumentException("Configuração desconhecida: " + key);
        jdbc.update("insert into psp_settings values (?, ?) on conflict (setting_key) do update set setting_value = excluded.setting_value", key, value);
    }

    /** Lê o modo e, se for "uma vez só", já volta para APPROVE — atômico entre requisições concorrentes. */
    public synchronized String consume(String modeKey, String onceKey) {
        String mode = get(modeKey);
        if (!"APPROVE".equals(mode) && Boolean.parseBoolean(get(onceKey))) set(modeKey, "APPROVE");
        return mode;
    }

    public synchronized void reset() {
        jdbc.update("delete from psp_settings");
    }

    private static Object typed(String v) {
        if ("true".equals(v) || "false".equals(v)) return Boolean.parseBoolean(v);
        try {
            return Integer.parseInt(v);
        } catch (NumberFormatException e) {
            return v;
        }
    }
}
