import { useMemo, useState } from 'react'
import type { TimelineEvent } from '../api'
import { cx, short, time } from './ui'

const LEVEL: Record<string, string> = {
  info: 'border-l-cyan-400 bg-cyan-400/5',
  success: 'border-l-emerald-400 bg-emerald-400/5',
  warn: 'border-l-amber-400 bg-amber-400/8',
  error: 'border-l-rose-400 bg-rose-400/10',
}
const DOT: Record<string, string> = { info: 'bg-cyan-400', success: 'bg-emerald-400', warn: 'bg-amber-400', error: 'bg-rose-400' }

const TYPE_LABEL: Record<string, string> = {
  ORDER_CREATED: 'Pedido criado', STOCK_RESERVED: 'Estoque reservado', STOCK_REJECTED: 'Reserva recusada',
  PAYMENT_REQUESTED: 'Pagamento solicitado', TIMEOUT: 'Timeout', RETRY: 'Retry', WEBHOOK_RECEIVED: 'Webhook recebido',
  WEBHOOK_DUPLICATE: 'Webhook duplicado', WEBHOOK_REJECTED: 'Webhook rejeitado', WEBHOOK_OUT_OF_ORDER: 'Fora de ordem',
  EVENT_PUBLISHED: 'Evento publicado', EVENT_CONSUMED: 'Evento consumido', EVENT_DUPLICATE: 'Evento duplicado',
  SAGA_STARTED: 'Saga iniciada', COMPENSATION: 'Compensação', REFUND_REQUESTED: 'Estorno solicitado',
  REFUND_CONFIRMED: 'Estorno confirmado', RESERVATION_EXPIRED: 'Reserva expirada', RECONCILIATION: 'Reconciliação',
  LEDGER_POSTED: 'Ledger', PAYMENT_CONFIRMED: 'Pagamento confirmado', PAYMENT_FAILED: 'Pagamento falhou',
  ORDER_CONFIRMED: 'Pedido confirmado', ORDER_CANCELLED: 'Pedido cancelado', PSP_RESPONSE: 'Resposta do PSP',
  IDEMPOTENT_REPLAY: 'Replay idempotente', PROCESS_CRASH: 'Queda simulada', OUTBOX_RETRY: 'Retry da outbox',
  SAGA_CRASH: 'Queda do orquestrador', SAGA_RECOVERED: 'Saga retomada', DUPLICATE_CHARGE: 'Cobrança duplicada',
}

export default function Timeline({ events, compact }: { events: TimelineEvent[]; compact?: boolean }) {
  const [filter, setFilter] = useState('')
  const [customer, setCustomer] = useState('')
  const filtered = useMemo(() => events.filter(e => {
    if (customer && e.customerId && e.customerId !== customer) return false
    if (!filter) return true
    const f = filter.toLowerCase()
    return [e.title, e.detail, e.type, e.orderId, e.correlationId, e.eventId, e.paymentAttemptId].some(v => v?.toLowerCase().includes(f))
  }), [events, filter, customer])

  return (
    <div className="flex h-full flex-col">
      <div className="mb-2 flex gap-2">
        <input value={filter} onChange={e => setFilter(e.target.value)} placeholder="Filtrar por orderId, correlationId, eventId, texto…"
          className="min-w-0 flex-1 rounded-lg border border-navy-600 bg-navy-800 px-3 py-1.5 text-sm outline-none focus:border-brand-cyan" />
        <select value={customer} onChange={e => setCustomer(e.target.value)} className="rounded-lg border border-navy-600 bg-navy-800 px-2 text-sm">
          <option value="">todos</option><option value="lia">Lia</option><option value="rafa">Rafa</option>
        </select>
      </div>
      <ol className="flex-1 space-y-1.5 overflow-y-auto pr-1">
        {filtered.length === 0 && <li className="py-8 text-center text-sm text-slate-500">Nenhum evento ainda. Clique em Comprar.</li>}
        {filtered.map(e => (
          <li key={e.id} className={cx('animate-slide-in rounded-lg border-l-4 px-3 py-2', LEVEL[e.level] ?? LEVEL.info)}>
            <div className="flex items-center gap-2 text-[11px] text-slate-400">
              <span className={cx('h-2 w-2 rounded-full', DOT[e.level] ?? DOT.info)} />
              <span className="font-mono">{time(e.at)}</span>
              <span className="rounded bg-navy-700 px-1.5 py-px font-semibold uppercase tracking-wide text-slate-200">{TYPE_LABEL[e.type] ?? e.type}</span>
              <span className="text-slate-500">{e.component}</span>
            </div>
            <div className="mt-0.5 text-[14px] font-semibold leading-snug text-white">{e.title}</div>
            {e.detail && !compact && <div className="mt-0.5 text-[12.5px] leading-snug text-slate-300">{e.detail}</div>}
            <div className="mt-1 flex flex-wrap gap-x-3 gap-y-0.5 font-mono text-[10.5px] text-slate-500">
              {e.correlationId && <span title="correlationId" className="cursor-pointer hover:text-cyan-300" onClick={() => setFilter(e.correlationId!)}>corr {e.correlationId}</span>}
              {e.orderId && <span title="orderId" className="cursor-pointer hover:text-cyan-300" onClick={() => setFilter(e.orderId!)}>order {short(e.orderId)}</span>}
              {e.paymentAttemptId && <span title="paymentAttemptId">attempt {short(e.paymentAttemptId)}</span>}
              {e.eventId && <span title="eventId" className="cursor-pointer hover:text-cyan-300" onClick={() => setFilter(e.eventId!)}>event {short(e.eventId, 12)}</span>}
            </div>
          </li>
        ))}
      </ol>
    </div>
  )
}
