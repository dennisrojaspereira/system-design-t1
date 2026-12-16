package br.com.technapratica.techshop.orders;

import br.com.technapratica.techshop.shared.NotFoundException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

@Repository
public class OrderRepository {
    static final RowMapper<Order> MAPPER = (rs, i) -> new Order(
            rs.getObject("id", UUID.class), rs.getString("customer_id"), rs.getString("sku"), rs.getInt("quantity"),
            rs.getLong("amount_cents"), rs.getString("currency"), rs.getString("status"), rs.getString("cancel_reason"),
            rs.getString("saga_mode"), rs.getString("checkout_version"), rs.getString("correlation_id"),
            rs.getString("app_version"), rs.getTimestamp("created_at").toInstant(), rs.getTimestamp("updated_at").toInstant());

    private final JdbcTemplate jdbc;

    public OrderRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void insert(Order o) {
        jdbc.update("""
                insert into orders(id, customer_id, sku, quantity, amount_cents, currency, status, saga_mode,
                                   checkout_version, correlation_id, app_version)
                values (?,?,?,?,?,?,?,?,?,?,?)
                """, o.id(), o.customerId(), o.sku(), o.quantity(), o.amountCents(), o.currency(), o.status(),
                o.sagaMode(), o.checkoutVersion(), o.correlationId(), o.appVersion());
    }

    public Optional<Order> find(UUID id) {
        return jdbc.query("select * from orders where id = ?", MAPPER, id).stream().findFirst();
    }

    public Order get(UUID id) {
        return find(id).orElseThrow(() -> new NotFoundException("Pedido não encontrado: " + id));
    }

    /**
     * Transição condicional: só muda se o estado atual estiver em {@code from}.
     * Retorna linhas afetadas (0 = outra operação chegou antes; não sobrescrevemos).
     */
    public int transition(UUID id, Set<String> from, String to, String reason) {
        String in = String.join(",", from.stream().map(s -> "'" + s + "'").toList());
        return jdbc.update("update orders set status = ?, cancel_reason = coalesce(?, cancel_reason), updated_at = now() " +
                "where id = ? and status in (" + in + ")", to, reason, id);
    }

    public List<Order> recent(int limit) {
        return jdbc.query("select * from orders order by created_at desc limit ?", MAPPER, limit);
    }
}
