package br.com.technapratica.techshop.ledger;

import br.com.technapratica.techshop.lab.Timeline;
import br.com.technapratica.techshop.shared.Correlation;
import br.com.technapratica.techshop.shared.Money;
import br.com.technapratica.techshop.wallet.WalletService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Ledger de partidas dobradas, valores em centavos.
 * <ul>
 *   <li>Carteiras e lojista são PASSIVOS da TechShop (dinheiro que devemos a alguém): saldo = créditos − débitos.</li>
 *   <li>O caixa custodiado no PSP é ATIVO: saldo = débitos − créditos.</li>
 *   <li>Compra: DÉBITO carteira do cliente, CRÉDITO lojista. Estorno: o lançamento inverso (nunca UPDATE).</li>
 *   <li>Idempotência financeira: ledger_transactions.idempotency_key é UNIQUE.</li>
 *   <li>Balanceamento garantido pelo banco (constraint trigger no COMMIT).</li>
 * </ul>
 */
@Service
public class LedgerService {
    public static final String CUSTODY = "cash:psp-custody";
    public static final String MERCHANT = "merchant:techshop";

    public record Entry(String accountCode, String direction, long amountCents) {}

    private final JdbcTemplate jdbc;
    private final WalletService wallet;
    private final Timeline timeline;

    public LedgerService(JdbcTemplate jdbc, WalletService wallet, Timeline timeline) {
        this.jdbc = jdbc;
        this.wallet = wallet;
        this.timeline = timeline;
    }

    public static String walletAccount(String customerId) {
        return "wallet:" + customerId;
    }

    /** Deve rodar dentro de uma transação. Retorna false se a chave já foi lançada (efeito único). */
    public boolean post(String idempotencyKey, String type, String reference, String externalId, String description,
                        String currency, List<Entry> entries) {
        long debits = entries.stream().filter(e -> e.direction().equals("DEBIT")).mapToLong(Entry::amountCents).sum();
        long credits = entries.stream().filter(e -> e.direction().equals("CREDIT")).mapToLong(Entry::amountCents).sum();
        if (debits != credits) throw new IllegalArgumentException("Lançamento desbalanceado: " + debits + " ≠ " + credits);

        UUID txId = UUID.randomUUID();
        int inserted = jdbc.update("""
                insert into ledger_transactions(id, idempotency_key, type, reference, external_id, description, correlation_id)
                values (?,?,?,?,?,?,?) on conflict (idempotency_key) do nothing
                """, txId, idempotencyKey, type, reference, externalId, description, Correlation.current());
        if (inserted == 0) return false;

        for (Entry e : entries) {
            Map<String, Object> acc = jdbc.queryForMap("select id, type from accounts where code = ?", e.accountCode());
            UUID accountId = (UUID) acc.get("id");
            jdbc.update("insert into ledger_entries(transaction_id, account_id, direction, amount_cents, currency) values (?,?,?,?,?)",
                    txId, accountId, e.direction(), e.amountCents(), currency);
            boolean asset = "ASSET".equals(acc.get("type"));
            long delta = (e.direction().equals("DEBIT") == asset) ? e.amountCents() : -e.amountCents();
            jdbc.update("update accounts set balance_cents = balance_cents + ? where id = ?", delta, accountId);
            jdbc.update("update wallets set balance_cents = balance_cents + ?, updated_at = now() where account_id = ?", delta, accountId);
        }
        return true;
    }

    public boolean postPayment(String key, UUID intentId, String chargeId, String customerId, long amount, String currency,
                               String description) {
        boolean posted = post(key, "PAYMENT", intentId.toString(), chargeId, description, currency, List.of(
                new Entry(walletAccount(customerId), "DEBIT", amount),
                new Entry(MERCHANT, "CREDIT", amount)));
        if (posted) wallet.captureHold(intentId);
        return posted;
    }

    public boolean postRefund(String key, UUID intentId, String refundId, String customerId, long amount, String currency,
                              String description) {
        return post(key, "REFUND", intentId.toString(), refundId, description, currency, List.of(
                new Entry(MERCHANT, "DEBIT", amount),
                new Entry(walletAccount(customerId), "CREDIT", amount)));
    }

    public void postFunding(String customerId, long amount) {
        post("funding:" + customerId, "FUNDING", null, null, "Saldo inicial de " + customerId + " (" + Money.format(amount) + ")",
                "BRL", List.of(new Entry(CUSTODY, "DEBIT", amount), new Entry(walletAccount(customerId), "CREDIT", amount)));
    }

    /** Verificações do painel financeiro: débitos = créditos por moeda, e projeção = soma dos lançamentos. */
    public Map<String, Object> health() {
        Map<String, Object> m = new LinkedHashMap<>();
        List<Map<String, Object>> byCurrency = jdbc.queryForList("""
                select currency,
                       coalesce(sum(amount_cents) filter (where direction = 'DEBIT'), 0)  as debits,
                       coalesce(sum(amount_cents) filter (where direction = 'CREDIT'), 0) as credits
                from ledger_entries group by currency
                """);
        boolean balanced = byCurrency.stream().allMatch(r -> ((Number) r.get("debits")).longValue() == ((Number) r.get("credits")).longValue());
        m.put("balanced", balanced);
        m.put("byCurrency", byCurrency);
        List<Map<String, Object>> mismatched = jdbc.queryForList("""
                select a.code, a.balance_cents as projected,
                       coalesce(sum(case when (e.direction = 'DEBIT') = (a.type = 'ASSET') then e.amount_cents else -e.amount_cents end), 0) as from_entries
                from accounts a left join ledger_entries e on e.account_id = a.id
                group by a.id, a.code, a.balance_cents
                having a.balance_cents <> coalesce(sum(case when (e.direction = 'DEBIT') = (a.type = 'ASSET') then e.amount_cents else -e.amount_cents end), 0)
                """);
        m.put("projectionMismatches", mismatched);
        return m;
    }

    public List<Map<String, Object>> accounts() {
        return jdbc.queryForList("select code, name, type, currency, balance_cents from accounts order by type, code");
    }

    public List<Map<String, Object>> transactions(int limit) {
        List<Map<String, Object>> txs = jdbc.queryForList(
                "select id, idempotency_key, type, reference, external_id, description, created_at from ledger_transactions order by created_at desc limit ?", limit);
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> t : txs) {
            Map<String, Object> m = new LinkedHashMap<>(t);
            m.put("entries", jdbc.queryForList("""
                    select a.code as account, e.direction, e.amount_cents, e.currency
                    from ledger_entries e join accounts a on a.id = e.account_id where e.transaction_id = ? order by e.id
                    """, t.get("id")));
            out.add(m);
        }
        return out;
    }

    public void timelinePosted(String what, UUID orderId, String detail) {
        timeline.event("LEDGER_POSTED", "ledger").flow("kafka>ledger>postgres").order(orderId).success()
                .title(what).detail(detail).emit();
    }
}
