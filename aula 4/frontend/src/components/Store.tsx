import { useEffect, useState } from 'react'
import { post, raw, uid, type OrderRow, type Overview } from '../api'
import { Button, Card, cx, money, short, Status } from './ui'
import { ProviderBadge } from './AclPanel'

const CUSTOMERS = [
  { id: 'lia', name: 'Lia', color: 'from-emerald-400 to-cyan-400' },
  { id: 'rafa', name: 'Rafa', color: 'from-cyan-400 to-blue-500' },
]

interface Feedback { kind: 'ok' | 'warn' | 'error' | 'info'; text: string; meta?: string }

export default function Store({ overview, refresh, sagaMode, setSagaMode }: {
  overview: Overview | null; refresh: () => void; sagaMode: string; setSagaMode: (m: string) => void
}) {
  const product = overview?.products.find(p => p.sku === 'HEADPHONE-001')
  const [race, setRace] = useState<any>(null)
  const [racing, setRacing] = useState(false)

  async function runRace() {
    setRacing(true)
    setRace(null)
    try {
      setRace(await post('/api/lab/race', { sagaMode }))
    } finally {
      setRacing(false)
      refresh()
    }
  }

  return (
    <div className="flex flex-col gap-3">
      <Card title="Loja TechShop" subtitle="Produto disputado pela Lia e pelo Rafa">
        <div className="flex items-center gap-4">
          <div className="grid h-20 w-20 shrink-0 place-items-center rounded-2xl bg-gradient-to-br from-navy-700 to-navy-800 text-4xl ring-1 ring-navy-600">🎧</div>
          <div className="min-w-0 flex-1">
            <div className="text-lg font-bold text-white">{product?.name ?? 'Fone Bluetooth'}</div>
            <div className="font-mono text-xs text-slate-400">SKU HEADPHONE-001 · versão {product?.version ?? 0}</div>
            <div className="mt-1 text-xl font-extrabold text-brand-green">{money(product?.price_cents ?? 10000)}</div>
          </div>
          <div className="text-center">
            <div className="text-xs uppercase tracking-wider text-slate-400">Estoque</div>
            <div className={cx('text-5xl font-black tabular-nums', (product?.available ?? 0) > 0 ? 'text-white' : 'text-rose-400')}>{product?.available ?? '—'}</div>
            <div className={cx('text-xs', (product?.active_reservations ?? 0) > 1 ? 'font-bold text-rose-300' : 'text-slate-400')}>
              {product?.active_reservations ?? 0} reserva(s) ativa(s)
            </div>
          </div>
        </div>
        <div className="mt-3 flex items-center justify-between gap-2 rounded-xl bg-navy-800/70 px-3 py-2">
          <span className="text-sm text-slate-300">Modelo da saga</span>
          <div className="flex overflow-hidden rounded-lg ring-1 ring-navy-600">
            {[['ORCHESTRATED', 'Orquestrada'], ['CHOREOGRAPHED', 'Coreografada']].map(([v, l]) => (
              <button key={v} onClick={() => setSagaMode(v)}
                className={cx('px-3 py-1 text-sm font-semibold', sagaMode === v ? 'bg-brand-cyan text-navy-950' : 'bg-navy-800 text-slate-300 hover:bg-navy-700')}>
                {l}
              </button>
            ))}
          </div>
        </div>
        <div className="mt-3 flex gap-2">
          <Button onClick={runRace} disabled={racing} variant="warn" className="flex-1">
            {racing ? 'Disputando…' : '⚡ Compras simultâneas (Lia × Rafa)'}
          </Button>
          <Button variant="secondary" onClick={async () => { await post('/api/lab/reservations/expire'); refresh() }} title="Antecipa o vencimento de todas as reservas ativas">
            ⏳ Expirar reserva
          </Button>
        </div>
        {race && (
          <div className="mt-3 rounded-xl border border-navy-700 bg-navy-950/60 p-3 text-sm">
            <div className="flex justify-between">
              <span className="text-slate-400">Estratégia <b className="text-white">{race.strategy}</b></span>
              <span className={cx('font-bold', race.activeReservations > 1 ? 'text-rose-300' : 'text-emerald-300')}>
                {race.activeReservations > 1 ? `OVERSELLING: ${race.activeReservations} reservas para 1 unidade` : `${race.activeReservations} reserva válida`}
              </span>
            </div>
            <div className="mt-2 grid grid-cols-2 gap-2">
              {race.results.map((r: any) => (
                <div key={r.orderId} className="rounded-lg bg-navy-800 px-2 py-1.5">
                  <div className="flex items-center justify-between"><b className="capitalize">{r.customerId}</b><Status value={r.status} /></div>
                  <div className="mt-0.5 text-xs text-slate-400">{r.cancelReason ?? `linhas afetadas: ${r.reservation?.rows_affected ?? 0}`}</div>
                </div>
              ))}
            </div>
          </div>
        )}
      </Card>
      {CUSTOMERS.map(c => (
        <CustomerCard key={c.id} customer={c} overview={overview} refresh={refresh} sagaMode={sagaMode} />
      ))}
    </div>
  )
}

function CustomerCard({ customer, overview, refresh, sagaMode }: {
  customer: { id: string; name: string; color: string }; overview: Overview | null; refresh: () => void; sagaMode: string
}) {
  const wallet = overview?.wallets.find(w => w.customer_id === customer.id)
  const order: OrderRow | undefined = overview?.orders.find(o => o.customer_id === customer.id && o.sku === 'HEADPHONE-001')
  const [busy, setBusy] = useState<string | null>(null)
  const [fb, setFb] = useState<Feedback | null>(null)
  const [, tick] = useState(0)
  useEffect(() => { const t = setInterval(() => tick(x => x + 1), 1000); return () => clearInterval(t) }, [])

  async function call(label: string, path: string, body: unknown, key: string) {
    setBusy(label)
    setFb({ kind: 'info', text: `${label}…`, meta: `Idempotency-Key: ${key}` })
    const t0 = performance.now()
    try {
      const r = await raw(path, { method: 'POST', body: JSON.stringify(body ?? {}), headers: { 'Idempotency-Key': key } })
      const ms = Math.round(performance.now() - t0)
      const replay = r.headers.get('Idempotent-Replayed') === 'true'
      const b: any = r.body
      if (r.status >= 400) {
        setFb({ kind: 'error', text: `HTTP ${r.status} · ${b?.error ?? ''} ${b?.message ?? ''}`, meta: `${ms} ms · chave ${key}` })
      } else {
        const pay = b?.payment?.status
        const kind = b?.status === 'CONFIRMED' ? 'ok' : b?.status === 'CANCELLED' ? 'error' : pay === 'UNKNOWN' ? 'warn' : 'info'
        const text = pay === 'UNKNOWN'
          ? '⏱ Tempo esgotado: não sabemos se a cobrança aconteceu. Pague novamente com segurança.'
          : b?.message ?? `Pedido ${b?.status}`
        setFb({ kind, text, meta: `HTTP ${r.status} · ${ms} ms${replay ? ' · resposta reaproveitada (Idempotent-Replayed)' : ''} · chave ${key}` })
      }
    } catch (e: any) {
      setFb({ kind: 'error', text: e.message })
    } finally {
      setBusy(null)
      refresh()
    }
  }

  const expiresIn = order?.reservation_status === 'RESERVED' && order.reservation_expires_at
    ? Math.max(0, Math.round((new Date(order.reservation_expires_at).getTime() - Date.now()) / 1000)) : null
  const canRetry = order && ['PAYMENT_PENDING', 'RESERVED', 'CREATED'].includes(order.status)
  const canRefund = order && order.status === 'CONFIRMED'
  const fbColor = { ok: 'border-emerald-400/50 text-emerald-200', warn: 'border-amber-400/60 text-amber-200', error: 'border-rose-400/60 text-rose-200', info: 'border-cyan-400/40 text-cyan-100' }

  return (
    <Card>
      <div className="flex items-center gap-3">
        <div className={cx('grid h-12 w-12 place-items-center rounded-full bg-gradient-to-br text-lg font-black text-navy-950', customer.color)}>{customer.name[0]}</div>
        <div className="flex-1">
          <div className="text-lg font-bold text-white">{customer.name}</div>
          <div className="text-xs text-slate-400">Carteira TechShop Pay</div>
        </div>
        <div className="text-right">
          <div className="text-2xl font-extrabold tabular-nums text-white">{money(wallet?.balance_cents)}</div>
          <div className="text-xs text-slate-400">
            bloqueado <b className={wallet?.held_cents ? 'text-amber-300' : ''}>{money(wallet?.held_cents)}</b> · disponível <b className="text-brand-green">{money(wallet?.available_cents)}</b>
          </div>
        </div>
      </div>
      {order && (
        <div className="mt-3 rounded-xl bg-navy-800/70 px-3 py-2 text-sm">
          <div className="flex flex-wrap items-center gap-2">
            <span className="text-slate-400">Pedido</span><span className="font-mono text-xs text-cyan-200">{short(order.id)}</span>
            <Status value={order.status} />
            <span className="text-slate-400">pagamento</span><Status value={order.payment_status ?? 'sem pagamento'} />
            {order.psp_provider && <ProviderBadge provider={order.psp_provider} />}
            {order.attempts > 0 && <span className="text-xs text-slate-400">{order.attempts} tentativa(s)</span>}
          </div>
          <div className="mt-1 flex flex-wrap gap-x-3 text-xs text-slate-400">
            <span>saga {order.saga_mode === 'ORCHESTRATED' ? 'orquestrada' : 'coreografada'}: <b className="text-slate-200">{order.saga_status}</b></span>
            <span>checkout {order.checkout_version}</span>
            {order.cancel_reason && <span className="text-rose-300">{order.cancel_reason}</span>}
            {expiresIn !== null && <span className={cx(expiresIn < 15 && 'font-bold text-amber-300')}>reserva expira em {expiresIn}s</span>}
          </div>
        </div>
      )}
      <div className="mt-3 grid grid-cols-3 gap-2">
        <Button disabled={!!busy} onClick={() => call('Comprando', '/api/checkout', { customerId: customer.id, sku: 'HEADPHONE-001', sagaMode }, `buy-${customer.id}-${uid()}`)}>
          🛒 Comprar
        </Button>
        <Button variant="secondary" disabled={!!busy || !canRetry}
          onClick={() => call('Pagando novamente', `/api/orders/${order!.id}/pay`, {}, `pay-${order!.id.slice(0, 8)}`)}
          title="Retry do pagamento do mesmo pedido (mesma Idempotency-Key)">
          🔁 Pagar novamente
        </Button>
        <Button variant="ghost" disabled={!!busy || !canRefund}
          onClick={() => call('Estornando', `/api/orders/${order!.id}/refund`, {}, `refund-${order!.id.slice(0, 8)}`)}>
          ↩ Estornar
        </Button>
      </div>
      {fb && (
        <div className={cx('mt-3 rounded-lg border bg-navy-950/60 px-3 py-2 text-sm', fbColor[fb.kind])}>
          <div className="font-semibold">{fb.text}</div>
          {fb.meta && <div className="mt-0.5 font-mono text-[11px] text-slate-400">{fb.meta}</div>}
        </div>
      )}
    </Card>
  )
}
