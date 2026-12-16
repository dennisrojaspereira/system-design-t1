package br.com.technapratica.techshop.inventory;

import br.com.technapratica.techshop.lab.LabSettings;
import br.com.technapratica.techshop.lab.S;
import br.com.technapratica.techshop.lab.Timeline;
import br.com.technapratica.techshop.shared.Tx;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Módulo Inventory. Quatro estratégias para a mesma operação "reservar a última unidade":
 * <ul>
 *   <li>NAIVE — SELECT e depois UPDATE com o valor lido (lost update → overselling). Didática e INCORRETA.</li>
 *   <li>ATOMIC — UPDATE ... WHERE available >= :q. O banco decide; olhamos as linhas afetadas (1 ou 0).</li>
 *   <li>OPTIMISTIC — @Version do JPA: quem gravar com versão velha recebe conflito e tenta de novo.</li>
 *   <li>PESSIMISTIC — SELECT ... FOR UPDATE: a segunda transação espera a primeira.</li>
 * </ul>
 */
@Service
public class InventoryService {
    private final JdbcTemplate jdbc;
    private final InventoryRepository repo;
    private final LabSettings settings;
    private final Timeline timeline;
    private final RaceGate race;
    private final Tx tx;

    public InventoryService(JdbcTemplate jdbc, InventoryRepository repo, LabSettings settings, Timeline timeline,
                            RaceGate race, Tx tx) {
        this.jdbc = jdbc;
        this.repo = repo;
        this.settings = settings;
        this.timeline = timeline;
        this.race = race;
        this.tx = tx;
    }

    public int available(String sku) {
        return jdbc.queryForObject("select available from inventory where sku = ?", Integer.class, sku);
    }

    public ReservationResult reserve(UUID orderId, String sku, int qty, String raceId) {
        String strategy = settings.get(S.INVENTORY_STRATEGY);
        ReservationResult r = switch (strategy) {
            case "NAIVE" -> naive(orderId, sku, qty, raceId);
            case "OPTIMISTIC" -> optimistic(orderId, sku, qty, raceId);
            case "PESSIMISTIC" -> pessimistic(orderId, sku, qty, raceId);
            default -> atomic(orderId, sku, qty, raceId);
        };
        var ev = timeline.event(r.reserved() ? "STOCK_RESERVED" : "STOCK_REJECTED", "inventory")
                .flow("checkout>inventory>postgres").order(orderId)
                .title(r.reserved() ? "Estoque reservado (" + strategy + ")" : "Reserva recusada (" + strategy + ")")
                .detail(r.detail());
        if (r.reserved()) ev.success(); else ev.warn();
        ev.emit();
        return r;
    }

    // ---------- NAIVE: o bug clássico de "ler, decidir na aplicação, escrever" ----------
    private ReservationResult naive(UUID orderId, String sku, int qty, String raceId) {
        return tx.call(() -> {
            int read = available(sku);   // SELECT available FROM inventory
            boolean together = race.await(raceId);
            if (read < qty) {
                return new ReservationResult(false, "NAIVE", read, 0, null, null,
                        "SELECT leu available=" + read + "; sem estoque");
            }
            // UPDATE com o valor calculado na aplicação: sobrescreve o que a outra transação gravou
            int rows = jdbc.update("update inventory set available = ?, version = version + 1, updated_at = now() where sku = ?",
                    read - qty, sku);
            Reservation res = insertReservation(orderId, sku, qty, "NAIVE", read, rows);
            return new ReservationResult(true, "NAIVE", read, rows, res.id, res.expiresAt,
                    "SELECT leu available=" + read + (together ? " (ao mesmo tempo que a outra compra)" : "")
                            + " → UPDATE available=" + (read - qty) + " · linhas afetadas=" + rows);
        });
    }

    // ---------- ATOMIC: o banco faz a verificação e a escrita no mesmo comando ----------
    private ReservationResult atomic(UUID orderId, String sku, int qty, String raceId) {
        race.await(raceId);
        return tx.call(() -> {
            int rows = jdbc.update("""
                    update inventory set available = available - ?, version = version + 1, updated_at = now()
                    where sku = ? and available >= ?
                    """, qty, sku, qty);
            if (rows == 0) {
                return new ReservationResult(false, "ATOMIC", -1, 0, null, null,
                        "UPDATE ... WHERE available >= " + qty + " → linhas afetadas=0 (sem estoque)");
            }
            Reservation res = insertReservation(orderId, sku, qty, "ATOMIC", -1, rows);
            return new ReservationResult(true, "ATOMIC", -1, rows, res.id, res.expiresAt,
                    "UPDATE ... WHERE available >= " + qty + " → linhas afetadas=1");
        });
    }

    // ---------- OPTIMISTIC: versão na linha; conflito vira nova tentativa ----------
    private ReservationResult optimistic(UUID orderId, String sku, int qty, String raceId) {
        String gate = raceId;
        StringBuilder history = new StringBuilder();
        for (int attempt = 1; attempt <= 3; attempt++) {
            final String g = gate;
            final int n = attempt;
            try {
                ReservationResult r = tx.call(() -> {
                    InventoryItem item = repo.findById(sku).orElseThrow();
                    int read = item.available;
                    long v = item.version;
                    race.await(g);
                    if (read < qty) {
                        return new ReservationResult(false, "OPTIMISTIC", read, 0, null, null,
                                history + "tentativa " + n + ": leu available=" + read + " (versão " + v + "); sem estoque");
                    }
                    item.available = read - qty;
                    item.updatedAt = Instant.now();
                    repo.saveAndFlush(item);   // UPDATE ... WHERE sku=? AND version=?
                    Reservation res = insertReservation(orderId, sku, qty, "OPTIMISTIC", read, 1);
                    return new ReservationResult(true, "OPTIMISTIC", read, 1, res.id, res.expiresAt,
                            history + "tentativa " + n + ": versão " + v + " → " + (v + 1) + " · linhas afetadas=1");
                });
                return r;
            } catch (ObjectOptimisticLockingFailureException e) {
                history.append("tentativa ").append(n).append(": conflito de versão (linhas afetadas=0); ");
                timeline.event("OPTIMISTIC_CONFLICT", "inventory").flow("inventory>postgres").order(orderId).warn()
                        .title("Conflito de versão detectado").detail("Outra transação gravou antes. Relendo o estoque.").emit();
                gate = null;
            }
        }
        return new ReservationResult(false, "OPTIMISTIC", -1, 0, null, null, history + "desistiu após 3 tentativas");
    }

    // ---------- PESSIMISTIC: fila na linha ----------
    private ReservationResult pessimistic(UUID orderId, String sku, int qty, String raceId) {
        race.await(raceId);
        long t0 = System.currentTimeMillis();
        return tx.call(() -> {
            InventoryItem item = repo.findForUpdate(sku).orElseThrow();   // SELECT ... FOR UPDATE
            long waited = System.currentTimeMillis() - t0;
            if (item.available < qty) {
                return new ReservationResult(false, "PESSIMISTIC", item.available, 0, null, null,
                        "SELECT ... FOR UPDATE esperou " + waited + " ms e leu available=" + item.available + "; sem estoque");
            }
            int read = item.available;
            item.available = read - qty;
            item.updatedAt = Instant.now();
            repo.saveAndFlush(item);
            Reservation res = insertReservation(orderId, sku, qty, "PESSIMISTIC", read, 1);
            return new ReservationResult(true, "PESSIMISTIC", read, 1, res.id, res.expiresAt,
                    "SELECT ... FOR UPDATE (esperou " + waited + " ms) leu " + read + " → UPDATE · linhas afetadas=1");
        });
    }

    private record Reservation(UUID id, Instant expiresAt) {}

    private Reservation insertReservation(UUID orderId, String sku, int qty, String strategy, int read, int rows) {
        UUID id = UUID.randomUUID();
        Instant expires = Instant.now().plusSeconds(settings.integer(S.RESERVATION_TTL));
        jdbc.update("""
                insert into inventory_reservations(id, order_id, sku, quantity, status, strategy, stock_read, rows_affected, expires_at)
                values (?,?,?,?, 'RESERVED', ?,?,?,?)
                """, id, orderId, sku, qty, strategy, read < 0 ? null : read, rows, Timestamp.from(expires));
        return new Reservation(id, expires);
    }

    /** Devolve o estoque de uma reserva ativa. Idempotente: só a primeira chamada encontra status RESERVED. */
    public boolean release(UUID orderId, String newStatus) {
        List<Map<String, Object>> rows = jdbc.queryForList("""
                update inventory_reservations set status = ?, updated_at = now()
                where order_id = ? and status = 'RESERVED' returning sku, quantity
                """, newStatus, orderId);
        for (Map<String, Object> r : rows) {
            jdbc.update("update inventory set available = available + ?, version = version + 1, updated_at = now() where sku = ?",
                    ((Number) r.get("quantity")).intValue(), r.get("sku"));
        }
        return !rows.isEmpty();
    }

    public boolean confirm(UUID orderId) {
        return jdbc.update("update inventory_reservations set status = 'CONFIRMED', updated_at = now() where order_id = ? and status = 'RESERVED'",
                orderId) == 1;
    }

    public List<UUID> dueReservations() {
        return jdbc.queryForList("select order_id from inventory_reservations where status = 'RESERVED' and expires_at < now() order by expires_at limit 50",
                UUID.class);
    }

    /** Botão "Expirar reserva": antecipa o vencimento de todas as reservas ativas. */
    public int expireNow() {
        return jdbc.update("update inventory_reservations set expires_at = now() - interval '1 second' where status = 'RESERVED'");
    }

    public Map<String, Object> reservationOf(UUID orderId) {
        List<Map<String, Object>> l = jdbc.queryForList(
                "select id, status, strategy, rows_affected, expires_at from inventory_reservations where order_id = ? order by created_at desc limit 1", orderId);
        return l.isEmpty() ? null : l.get(0);
    }
}
