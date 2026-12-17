package br.com.technapratica.techshop.reconciliation;

import br.com.technapratica.techshop.ledger.LedgerService;
import br.com.technapratica.techshop.payments.acl.GatewayCharge;
import br.com.technapratica.techshop.payments.acl.PaymentGateway;
import br.com.technapratica.techshop.wallet.WalletService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/finance")
public class FinanceController {
    private final WalletService wallets;
    private final LedgerService ledger;
    private final PaymentGateway psp;
    private final ReconciliationService reconciliation;
    private final JdbcTemplate jdbc;

    public FinanceController(WalletService wallets, LedgerService ledger, PaymentGateway psp, ReconciliationService reconciliation, JdbcTemplate jdbc) {
        this.wallets = wallets;
        this.ledger = ledger;
        this.psp = psp;
        this.reconciliation = reconciliation;
        this.jdbc = jdbc;
    }

    /** Tudo o que o painel financeiro mostra, lido do banco e do PSP no momento da consulta. */
    @GetMapping("/summary")
    public Map<String, Object> summary() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("wallets", wallets.wallets());
        m.put("accounts", ledger.accounts());
        m.put("ledger", ledger.health());
        m.put("transactions", ledger.transactions(30));
        try {
            List<GatewayCharge> charges = psp.allCharges();
            m.put("pspCharges", charges);
            m.put("pspRefunds", psp.allRefunds());
            m.put("divergences", reconciliation.divergences());
            m.put("pspAvailable", true);
        } catch (Exception e) {
            m.put("pspAvailable", false);
            m.put("pspError", e.getMessage());
            m.put("pspCharges", List.of());
            m.put("pspRefunds", List.of());
            m.put("divergences", List.of());
        }
        m.put("refunds", jdbc.queryForList("select id, order_id, charge_id, amount_cents, status, reason, psp_idempotency_key, psp_refund_id, attempts, last_error, created_at from refunds order by created_at desc"));
        Map<String, Object> pending = new LinkedHashMap<>();
        pending.put("unknownPayments", jdbc.queryForList("""
                select i.id, i.order_id, i.customer_id, i.amount_cents, i.status, i.last_error, i.updated_at,
                       extract(epoch from now() - i.updated_at)::bigint as age_seconds
                from payment_intents i where i.status in ('UNKNOWN', 'PROCESSING') order by i.updated_at
                """));
        pending.put("pendingRefunds", jdbc.queryForList("select id, order_id, charge_id, amount_cents, attempts, last_error from refunds where status = 'PENDING'"));
        pending.put("activeHolds", jdbc.queryForList("select intent_id, customer_id, amount_cents, created_at from wallet_holds where status = 'ACTIVE'"));
        pending.put("outboxPending", jdbc.queryForObject("select count(*) from outbox_events where status = 'PENDING'", Long.class));
        m.put("pending", pending);
        m.put("reconciliationRuns", jdbc.queryForList("select id, trigger, status, checked, findings, error, started_at, finished_at from reconciliation_runs order by started_at desc limit 10"));
        m.put("reconciliationFindings", jdbc.queryForList("select type, reference, charge_id, amount_cents, action, detail, created_at from reconciliation_findings order by id desc limit 20"));
        return m;
    }

    @PostMapping("/reconcile")
    public Map<String, Object> reconcile() {
        return reconciliation.run("manual (painel)", 0, false);
    }
}
