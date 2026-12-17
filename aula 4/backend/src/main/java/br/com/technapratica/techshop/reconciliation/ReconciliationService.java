package br.com.technapratica.techshop.reconciliation;

import br.com.technapratica.techshop.lab.LabSettings;
import br.com.technapratica.techshop.lab.S;
import br.com.technapratica.techshop.lab.Timeline;
import br.com.technapratica.techshop.observability.LabMetrics;
import br.com.technapratica.techshop.payments.IntentRepository;
import br.com.technapratica.techshop.payments.PaymentIntent;
import br.com.technapratica.techshop.payments.PaymentStatus;
import br.com.technapratica.techshop.payments.PaymentsService;
import br.com.technapratica.techshop.payments.acl.GatewayCharge;
import br.com.technapratica.techshop.payments.acl.PaymentGateway;
import br.com.technapratica.techshop.payments.Refund;
import br.com.technapratica.techshop.shared.Money;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Collectors;

/**
 * Reconciliação financeira: compara o que NÓS achamos (payment intents, ledger) com o que o PSP FEZ.
 * <ol>
 *   <li>Pagamentos com resultado desconhecido: consulta o PSP pela referência original (o intent).</li>
 *   <li>Cobranças aprovadas que não conhecemos (duplicadas): registra e estorna.</li>
 *   <li>Estornos pendentes: reenvia com a MESMA chave de idempotência.</li>
 * </ol>
 */
@Service
public class ReconciliationService {
    private final JdbcTemplate jdbc;
    private final PaymentGateway psp;
    private final IntentRepository intents;
    private final PaymentsService payments;
    private final LabSettings settings;
    private final Timeline timeline;
    private final LabMetrics metrics;
    private final boolean jobs;
    private final ReentrantLock lock = new ReentrantLock();

    public ReconciliationService(JdbcTemplate jdbc, PaymentGateway psp, IntentRepository intents, PaymentsService payments,
                                 LabSettings settings, Timeline timeline, LabMetrics metrics, @Value("${techshop.jobs.enabled}") boolean jobs) {
        this.jdbc = jdbc;
        this.psp = psp;
        this.intents = intents;
        this.payments = payments;
        this.settings = settings;
        this.timeline = timeline;
        this.metrics = metrics;
        this.jobs = jobs;
    }

    @Scheduled(fixedDelay = 5000, initialDelay = 10000)
    void auto() {
        if (jobs && settings.bool(S.RECON_AUTO)) run("automático", settings.integer(S.RECON_MIN_AGE), true);
    }

    public Map<String, Object> run(String trigger, int minAgeSeconds, boolean quiet) {
        if (!lock.tryLock()) return Map.of("status", "RUNNING", "message", "Já existe uma reconciliação em andamento");
        UUID runId = UUID.randomUUID();
        List<String> findings = new ArrayList<>();
        int[] checked = {0};
        try {
            List<PaymentIntent> open = intents.openOlderThan(minAgeSeconds);
            List<Refund> pendingRefunds = payments.pendingRefunds(3);
            if (quiet && open.isEmpty() && pendingRefunds.isEmpty() && !hasUnknownCharges(minAgeSeconds)) return Map.of("status", "IDLE");

            jdbc.update("insert into reconciliation_runs(id, trigger, status) values (?,?, 'RUNNING')", runId, trigger);
            timeline.event("RECONCILIATION", "reconciliation").flow("reconciliation>acl>psp")
                    .title("Reconciliação iniciada (" + trigger + ")")
                    .detail(open.size() + " pagamento(s) com resultado desconhecido · " + pendingRefunds.size() + " estorno(s) pendente(s)").emit();

            // 1. Pagamentos com resultado desconhecido → pergunta ao PSP pela referência original
            for (PaymentIntent in : open) {
                checked[0]++;
                List<GatewayCharge> charges = psp.chargesByReference(in.id().toString());
                List<GatewayCharge> approved = charges.stream().filter(c -> "APPROVED".equals(c.status())).toList();
                if (!approved.isEmpty()) {
                    GatewayCharge ch = approved.get(0);
                    finding(runId, findings, "CHARGE_FOUND", in.id().toString(), ch.id(), ch.amountCents(), "CONFIRMAR_PAGAMENTO",
                            "O " + psp.displayName(ch.provider()) + " cobrou " + Money.format(ch.amountCents()) + " e nós não sabíamos (resposta e webhook perdidos)");
                    timeline.event("RECONCILIATION", "reconciliation").flow("reconciliation>acl>psp>payments").order(in.orderId()).warn()
                            .title("Reconciliador descobriu a cobrança " + ch.id())
                            .detail("Intent estava " + in.status() + "; o PSP diz APPROVED. Registrando o fato.").emit();
                    payments.confirmCharge(in.id(), ch.id(), "reconciliação");
                } else if (charges.stream().anyMatch(c -> !c.approved() && !GatewayCharge.DECLINED.equals(c.status()))) {
                    continue;   // provedor ainda processando: espera a próxima execução
                } else if (charges.stream().anyMatch(c -> GatewayCharge.DECLINED.equals(c.status()))) {
                    finding(runId, findings, "CHARGE_DECLINED", in.id().toString(), null, in.amountCents(), "FALHAR_PAGAMENTO",
                            "O PSP recusou a cobrança");
                    payments.failCharge(in.id(), "RECUSADO_PELO_PSP", "reconciliação");
                } else {
                    finding(runId, findings, "NOT_CHARGED", in.id().toString(), null, in.amountCents(), "LIBERAR_PARA_RETRY",
                            "Nenhuma cobrança no PSP: é seguro tentar de novo");
                    jdbc.update("update payment_intents set status = 'REQUIRES_PAYMENT', last_error = 'NAO_COBRADO', updated_at = now() where id = ? and status in ('UNKNOWN','PROCESSING')",
                            in.id());
                    timeline.event("RECONCILIATION", "reconciliation").order(in.orderId())
                            .title("PSP não tem cobrança para o intent").detail("Intent volta para REQUIRES_PAYMENT; nada a estornar.").emit();
                }
            }

            // 2. Cobranças aprovadas que não correspondem ao pagamento registrado (cobrança duplicada)
            Map<String, PaymentIntent> byRef = intents.all().stream().collect(Collectors.toMap(i -> i.id().toString(), i -> i));
            for (GatewayCharge ch : psp.allCharges()) {
                if (!"APPROVED".equals(ch.status())) continue;
                PaymentIntent in = byRef.get(ch.reference());
                if (in == null || !PaymentStatus.PAID.contains(in.status()) || ch.id().equals(in.pspChargeId())) continue;
                if (payments.refundByCharge(ch.id()).isPresent()) continue;
                if (minAgeSeconds > 0 && in.updatedAt().isAfter(java.time.Instant.now().minusSeconds(minAgeSeconds))) continue;
                checked[0]++;
                metrics.duplicateCharge();
                finding(runId, findings, "DUPLICATE_CHARGE", in.id().toString(), ch.id(), ch.amountCents(), "ESTORNAR",
                        "Segunda cobrança aprovada para o mesmo pedido (" + psp.displayName(ch.provider()) + ")");
                timeline.event("DUPLICATE_CHARGE", "reconciliation").flow("reconciliation>acl>psp>payments").order(in.orderId()).error()
                        .title("Cobrança duplicada encontrada: " + ch.id())
                        .detail("O pedido já estava pago com " + in.pspChargeId() + " (" + psp.displayName(in.pspProvider())
                                + "); esta cobrança está no " + psp.displayName(ch.provider()) + ". Registrando no ledger e estornando nela.").emit();
                payments.registerExtraCharge(in.id(), ch.id(), ch.amountCents(), "reconciliação", ch.provider());
            }

            // 3. Estornos pendentes → reenvia com a mesma chave
            for (Refund r : pendingRefunds) {
                checked[0]++;
                finding(runId, findings, "REFUND_PENDING", r.intentId().toString(), r.chargeId(), r.amountCents(), "REENVIAR_ESTORNO",
                        "Reenviando com a chave " + r.pspIdempotencyKey());
                timeline.event("RECONCILIATION", "reconciliation").flow("reconciliation>acl>psp").order(r.orderId())
                        .title("Reenviando estorno pendente").detail("Mesma Idempotency-Key " + r.pspIdempotencyKey() + ": o PSP não estorna duas vezes").emit();
                payments.executeRefund(r);
            }

            jdbc.update("update reconciliation_runs set status = 'OK', checked = ?, findings = ?, finished_at = now() where id = ?",
                    checked[0], findings.size(), runId);
            timeline.event("RECONCILIATION", "reconciliation").success()
                    .title("Reconciliação concluída").detail(checked[0] + " item(ns) verificados · " + findings.size() + " achado(s)").emit();
            return Map.of("status", "OK", "runId", runId, "checked", checked[0], "findings", findings);
        } catch (Exception e) {
            metrics.reconciliationFailure();
            jdbc.update("""
                    insert into reconciliation_runs(id, trigger, status, error, finished_at) values (?,?, 'FAILED', ?, now())
                    on conflict (id) do update set status = 'FAILED', error = excluded.error, finished_at = now()
                    """, runId, trigger, e.getMessage());
            timeline.event("RECONCILIATION_FAILED", "reconciliation").error()
                    .title("Reconciliação falhou").detail(e.getClass().getSimpleName() + ": " + e.getMessage()).emit();
            return Map.of("status", "FAILED", "error", String.valueOf(e.getMessage()));
        } finally {
            lock.unlock();
        }
    }

    private boolean hasUnknownCharges(int minAge) {
        try {
            Map<String, PaymentIntent> byRef = intents.all().stream().collect(Collectors.toMap(i -> i.id().toString(), i -> i));
            for (GatewayCharge ch : psp.allCharges()) {
                if (!"APPROVED".equals(ch.status())) continue;
                PaymentIntent in = byRef.get(ch.reference());
                if (in != null && PaymentStatus.PAID.contains(in.status()) && !ch.id().equals(in.pspChargeId())
                        && payments.refundByCharge(ch.id()).isEmpty()
                        && in.updatedAt().isBefore(java.time.Instant.now().minusSeconds(minAge))) return true;
            }
        } catch (Exception e) {
            return true;   // PSP fora: deixa a execução registrar a falha
        }
        return false;
    }

    private void finding(UUID runId, List<String> list, String type, String reference, String chargeId, long amount, String action, String detail) {
        jdbc.update("""
                insert into reconciliation_findings(run_id, type, reference, charge_id, amount_cents, action, detail)
                values (?,?,?,?,?,?,?)
                """, runId, type, reference, chargeId, amount, action, detail);
        list.add(type + " · " + detail);
    }

    /**
     * Divergências: por referência (intent), o líquido no PSP (cobrado − estornado) contra o líquido no ledger
     * (pagamentos − estornos). Inclui o que ainda está "em trânsito" (ex.: outbox parada).
     */
    public List<Map<String, Object>> divergences() {
        Map<String, Long> pspNet = new HashMap<>();
        Map<String, String> pspCharges = new HashMap<>();
        Map<String, String> chargeRef = new HashMap<>();
        for (GatewayCharge ch : psp.allCharges()) {
            if (!"APPROVED".equals(ch.status())) continue;
            pspNet.merge(ch.reference(), ch.amountCents() - ch.refundedCents(), Long::sum);
            pspCharges.merge(ch.reference(), ch.id(), (a, b) -> a + ", " + b);
            chargeRef.put(ch.id(), ch.reference());
        }
        Map<String, Long> ledgerNet = new HashMap<>();
        jdbc.query("""
                select reference, sum(case when type = 'PAYMENT' then e.amount_cents else -e.amount_cents end) as net
                from ledger_transactions t join ledger_entries e on e.transaction_id = t.id
                where t.type in ('PAYMENT', 'REFUND') and e.direction = 'DEBIT' and reference is not null
                group by reference
                """, rs -> { ledgerNet.put(rs.getString("reference"), rs.getLong("net")); });
        List<Map<String, Object>> out = new ArrayList<>();
        java.util.Set<String> refs = new java.util.HashSet<>(pspNet.keySet());
        refs.addAll(ledgerNet.keySet());
        for (String ref : refs) {
            long p = pspNet.getOrDefault(ref, 0L);
            long l = ledgerNet.getOrDefault(ref, 0L);
            if (p == l) continue;
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("reference", ref);
            intents.find(UUID.fromString(ref)).ifPresent(i -> {
                m.put("orderId", i.orderId());
                m.put("customerId", i.customerId());
                m.put("intentStatus", i.status());
            });
            m.put("pspNetCents", p);
            m.put("ledgerNetCents", l);
            m.put("differenceCents", p - l);
            m.put("pspCharges", pspCharges.get(ref));
            m.put("explanation", p > l
                    ? "O PSP cobrou mais do que o ledger registrou (cobrança desconhecida, duplicada ou evento ainda não processado)"
                    : "O ledger registrou mais do que o PSP cobrou (efeito duplicado no ledger)");
            out.add(m);
        }
        return out;
    }
}
