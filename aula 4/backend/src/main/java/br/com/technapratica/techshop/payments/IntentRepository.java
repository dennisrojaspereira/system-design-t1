package br.com.technapratica.techshop.payments;

import br.com.technapratica.techshop.orders.Order;
import br.com.technapratica.techshop.shared.NotFoundException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public class IntentRepository {
    static final RowMapper<PaymentIntent> MAPPER = (rs, i) -> new PaymentIntent(
            rs.getObject("id", UUID.class), rs.getObject("order_id", UUID.class), rs.getString("customer_id"),
            rs.getLong("amount_cents"), rs.getString("currency"), rs.getString("status"),
            rs.getString("psp_idempotency_key"), rs.getString("psp_charge_id"), rs.getString("last_error"),
            rs.getString("checkout_version"), rs.getTimestamp("created_at").toInstant(), rs.getTimestamp("updated_at").toInstant(),
            rs.getString("psp_provider"));

    private final JdbcTemplate jdbc;

    public IntentRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Uma intenção por pedido (UNIQUE order_id). Retorna a linha travada (FOR UPDATE). */
    public PaymentIntent lockOrCreate(Order o) {
        jdbc.update("""
                insert into payment_intents(id, order_id, customer_id, amount_cents, currency, status, checkout_version)
                values (?,?,?,?,?, 'REQUIRES_PAYMENT', ?) on conflict (order_id) do nothing
                """, UUID.randomUUID(), o.id(), o.customerId(), o.amountCents(), o.currency(), o.checkoutVersion());
        return jdbc.queryForObject("select * from payment_intents where order_id = ? for update", MAPPER, o.id());
    }

    public PaymentIntent lock(UUID id) {
        return jdbc.query("select * from payment_intents where id = ? for update", MAPPER, id).stream().findFirst()
                .orElseThrow(() -> new NotFoundException("Payment intent não encontrado: " + id));
    }

    public PaymentIntent get(UUID id) {
        return find(id).orElseThrow(() -> new NotFoundException("Payment intent não encontrado: " + id));
    }

    public Optional<PaymentIntent> find(UUID id) {
        return jdbc.query("select * from payment_intents where id = ?", MAPPER, id).stream().findFirst();
    }

    public Optional<PaymentIntent> findByOrder(UUID orderId) {
        return jdbc.query("select * from payment_intents where order_id = ?", MAPPER, orderId).stream().findFirst();
    }

    public int setStatus(UUID id, String status, String error) {
        return jdbc.update("update payment_intents set status = ?, last_error = ?, updated_at = now() where id = ?", status, error, id);
    }

    public List<PaymentIntent> openOlderThan(int seconds) {
        return jdbc.query("""
                select * from payment_intents where status in ('UNKNOWN', 'PROCESSING')
                and updated_at < now() - (? * interval '1 second') order by created_at
                """, MAPPER, seconds);
    }

    public List<PaymentIntent> all() {
        return jdbc.query("select * from payment_intents order by created_at", MAPPER);
    }
}
