package br.com.technapratica.techshop.payments;

import br.com.technapratica.techshop.events.DomainEvents;
import br.com.technapratica.techshop.lab.LabSettings;
import br.com.technapratica.techshop.lab.S;
import br.com.technapratica.techshop.lab.Timeline;
import br.com.technapratica.techshop.observability.LabMetrics;
import br.com.technapratica.techshop.orders.Order;
import br.com.technapratica.techshop.orders.OrderRepository;
import br.com.technapratica.techshop.orders.OrderStatus;
import br.com.technapratica.techshop.payments.acl.ChargeRequest;
import br.com.technapratica.techshop.payments.acl.GatewayCharge;
import br.com.technapratica.techshop.payments.acl.GatewayRefund;
import br.com.technapratica.techshop.payments.acl.PaymentGateway;
import br.com.technapratica.techshop.payments.acl.PspRouter;
import br.com.technapratica.techshop.shared.Money;
import br.com.technapratica.techshop.shared.NotFoundException;
import br.com.technapratica.techshop.shared.Tx;
import br.com.technapratica.techshop.wallet.WalletService;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Módulo Payments: Payment Intent (o que queremos cobrar, um por pedido) e Payment Attempts (cada chamada ao PSP).
 *
 * <p>Regras que este módulo demonstra:
 * <ul>
 *   <li>A chamada ao PSP acontece FORA de transação do banco (nunca segure locks esperando a rede).</li>
 *   <li>Timeout ≠ recusa. Timeout → UNKNOWN (o PSP pode ter cobrado). Recusa → FAILED.</li>
 *   <li>Modo corrigido: todas as tentativas usam a MESMA chave no PSP (derivada do intent) → retry não cobra de novo.</li>
 *   <li>Modo vulnerável: cada tentativa gera chave nova → o retry depois de um timeout cobra duas vezes.</li>
 * </ul>
 */
@Service
public class PaymentsService {

    public enum Outcome { SUCCEEDED, DECLINED, INSUFFICIENT_FUNDS, UNKNOWN, UNAVAILABLE, IN_PROGRESS, ALREADY_SUCCEEDED, NOT_PAYABLE, FAILED }

    public record PayResult(Outcome outcome, UUID intentId, UUID attemptId, String chargeId, String message) {}

    private record Prepared(PayResult done, PaymentIntent intent, Order order, UUID attemptId, int attemptNo, String pspKey, String provider) {}

    private record Applied(boolean applied, UUID orderId, String note, boolean mainCharge) {}

    static final RowMapper<Refund> REFUND_MAPPER = (rs, i) -> new Refund(
            rs.getObject("id", UUID.class), rs.getObject("intent_id", UUID.class), rs.getObject("order_id", UUID.class),
            rs.getString("charge_id"), rs.getLong("amount_cents"), rs.getString("currency"), rs.getString("status"),
            rs.getString("reason"), rs.getString("psp_idempotency_key"), rs.getString("psp_refund_id"), rs.getInt("attempts"),
            rs.getString("psp_provider"));

    private final JdbcTemplate jdbc;
    private final IntentRepository intents;
    private final OrderRepository orders;
    private final WalletService wallet;
    private final DomainEvents events;
    private final PaymentGateway gateway;
    private final PspRouter router;
    private final LabSettings settings;
    private final Timeline timeline;
    private final LabMetrics metrics;
    private final Tx tx;
    private final ApplicationEventPublisher signals;

    public PaymentsService(JdbcTemplate jdbc, IntentRepository intents, OrderRepository orders, WalletService wallet,
                           DomainEvents events, PaymentGateway gateway, PspRouter router, LabSettings settings, Timeline timeline, LabMetrics metrics,
                           Tx tx, ApplicationEventPublisher signals) {
        this.jdbc = jdbc;
        this.intents = intents;
        this.orders = orders;
        this.wallet = wallet;
        this.events = events;
        this.gateway = gateway;
        this.router = router;
        this.settings = settings;
        this.timeline = timeline;
        this.metrics = metrics;
        this.tx = tx;
        this.signals = signals;
    }

    // =====================================================================================
    // Cobrança
    // =====================================================================================

    public PayResult pay(UUID orderId, String source) {
        boolean idem = settings.bool(S.IDEMPOTENCY);
        Prepared p = tx.call(() -> prepare(orderId, source, idem));
        if (p.done() != null) return p.done();

        PaymentIntent intent = p.intent();
        Order order = p.order();
        int timeout = settings.integer(S.PSP_TIMEOUT_MS);
        String psp = gateway.displayName(p.provider());
        timeline.event(p.attemptNo() > 1 ? "RETRY" : "PAYMENT_REQUESTED", "payments").flow("payments>acl>psp")
                .order(orderId).attempt(p.attemptId()).customer(order.customerId())
                .title(p.attemptNo() > 1 ? "Retry do pagamento no " + psp + " (tentativa " + p.attemptNo() + ")" : "Pagamento solicitado ao " + psp)
                .detail(Money.format(intent.amountCents()) + " · Idempotency-Key no " + psp + ": " + p.pspKey()
                        + (idem ? " (estável, derivada do Payment Intent)" : " (NOVA a cada tentativa — modo vulnerável)")
                        + " · timeout " + timeout + " ms")
                .emit();

        ChargeRequest request = new ChargeRequest(intent.id().toString(), intent.customerId(), intent.amountCents(),
                intent.currency(), "TechShop pedido " + orderId);
        long t0 = System.currentTimeMillis();
        try {
            GatewayCharge ch = gateway.charge(p.provider(), p.pspKey(), request);
            long ms = System.currentTimeMillis() - t0;
            if (ch.approved()) {
                metrics.payment("approved");
                metrics.pspCall(p.provider(), "approved");
                timeline.event("PSP_RESPONSE", "psp").flow("psp>acl>payments").order(orderId).attempt(p.attemptId()).success()
                        .title(psp + " aprovou a cobrança " + ch.id())
                        .detail(ch.replayed()
                                ? "Resposta reaproveitada pela Idempotency-Key: o PSP devolveu a cobrança existente, sem cobrar de novo (" + ms + " ms)"
                                : "Cobrança nova criada no PSP (" + ms + " ms)")
                        .emit();
                finishAttempt(p.attemptId(), "SUCCEEDED", ch.id(), 200, null, ms);
                confirmCharge(intent.id(), ch.id(), source + " · resposta síncrona");
                return new PayResult(Outcome.SUCCEEDED, intent.id(), p.attemptId(), ch.id(), "Pagamento aprovado");
            }
            metrics.payment("declined");
            metrics.pspCall(p.provider(), "declined");
            finishAttempt(p.attemptId(), "DECLINED", ch.id(), 402, "recusado pelo emissor", ms);
            timeline.event("PSP_RESPONSE", "psp").flow("psp>acl>payments").order(orderId).attempt(p.attemptId()).warn()
                    .title(psp + " recusou a cobrança (falha FINANCEIRA)")
                    .detail("Resposta definitiva: nada foi cobrado. O pedido pode ser cancelado com segurança.").emit();
            failCharge(intent.id(), "RECUSADO_PELO_PSP", source);
            return new PayResult(Outcome.DECLINED, intent.id(), p.attemptId(), ch.id(), "Pagamento recusado pelo PSP");
        } catch (PspExceptions.Timeout e) {
            long ms = System.currentTimeMillis() - t0;
            metrics.payment("timeout");
            metrics.pspCall(p.provider(), "timeout");
            tx.run(() -> {
                finishAttemptInTx(p.attemptId(), "TIMEOUT", null, null, "sem resposta em " + timeout + " ms", ms);
                jdbc.update("update payment_intents set status = 'UNKNOWN', last_error = 'TIMEOUT', updated_at = now() where id = ? and status = 'PROCESSING'",
                        intent.id());
            });
            PaymentIntent now = intents.get(intent.id());
            if (PaymentStatus.PAID.contains(now.status())) {
                timeline.event("TIMEOUT", "psp").flow("payments>acl>psp").order(orderId).attempt(p.attemptId()).warn()
                        .title("Timeout no PSP, mas o webhook já confirmou")
                        .detail("A resposta síncrona se perdeu; o webhook chegou antes e o pagamento já está " + now.status() + ".").emit();
                return new PayResult(Outcome.SUCCEEDED, intent.id(), p.attemptId(), now.pspChargeId(), "Pagamento confirmado pelo webhook");
            }
            timeline.event("TIMEOUT", "psp").flow("payments>acl>psp").order(orderId).attempt(p.attemptId()).error()
                    .title("Timeout no " + psp + ": resultado financeiro DESCONHECIDO")
                    .detail("Falha de comunicação, não financeira: o PSP pode ter cobrado. Pedido continua PAYMENT_PENDING e a reserva é mantida.")
                    .emit();
            return new PayResult(Outcome.UNKNOWN, intent.id(), p.attemptId(), null,
                    "Tempo esgotado. Não sabemos se a cobrança aconteceu: é seguro pagar novamente.");
        } catch (PspExceptions.Unavailable | PspExceptions.Rejected e) {
            long ms = System.currentTimeMillis() - t0;
            metrics.payment("unavailable");
            metrics.pspCall(p.provider(), "unavailable");
            tx.run(() -> {
                finishAttemptInTx(p.attemptId(), "UNAVAILABLE", null, 503, e.getMessage(), ms);
                jdbc.update("update payment_intents set status = 'REQUIRES_PAYMENT', last_error = 'PSP_INDISPONIVEL', updated_at = now() where id = ? and status = 'PROCESSING'",
                        intent.id());
            });
            timeline.event("PSP_UNAVAILABLE", "psp").flow("payments>acl>psp").order(orderId).attempt(p.attemptId()).warn()
                    .title(psp + " indisponível (" + e.getMessage() + ")")
                    .detail("A requisição foi recusada antes de ser processada: nada foi cobrado. Tentar de novo é seguro.").emit();
            if ("v2".equals(intent.checkoutVersion()) && !source.contains("auto-retry")) {
                sleep(700);
                timeline.event("RETRY", "payments").flow("payments>acl>psp").order(orderId)
                        .title("checkout_v2: nova tentativa automática após indisponibilidade")
                        .detail("Funcionalidade liberada pela feature flag checkout_v2").emit();
                return pay(orderId, source + " · auto-retry");
            }
            return new PayResult(Outcome.UNAVAILABLE, intent.id(), p.attemptId(), null, "PSP indisponível. Nada foi cobrado; tente novamente.");
        }
    }

    private Prepared prepare(UUID orderId, String source, boolean idem) {
        Order order = orders.get(orderId);
        PaymentIntent intent = intents.lockOrCreate(order);
        if (PaymentStatus.PAID.contains(intent.status())) {
            return done(intent, order, Outcome.ALREADY_SUCCEEDED, "Pagamento já confirmado (" + intent.pspChargeId() + "): nada a cobrar de novo");
        }
        if (PaymentStatus.FAILED.equals(intent.status()) || PaymentStatus.CANCELLED.equals(intent.status())) {
            return done(intent, order, Outcome.FAILED, "Pagamento encerrado: " + intent.lastError());
        }
        if (!OrderStatus.ACTIVE.contains(order.status())) {
            return done(intent, order, Outcome.NOT_PAYABLE, "Pedido está " + order.status() + ": não aceita pagamento");
        }
        if (PaymentStatus.PROCESSING.equals(intent.status())) {
            Integer inFlight = jdbc.queryForObject("""
                    select count(*) from payment_attempts where intent_id = ? and status = 'SENT'
                    and created_at > now() - (? * interval '1 millisecond')
                    """, Integer.class, intent.id(), settings.integer(S.PSP_TIMEOUT_MS) + 2000);
            if (inFlight != null && inFlight > 0) {
                return done(intent, order, Outcome.IN_PROGRESS, "Já existe uma tentativa em andamento para este pagamento");
            }
        }
        if (!wallet.hasActiveHold(intent.id())) {
            if (!wallet.placeHold(intent.id(), intent.customerId(), intent.amountCents())) {
                intents.setStatus(intent.id(), PaymentStatus.FAILED, "SALDO_INSUFICIENTE");
                events.publish("PaymentFailed", orderId, order.sagaMode(), Map.of(
                        "intentId", intent.id().toString(), "customerId", intent.customerId(),
                        "amountCents", intent.amountCents(), "reason", "SALDO_INSUFICIENTE"));
                timeline.event("INSUFFICIENT_FUNDS", "wallet").flow("payments>wallet>postgres").order(orderId).warn()
                        .customer(intent.customerId())
                        .title("Saldo insuficiente na carteira")
                        .detail("UPDATE wallets ... WHERE saldo - bloqueado >= " + Money.format(intent.amountCents()) + " → linhas afetadas=0")
                        .emit();
                UUID iid = intent.id();
                Tx.afterCommit(() -> signals.publishEvent(new PaymentSignals.Failed(orderId, iid, "SALDO_INSUFICIENTE", source)));
                return done(intent, order, Outcome.INSUFFICIENT_FUNDS, "Saldo insuficiente na carteira");
            }
            timeline.event("WALLET_HOLD", "wallet").flow("payments>wallet>postgres").order(orderId).customer(intent.customerId())
                    .title("Valor bloqueado na carteira: " + Money.format(intent.amountCents()))
                    .detail("Saldo disponível = saldo − bloqueios. Impede gasto concorrente acima do saldo.").emit();
        }
        Integer last = jdbc.queryForObject("select coalesce(max(attempt_no), 0) from payment_attempts where intent_id = ?", Integer.class, intent.id());
        int no = (last == null ? 0 : last) + 1;
        String key = idem ? "pi_" + intent.id() : "rnd_" + UUID.randomUUID();
        PspRouter.Decision route = route(intent, orderId);
        UUID attemptId = UUID.randomUUID();
        jdbc.update("""
                insert into payment_attempts(id, intent_id, attempt_no, psp_idempotency_key, status, source, psp_provider, routing_source)
                values (?,?,?,?, 'SENT', ?, ?, ?)
                """, attemptId, intent.id(), no, key, source, route.provider(), route.source());
        jdbc.update("update payment_intents set status = 'PROCESSING', psp_idempotency_key = ?, psp_provider = ?, updated_at = now() where id = ?",
                key, route.provider(), intent.id());
        orders.transition(orderId, Set.of(OrderStatus.CREATED, OrderStatus.RESERVED), OrderStatus.PAYMENT_PENDING, null);
        return new Prepared(null, intent, order, attemptId, no, key, route.provider());
    }

    private static Prepared done(PaymentIntent i, Order o, Outcome outcome, String message) {
        return new Prepared(new PayResult(outcome, i.id(), null, i.pspChargeId(), message), i, o, null, 0, null, i.pspProvider());
    }

    /**
     * Qual PSP atende esta tentativa. Corrigido (psp.sticky_routing = true): o Flagsmith decide só na primeira tentativa
     * e o provedor fica gravado no intent; retries vão ao MESMO PSP, onde a Idempotency-Key protege.
     * Vulnerável: a flag é avaliada de novo a cada tentativa; se o rollout mudou no meio de um timeout,
     * o retry vai para OUTRO PSP com a mesma chave e o cliente é cobrado duas vezes.
     */
    private PspRouter.Decision route(PaymentIntent intent, UUID orderId) {
        boolean sticky = settings.bool(S.PSP_STICKY);
        if (sticky && intent.pspProvider() != null) {
            String name = gateway.displayName(intent.pspProvider());
            timeline.event("PSP_ROUTED", "payments").flow("payments>acl").order(orderId).customer(intent.customerId())
                    .title("Provedor mantido: " + name)
                    .detail("O intent já foi enviado ao " + name + ". Retry no MESMO PSP: a Idempotency-Key só vale dentro dele.").emit();
            metrics.pspRoute(intent.pspProvider(), "sticky");
            return new PspRouter.Decision(intent.pspProvider(), "sticky", "provedor fixado no intent");
        }
        PspRouter.Decision d = router.decide(intent.customerId());
        boolean switched = intent.pspProvider() != null && !intent.pspProvider().equals(d.provider());
        var ev = timeline.event(switched ? "PSP_SWITCHED" : "PSP_ROUTED", "payments").flow("payments>acl>flagsmith")
                .order(orderId).customer(intent.customerId())
                .title(switched
                        ? "Retry roteado para OUTRO PSP: " + gateway.displayName(intent.pspProvider()) + " → " + gateway.displayName(d.provider())
                        : "PSP escolhido: " + gateway.displayName(d.provider()))
                .detail(d.detail() + (switched ? " · roteamento NÃO fixado no intent (modo vulnerável): a chave " +
                        "do PSP anterior não protege este retry" : ""));
        if (switched) ev.error();
        else if (!"flagsmith".equals(d.source())) ev.warn();
        ev.emit();
        return d;
    }

    private void finishAttempt(UUID attemptId, String status, String chargeId, Integer http, String error, Long ms) {
        tx.run(() -> finishAttemptInTx(attemptId, status, chargeId, http, error, ms));
    }

    private void finishAttemptInTx(UUID attemptId, String status, String chargeId, Integer http, String error, Long ms) {
        jdbc.update("""
                update payment_attempts set status = ?, psp_charge_id = ?, http_status = ?, error = ?, duration_ms = ?, finished_at = now()
                where id = ?
                """, status, chargeId, http, error, ms, attemptId);
    }

    /**
     * Registra que o PSP cobrou {@code chargeId} para este intent. Chamado pela resposta síncrona, pelo webhook
     * e pela reconciliação. Idempotente no modo corrigido (lock na linha + checagem de estado).
     */
    public boolean confirmCharge(UUID intentId, String chargeId, String source) {
        boolean idem = settings.bool(S.IDEMPOTENCY);
        Applied r = tx.call(() -> {
            // Modo vulnerável: lê sem lock (check-then-act). Duas entregas simultâneas passam pela checagem.
            PaymentIntent in = idem ? intents.lock(intentId) : intents.get(intentId);
            if (PaymentStatus.PAID.contains(in.status())) {
                return new Applied(false, in.orderId(), chargeId.equals(in.pspChargeId()) ? "ALREADY" : "EXTRA_CHARGE", false);
            }
            if (!idem) sleep(150);   // janela da corrida, para a demonstração ser reproduzível
            jdbc.update("update payment_intents set status = 'SUCCEEDED', psp_charge_id = ?, last_error = null, updated_at = now() where id = ?",
                    chargeId, intentId);
            Order o = orders.get(in.orderId());
            events.publish("PaymentConfirmed", o.id(), o.sagaMode(), paymentData(in, chargeId, source, false));
            return new Applied(true, o.id(), null, true);
        });
        if (r.applied()) {
            timeline.event("PAYMENT_CONFIRMED", "payments").flow("payments>postgres>outbox").order(r.orderId()).success()
                    .title("Pagamento confirmado (" + source + ")")
                    .detail("Payment Intent → SUCCEEDED · cobrança " + chargeId + " · evento PaymentConfirmed gravado").emit();
            signals.publishEvent(new PaymentSignals.Succeeded(r.orderId(), intentId, chargeId, source));
        } else if ("ALREADY".equals(r.note())) {
            timeline.event("DUPLICATE_IGNORED", "payments").order(r.orderId())
                    .title("Confirmação repetida ignorada (" + source + ")")
                    .detail("O intent já está pago com a cobrança " + chargeId + ". Nenhum efeito duplicado.").emit();
        }
        return r.applied();
    }

    /** Cobrança extra encontrada pela reconciliação: registra no ledger (aconteceu de verdade) e estorna. */
    public void registerExtraCharge(UUID intentId, String chargeId, long amountCents, String source, String provider) {
        PaymentIntent in = intents.get(intentId);
        tx.run(() -> {
            Order o = orders.get(in.orderId());
            Map<String, Object> data = paymentData(in, chargeId, source, true);
            data.put("amountCents", amountCents);
            events.publish("PaymentConfirmed", o.id(), o.sagaMode(), data);
        });
        requestRefund(intentId, chargeId, amountCents, "COBRANÇA_DUPLICADA", provider);
    }

    private static Map<String, Object> paymentData(PaymentIntent in, String chargeId, String source, boolean extra) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("intentId", in.id().toString());
        m.put("chargeId", chargeId);
        m.put("customerId", in.customerId());
        m.put("amountCents", in.amountCents());
        m.put("currency", in.currency());
        m.put("source", source);
        m.put("extraCharge", extra);
        return m;
    }

    /** Recusa financeira definitiva (ou saldo insuficiente). */
    public boolean failCharge(UUID intentId, String reason, String source) {
        Applied r = tx.call(() -> {
            PaymentIntent in = intents.lock(intentId);
            if (!PaymentStatus.OPEN.contains(in.status())) return new Applied(false, in.orderId(), null, false);
            intents.setStatus(intentId, PaymentStatus.FAILED, reason);
            wallet.releaseHold(intentId);
            Order o = orders.get(in.orderId());
            events.publish("PaymentFailed", o.id(), o.sagaMode(), Map.of(
                    "intentId", intentId.toString(), "customerId", in.customerId(), "amountCents", in.amountCents(), "reason", reason));
            return new Applied(true, o.id(), null, false);
        });
        if (r.applied()) {
            timeline.event("PAYMENT_FAILED", "payments").flow("payments>postgres>outbox").order(r.orderId()).warn()
                    .title("Pagamento falhou: " + reason).detail("Bloqueio da carteira liberado · evento PaymentFailed gravado").emit();
            signals.publishEvent(new PaymentSignals.Failed(r.orderId(), intentId, reason, source));
        }
        return r.applied();
    }

    /** Pedido cancelado antes de qualquer cobrança: libera o bloqueio e fecha o intent. */
    public void cancelOpenIntent(UUID orderId) {
        intents.findByOrder(orderId).ifPresent(in -> {
            wallet.releaseHold(in.id());
            jdbc.update("update payment_intents set status = 'CANCELLED', updated_at = now() where id = ? and status = 'REQUIRES_PAYMENT'", in.id());
        });
    }

    // =====================================================================================
    // Estorno
    // =====================================================================================

    public Refund requestRefund(UUID intentId, String chargeId, long amountCents, String reason) {
        return requestRefund(intentId, chargeId, amountCents, reason, null);
    }

    /** O estorno vai ao PSP que fez a cobrança: o da tentativa que a criou, senão o do intent. */
    private String providerOf(PaymentIntent in, String chargeId) {
        List<String> p = jdbc.queryForList("select psp_provider from payment_attempts where psp_charge_id = ? and psp_provider is not null limit 1",
                String.class, chargeId);
        if (!p.isEmpty()) return p.get(0);
        return in.pspProvider() != null ? in.pspProvider() : "payflow";
    }

    public Refund requestRefund(UUID intentId, String chargeId, long amountCents, String reason, String providerOrNull) {
        boolean idem = settings.bool(S.IDEMPOTENCY);
        Refund refund = tx.call(() -> {
            PaymentIntent in = intents.lock(intentId);
            Optional<Refund> existing = refundByCharge(chargeId);
            if (existing.isPresent()) return existing.get();   // um estorno por cobrança (UNIQUE charge_id)
            UUID id = UUID.randomUUID();
            String key = idem ? "rf_" + chargeId : "rf_" + UUID.randomUUID();
            String provider = providerOrNull != null ? providerOrNull : providerOf(in, chargeId);
            jdbc.update("""
                    insert into refunds(id, intent_id, order_id, charge_id, amount_cents, currency, status, reason, psp_idempotency_key, psp_provider)
                    values (?,?,?,?,?,?, 'PENDING', ?, ?, ?)
                    """, id, intentId, in.orderId(), chargeId, amountCents, in.currency(), reason, key, provider);
            if (chargeId.equals(in.pspChargeId())) {
                jdbc.update("update payment_intents set status = 'REFUND_PENDING', updated_at = now() where id = ? and status = 'SUCCEEDED'", intentId);
                orders.transition(in.orderId(), Set.of(OrderStatus.CONFIRMED), OrderStatus.REFUND_PENDING, null);
            }
            Order o = orders.get(in.orderId());
            events.publish("RefundRequested", o.id(), o.sagaMode(), Map.of(
                    "refundId", id.toString(), "intentId", intentId.toString(), "chargeId", chargeId,
                    "amountCents", amountCents, "reason", reason));
            timeline.event("REFUND_REQUESTED", "payments").flow("payments>acl>psp").order(o.id()).warn()
                    .title("Estorno solicitado: " + Money.format(amountCents))
                    .detail(reason + " · cobrança " + chargeId + " · Idempotency-Key " + key).emit();
            return refundById(id).orElseThrow();
        });
        executeRefund(refund);
        return refundById(refund.id()).orElseThrow();
    }

    /** Envia (ou reenvia) o estorno ao PSP. Sempre com a mesma chave: o PSP não estorna duas vezes. */
    public void executeRefund(Refund r) {
        if ("SUCCEEDED".equals(r.status())) return;
        tx.run(() -> jdbc.update("update refunds set attempts = attempts + 1, updated_at = now() where id = ?", r.id()));
        try {
            GatewayRefund pr = gateway.refund(r.pspProvider() != null ? r.pspProvider() : "payflow", r.pspIdempotencyKey(),
                    r.chargeId(), r.amountCents(), r.currency());
            confirmRefund(r.id(), pr.id(), pr.replayed() ? "PSP (resposta reaproveitada pela chave)" : "resposta do PSP");
        } catch (PspExceptions.Timeout e) {
            tx.run(() -> jdbc.update("update refunds set last_error = 'TIMEOUT', updated_at = now() where id = ?", r.id()));
            timeline.event("TIMEOUT", "psp").flow("payments>acl>psp").order(r.orderId()).error()
                    .title("Estorno sofreu timeout")
                    .detail("O PSP pode ter estornado. O estorno fica PENDING; a reconciliação reenviará com a MESMA chave ("
                            + r.pspIdempotencyKey() + ").").emit();
        } catch (PspExceptions.Unavailable | PspExceptions.Rejected e) {
            tx.run(() -> jdbc.update("update refunds set last_error = ?, updated_at = now() where id = ?", e.getMessage(), r.id()));
            timeline.event("PSP_UNAVAILABLE", "psp").flow("payments>acl>psp").order(r.orderId()).warn()
                    .title("Estorno não enviado: " + e.getMessage()).detail("Fica PENDING para nova tentativa.").emit();
        }
    }

    public boolean confirmRefund(UUID refundId, String pspRefundId, String source) {
        boolean idem = settings.bool(S.IDEMPOTENCY);
        Applied r = tx.call(() -> {
            Refund ref = idem
                    ? jdbc.query("select * from refunds where id = ? for update", REFUND_MAPPER, refundId).stream().findFirst().orElseThrow()
                    : refundById(refundId).orElseThrow();
            if ("SUCCEEDED".equals(ref.status())) return new Applied(false, ref.orderId(), "ALREADY", false);
            if (!idem) sleep(150);
            jdbc.update("update refunds set status = 'SUCCEEDED', psp_refund_id = ?, last_error = null, updated_at = now() where id = ?",
                    pspRefundId, refundId);
            PaymentIntent in = intents.get(ref.intentId());
            boolean main = ref.chargeId().equals(in.pspChargeId());
            if (main) {
                jdbc.update("update payment_intents set status = 'REFUNDED', updated_at = now() where id = ? and status in ('SUCCEEDED', 'REFUND_PENDING')",
                        in.id());
            }
            Order o = orders.get(ref.orderId());
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("refundId", refundId.toString());
            data.put("pspRefundId", pspRefundId);
            data.put("chargeId", ref.chargeId());
            data.put("intentId", in.id().toString());
            data.put("customerId", in.customerId());
            data.put("amountCents", ref.amountCents());
            data.put("currency", ref.currency());
            data.put("mainCharge", main);
            events.publish("RefundConfirmed", o.id(), o.sagaMode(), data);
            return new Applied(true, o.id(), null, main);
        });
        if (r.applied()) {
            metrics.refund();
            timeline.event("REFUND_CONFIRMED", "payments").flow("psp>acl>payments>outbox").order(r.orderId()).success()
                    .title("Estorno confirmado (" + source + ")")
                    .detail("Estorno " + pspRefundId + " · evento RefundConfirmed gravado · o ledger fará o lançamento compensatório").emit();
            signals.publishEvent(new PaymentSignals.Refunded(r.orderId(), null, r.mainCharge()));
        }
        return r.applied();
    }

    public boolean confirmRefundByCharge(String chargeId, String pspRefundId, String source) {
        return refundByCharge(chargeId).map(r -> confirmRefund(r.id(), pspRefundId, source)).orElse(false);
    }

    public Optional<Refund> refundByCharge(String chargeId) {
        return jdbc.query("select * from refunds where charge_id = ?", REFUND_MAPPER, chargeId).stream().findFirst();
    }

    public Optional<Refund> refundById(UUID id) {
        return jdbc.query("select * from refunds where id = ?", REFUND_MAPPER, id).stream().findFirst();
    }

    public List<Refund> pendingRefunds(int olderThanSeconds) {
        return jdbc.query("select * from refunds where status = 'PENDING' and updated_at < now() - (? * interval '1 second') order by created_at",
                REFUND_MAPPER, olderThanSeconds);
    }

    /** Estorno de um pedido confirmado (botão "Estornar" na loja). */
    public Refund refundOrder(UUID orderId, String reason) {
        PaymentIntent in = intents.findByOrder(orderId).orElseThrow(() -> new NotFoundException("Pedido sem pagamento"));
        if (in.pspChargeId() == null || !PaymentStatus.PAID.contains(in.status())) {
            throw new IllegalStateException("Pagamento do pedido não está confirmado (" + in.status() + ")");
        }
        return requestRefund(in.id(), in.pspChargeId(), in.amountCents(), reason);
    }

    public Map<String, Object> paymentView(UUID orderId) {
        Optional<PaymentIntent> in = intents.findByOrder(orderId);
        if (in.isEmpty()) return null;
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("intentId", in.get().id());
        m.put("status", in.get().status());
        m.put("provider", in.get().pspProvider());
        m.put("chargeId", in.get().pspChargeId());
        m.put("pspIdempotencyKey", in.get().pspIdempotencyKey());
        m.put("lastError", in.get().lastError());
        m.put("attempts", jdbc.queryForList("""
                select id, attempt_no, psp_idempotency_key, status, psp_charge_id, error, duration_ms, source, created_at
                from payment_attempts where intent_id = ? order by attempt_no
                """, in.get().id()));
        m.put("refunds", jdbc.queryForList("select id, charge_id, amount_cents, status, psp_refund_id, attempts, last_error from refunds where intent_id = ?",
                in.get().id()));
        return m;
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
