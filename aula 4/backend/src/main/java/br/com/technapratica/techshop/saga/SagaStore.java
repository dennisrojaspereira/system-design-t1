package br.com.technapratica.techshop.saga;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Estado persistido das sagas: sobrevive a reinicializações e permite retomar do passo certo. */
@Service
public class SagaStore {
    private final JdbcTemplate jdbc;

    public SagaStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void create(UUID orderId, String mode) {
        jdbc.update("insert into saga_instances(id, order_id, mode, status, current_step) values (?,?,?, 'RUNNING', 'CREATE_ORDER')",
                UUID.randomUUID(), orderId, mode);
    }

    public void step(UUID orderId, String step, String status, String actor, String detail) {
        int n = jdbc.update("""
                insert into saga_steps(saga_id, step, status, actor, detail)
                select id, ?, ?, ?, ? from saga_instances where order_id = ?
                """, step, status, actor, detail, orderId);
        if (n > 0) {
            jdbc.update("update saga_instances set current_step = ?, updated_at = now() where order_id = ?", step, orderId);
        }
    }

    public void status(UUID orderId, String status, String error) {
        jdbc.update("update saga_instances set status = ?, last_error = coalesce(?, last_error), updated_at = now() where order_id = ?",
                status, error, orderId);
    }

    public String statusOf(UUID orderId) {
        List<String> l = jdbc.queryForList("select status from saga_instances where order_id = ?", String.class, orderId);
        return l.isEmpty() ? null : l.get(0);
    }

    /** Sagas orquestradas paradas no meio (processo caiu ou foi interrompido). */
    public List<UUID> stuckOrchestrated(int olderThanSeconds) {
        return jdbc.queryForList("""
                select s.order_id from saga_instances s join orders o on o.id = s.order_id
                where s.mode = 'ORCHESTRATED' and s.status = 'RUNNING'
                  and o.status in ('CREATED', 'RESERVED')
                  and s.updated_at < now() - (? * interval '1 second')
                order by s.created_at
                """, UUID.class, olderThanSeconds);
    }

    public List<Map<String, Object>> recent(int limit) {
        List<Map<String, Object>> sagas = jdbc.queryForList("""
                select s.id, s.order_id, s.mode, s.status, s.current_step, s.last_error, s.created_at, s.updated_at,
                       o.customer_id, o.status as order_status
                from saga_instances s join orders o on o.id = s.order_id
                order by s.created_at desc limit ?
                """, limit);
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> s : sagas) {
            Map<String, Object> m = new LinkedHashMap<>(s);
            m.put("steps", jdbc.queryForList(
                    "select step, status, actor, detail, created_at from saga_steps where saga_id = ? order by id", s.get("id")));
            out.add(m);
        }
        return out;
    }
}
