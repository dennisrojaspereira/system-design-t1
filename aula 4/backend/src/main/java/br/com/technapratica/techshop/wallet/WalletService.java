package br.com.technapratica.techshop.wallet;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Carteira digital. Saldo disponível = saldo (projeção do ledger) - valores bloqueados (holds).
 * O bloqueio usa UPDATE condicional: duas compras concorrentes nunca gastam acima do saldo.
 */
@Service
public class WalletService {
    private final JdbcTemplate jdbc;

    public WalletService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Deve rodar dentro de uma transação. */
    public boolean placeHold(UUID intentId, String customerId, long amount) {
        int rows = jdbc.update("""
                update wallets set held_cents = held_cents + ?, updated_at = now()
                where customer_id = ? and balance_cents - held_cents >= ?
                """, amount, customerId, amount);
        if (rows == 0) return false;
        jdbc.update("insert into wallet_holds(intent_id, customer_id, amount_cents, status) values (?,?,?, 'ACTIVE')",
                intentId, customerId, amount);
        return true;
    }

    public boolean hasActiveHold(UUID intentId) {
        Integer n = jdbc.queryForObject("select count(*) from wallet_holds where intent_id = ? and status = 'ACTIVE'", Integer.class, intentId);
        return n != null && n > 0;
    }

    public boolean releaseHold(UUID intentId) {
        return finishHold(intentId, "RELEASED");
    }

    public boolean captureHold(UUID intentId) {
        return finishHold(intentId, "CAPTURED");
    }

    private boolean finishHold(UUID intentId, String status) {
        List<Map<String, Object>> rows = jdbc.queryForList("""
                update wallet_holds set status = ?, updated_at = now()
                where intent_id = ? and status = 'ACTIVE' returning customer_id, amount_cents
                """, status, intentId);
        for (Map<String, Object> r : rows) {
            jdbc.update("update wallets set held_cents = held_cents - ?, updated_at = now() where customer_id = ?",
                    ((Number) r.get("amount_cents")).longValue(), r.get("customer_id"));
        }
        return !rows.isEmpty();
    }

    public List<Map<String, Object>> wallets() {
        return jdbc.queryForList("""
                select w.customer_id, c.name, w.balance_cents, w.held_cents, w.balance_cents - w.held_cents as available_cents
                from wallets w join customers c on c.id = w.customer_id order by w.customer_id
                """);
    }
}
