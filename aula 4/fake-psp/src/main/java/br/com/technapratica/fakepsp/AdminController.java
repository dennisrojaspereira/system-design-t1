package br.com.technapratica.fakepsp;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Controles de falha do simulador. Só existem com psp.admin-enabled=true (ambiente local de demonstração). */
@RestController
@RequestMapping("/admin")
@ConditionalOnProperty(name = "psp.admin-enabled", havingValue = "true")
public class AdminController {
    private static final List<String> TABLES = List.of("charges", "refunds", "webhook_events", "psp_settings");

    private final PspSettings settings;
    private final JdbcTemplate jdbc;
    private final Webhooks webhooks;

    public AdminController(PspSettings settings, JdbcTemplate jdbc, Webhooks webhooks) {
        this.settings = settings;
        this.jdbc = jdbc;
        this.webhooks = webhooks;
    }

    @GetMapping("/settings")
    public Map<String, Object> get() {
        return settings.all();
    }

    @PutMapping("/settings")
    public Map<String, Object> put(@RequestBody Map<String, Object> changes) {
        changes.forEach((k, v) -> settings.set(k, String.valueOf(v)));
        return settings.all();
    }

    @PostMapping("/reset")
    public Map<String, Object> reset() {
        jdbc.execute("truncate table webhook_events, refunds, charges restart identity cascade");
        settings.reset();
        return Map.of("ok", true);
    }

    @GetMapping("/webhooks")
    public List<Map<String, Object>> webhooks(@RequestParam(required = false) String reference) {
        return reference == null
                ? jdbc.queryForList("select id, type, reference, charge_id, status, deliveries, last_http, last_error, created_at, delivered_at from webhook_events order by created_at desc limit 50")
                : jdbc.queryForList("select id, type, reference, charge_id, status, deliveries, last_http, last_error, created_at, delivered_at from webhook_events where reference = ? order by created_at", reference);
    }

    /** Reenvia um evento (mesmo id): o backend deve tratar como duplicado. tamper=signature|amount testa a validação. */
    @PostMapping("/webhooks/{id}/resend")
    public Map<String, Object> resend(@PathVariable String id, @RequestParam(required = false) String tamper) {
        return webhooks.deliver(id, tamper, 99);
    }

    /** Reenvia todos os eventos de uma referência, opcionalmente em ordem inversa (fora de ordem). */
    @PostMapping("/webhooks/resend-all")
    public List<Map<String, Object>> resendAll(@RequestParam String reference, @RequestParam(defaultValue = "false") boolean reverse) {
        List<String> ids = new ArrayList<>(jdbc.queryForList("select id from webhook_events where reference = ? order by created_at", String.class, reference));
        if (reverse) java.util.Collections.reverse(ids);
        List<Map<String, Object>> out = new ArrayList<>();
        for (String id : ids) out.add(webhooks.deliver(id, null, 99));
        return out;
    }

    @GetMapping("/tables/{name}")
    public Map<String, Object> table(@PathVariable String name) {
        if (!TABLES.contains(name)) throw new IllegalArgumentException("Tabela fora do inspetor");
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", name);
        m.put("rows", jdbc.queryForList("select * from " + name + (name.equals("psp_settings") ? "" : " order by created_at desc") + " limit 200"));
        return m;
    }
}
