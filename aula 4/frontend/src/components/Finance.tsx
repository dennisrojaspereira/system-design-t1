import { post } from '../api'
import { usePoll } from '../hooks'
import { Button, Card, Mono, Stat, Status, Table, cx, money, short, time } from './ui'
import { ProviderBadge } from './AclPanel'

export default function Finance() {
  const { data: d, refresh } = usePoll<any>('/api/finance/summary', 2000)
  if (!d) return <div className="p-8 text-slate-400">Carregando painel financeiro…</div>
  const w = (id: string) => d.wallets.find((x: any) => x.customer_id === id)
  const merchant = d.accounts.find((a: any) => a.code === 'merchant:techshop')
  const totals = d.ledger.byCurrency?.[0] ?? { debits: 0, credits: 0 }
  const approved = d.pspCharges.filter((c: any) => c.status === 'APPROVED')
  const byRef: Record<string, number> = {}
  approved.forEach((c: any) => { byRef[c.reference] = (byRef[c.reference] ?? 0) + 1 })
  const duplicated = Object.values(byRef).filter(n => n > 1).length
  const pspTotal = approved.reduce((s: number, c: any) => s + c.amountCents, 0)
  const pspRefunded = approved.reduce((s: number, c: any) => s + c.refundedCents, 0)
  const pend = d.pending

  return (
    <div className="grid grid-cols-12 gap-4">
      <div className="col-span-12 grid grid-cols-2 gap-3 md:grid-cols-4 xl:grid-cols-8">
        <Stat label="Saldo da Lia" value={money(w('lia')?.balance_cents)} tone="green" hint={`bloqueado ${money(w('lia')?.held_cents)}`} />
        <Stat label="Saldo do Rafa" value={money(w('rafa')?.balance_cents)} tone="green" hint={`bloqueado ${money(w('rafa')?.held_cents)}`} />
        <Stat label="Saldo do lojista" value={money(merchant?.balance_cents)} tone="cyan" hint="merchant:techshop" />
        <Stat label="Cobrado no PSP" value={money(pspTotal)} hint={`${approved.length} cobrança(s) aprovada(s)`} />
        <Stat label="Estornado no PSP" value={money(pspRefunded)} hint={`${d.pspRefunds.length} estorno(s)`} />
        <Stat label="Débitos / Créditos" value={<span className="text-lg">{money(totals.debits)} / {money(totals.credits)}</span>}
          tone={d.ledger.balanced ? 'green' : 'red'} hint={d.ledger.balanced ? '✔ ledger balanceado (BRL)' : '✖ DESBALANCEADO'} />
        <Stat label="Divergências" value={d.divergences.length} tone={d.divergences.length ? 'red' : 'green'} hint="PSP × ledger por referência" />
        <Stat label="Cobranças duplicadas" value={duplicated} tone={duplicated ? 'red' : 'green'} hint="pedidos com 2+ cobranças" />
      </div>

      {!d.pspAvailable && <div className="col-span-12 rounded-xl border border-rose-400/50 bg-rose-500/10 p-3 text-rose-200">fake-psp indisponível: {d.pspError}</div>}

      {d.divergences.length > 0 && (
        <Card className="col-span-12 border-rose-400/50" title="⚠ Divergências financeiras" subtitle="O que o PSP fez ≠ o que o ledger registrou">
          <Table rows={d.divergences} columns={[
            { key: 'customerId', label: 'Cliente' },
            { key: 'orderId', label: 'Pedido', render: r => <Mono>{short(r.orderId)}</Mono> },
            { key: 'intentStatus', label: 'Intent', render: r => <Status value={r.intentStatus} /> },
            { key: 'pspNetCents', label: 'PSP (líquido)', render: r => money(r.pspNetCents) },
            { key: 'ledgerNetCents', label: 'Ledger (líquido)', render: r => money(r.ledgerNetCents) },
            { key: 'differenceCents', label: 'Diferença', render: r => <b className="text-rose-300">{money(r.differenceCents)}</b> },
            { key: 'pspCharges', label: 'Cobranças', render: r => <Mono>{r.pspCharges}</Mono> },
            { key: 'explanation', label: 'Leitura' },
          ]} />
        </Card>
      )}

      <Card className="col-span-12 xl:col-span-6" title="Cobranças realizadas nos PSPs" subtitle="PayFlow + NovaPay, já traduzidas pela ACL (fonte: banco próprio do fake-psp)">
        <Table rows={[...d.pspCharges].reverse()} rowClass={r => byRef[r.reference] > 1 ? 'bg-rose-500/10' : undefined} columns={[
          { key: 'createdAt', label: 'Hora', render: r => <Mono>{r.createdAt?.slice(11, 19)}</Mono> },
          { key: 'provider', label: 'PSP', render: r => <ProviderBadge provider={r.provider} /> },
          { key: 'id', label: 'Cobrança', render: r => <Mono>{r.id}</Mono> },
          { key: 'customer', label: 'Cliente' },
          { key: 'amountCents', label: 'Valor', render: r => money(r.amountCents) },
          { key: 'status', label: 'Status', render: r => <Status value={r.status} /> },
          { key: 'refundedCents', label: 'Estornado', render: r => r.refundedCents ? money(r.refundedCents) : '—' },
          { key: 'idempotencyKey', label: 'Idempotency-Key', render: r => <Mono>{short(r.idempotencyKey, 14)}</Mono> },
          { key: 'reference', label: 'Ref. (intent)', render: r => <Mono className={byRef[r.reference] > 1 ? 'text-rose-300' : ''}>{short(r.reference)}</Mono> },
        ]} />
      </Card>

      <Card className="col-span-12 xl:col-span-6" title="Movimentos pendentes" subtitle="Dinheiro em trânsito: ainda não sabemos o resultado final"
        right={<Button small onClick={async () => { await post('/api/finance/reconcile'); refresh() }}>⚖ Rodar reconciliação</Button>}>
        <div className="grid grid-cols-4 gap-2">
          <Stat label="Pagamentos desconhecidos" value={pend.unknownPayments.length} tone={pend.unknownPayments.length ? 'amber' : 'green'} />
          <Stat label="Estornos pendentes" value={pend.pendingRefunds.length} tone={pend.pendingRefunds.length ? 'amber' : 'green'} />
          <Stat label="Bloqueios ativos" value={pend.activeHolds.length} tone={pend.activeHolds.length ? 'amber' : 'green'} />
          <Stat label="Outbox pendente" value={pend.outboxPending} tone={pend.outboxPending ? 'amber' : 'green'} />
        </div>
        <div className="mt-3 space-y-1 text-sm">
          {pend.unknownPayments.map((p: any) => (
            <div key={p.id} className="flex justify-between rounded bg-amber-500/10 px-2 py-1">
              <span>{p.customer_id} · {money(p.amount_cents)} · intent <Mono>{short(p.id)}</Mono> <Status value={p.status} /></span>
              <span className="text-amber-200">há {p.age_seconds}s</span>
            </div>
          ))}
          {pend.pendingRefunds.map((r: any) => (
            <div key={r.id} className="flex justify-between rounded bg-amber-500/10 px-2 py-1">
              <span>estorno {money(r.amount_cents)} · cobrança <Mono>{r.charge_id}</Mono></span>
              <span className="text-amber-200">{r.attempts} tentativa(s) · {r.last_error ?? ''}</span>
            </div>
          ))}
        </div>
        <div className="mt-3">
          <div className="mb-1 text-xs font-bold uppercase tracking-wider text-brand-cyan">Reconciliação</div>
          <Table rows={d.reconciliationFindings} empty="Nenhum achado ainda" columns={[
            { key: 'created_at', label: 'Hora', render: r => <Mono>{time(r.created_at)}</Mono> },
            { key: 'type', label: 'Achado', render: r => <b className={r.type === 'DUPLICATE_CHARGE' ? 'text-rose-300' : 'text-amber-200'}>{r.type}</b> },
            { key: 'action', label: 'Ação' },
            { key: 'amount_cents', label: 'Valor', render: r => money(r.amount_cents) },
            { key: 'detail', label: 'Detalhe' },
          ]} />
        </div>
      </Card>

      <Card className="col-span-12 xl:col-span-7" title="Ledger — histórico imutável" subtitle="Partidas dobradas: cada transação tem débitos = créditos. Estorno = lançamento compensatório.">
        <div className="max-h-[460px] space-y-2 overflow-y-auto pr-1">
          {d.transactions.map((t: any) => (
            <div key={t.id} className={cx('rounded-lg border px-3 py-2', t.type === 'REFUND' ? 'border-violet-400/40 bg-violet-500/5' : t.type === 'FUNDING' ? 'border-navy-700' : 'border-emerald-400/30 bg-emerald-500/5')}>
              <div className="flex items-center justify-between text-sm">
                <span className="font-semibold text-white">{t.description}</span>
                <span className="text-xs text-slate-400"><Status value={t.type} /> {time(t.created_at)}</span>
              </div>
              <div className="mt-1 grid grid-cols-2 gap-2 font-mono text-[12px]">
                {t.entries.map((e: any, i: number) => (
                  <div key={i} className={e.direction === 'DEBIT' ? 'text-rose-200' : 'text-emerald-200'}>
                    {e.direction === 'DEBIT' ? 'D' : 'C'} {e.account.padEnd(20)} {money(e.amount_cents)}
                  </div>
                ))}
              </div>
              <div className="mt-1 font-mono text-[10.5px] text-slate-500">idempotency_key = {t.idempotency_key}</div>
            </div>
          ))}
        </div>
      </Card>

      <Card className="col-span-12 xl:col-span-5" title="Contas e estornos">
        <Table rows={d.accounts} columns={[
          { key: 'code', label: 'Conta', render: r => <Mono>{r.code}</Mono> },
          { key: 'type', label: 'Tipo' },
          { key: 'balance_cents', label: 'Saldo', render: r => <b>{money(r.balance_cents)}</b> },
        ]} />
        {d.ledger.projectionMismatches.length > 0 && <div className="mt-2 text-rose-300">Projeção divergente dos lançamentos!</div>}
        <div className="mt-4 mb-1 text-xs font-bold uppercase tracking-wider text-brand-cyan">Estornos</div>
        <Table rows={d.refunds} empty="Nenhum estorno" columns={[
          { key: 'charge_id', label: 'Cobrança', render: r => <Mono>{r.charge_id}</Mono> },
          { key: 'amount_cents', label: 'Valor', render: r => money(r.amount_cents) },
          { key: 'status', label: 'Status', render: r => <Status value={r.status} /> },
          { key: 'attempts', label: 'Tent.' },
          { key: 'psp_idempotency_key', label: 'Chave', render: r => <Mono>{short(r.psp_idempotency_key, 18)}</Mono> },
          { key: 'reason', label: 'Motivo' },
        ]} />
      </Card>
    </div>
  )
}
