import type { ReactNode } from 'react'

export const money = (cents: number | null | undefined) =>
  cents == null ? '—' : (cents / 100).toLocaleString('pt-BR', { style: 'currency', currency: 'BRL' })

export const time = (iso?: string) => {
  if (!iso) return ''
  const d = new Date(iso)
  return d.toLocaleTimeString('pt-BR', { hour12: false }) + '.' + String(d.getMilliseconds()).padStart(3, '0')
}

export const short = (id?: string | null, n = 8) => (id ? String(id).replace(/^(pi_|rf_)/, '$1').slice(0, n) : '—')

export function cx(...c: (string | false | null | undefined)[]) {
  return c.filter(Boolean).join(' ')
}

const STATUS_COLORS: Record<string, string> = {
  CONFIRMED: 'bg-emerald-500/20 text-emerald-300 ring-emerald-400/40',
  SUCCEEDED: 'bg-emerald-500/20 text-emerald-300 ring-emerald-400/40',
  APPROVED: 'bg-emerald-500/20 text-emerald-300 ring-emerald-400/40',
  COMPLETED: 'bg-emerald-500/20 text-emerald-300 ring-emerald-400/40',
  PUBLISHED: 'bg-emerald-500/20 text-emerald-300 ring-emerald-400/40',
  DONE: 'bg-emerald-500/20 text-emerald-300 ring-emerald-400/40',
  APPLIED: 'bg-emerald-500/20 text-emerald-300 ring-emerald-400/40',
  OK: 'bg-emerald-500/20 text-emerald-300 ring-emerald-400/40',
  RUNNING: 'bg-cyan-500/20 text-cyan-200 ring-cyan-400/40',
  RESERVED: 'bg-cyan-500/20 text-cyan-200 ring-cyan-400/40',
  CREATED: 'bg-cyan-500/20 text-cyan-200 ring-cyan-400/40',
  STARTED: 'bg-cyan-500/20 text-cyan-200 ring-cyan-400/40',
  PROCESSING: 'bg-cyan-500/20 text-cyan-200 ring-cyan-400/40',
  PAYMENT_PENDING: 'bg-amber-500/20 text-amber-200 ring-amber-400/40',
  UNKNOWN: 'bg-amber-500/20 text-amber-200 ring-amber-400/40',
  PENDING: 'bg-amber-500/20 text-amber-200 ring-amber-400/40',
  WAITING: 'bg-amber-500/20 text-amber-200 ring-amber-400/40',
  WAITING_PAYMENT: 'bg-amber-500/20 text-amber-200 ring-amber-400/40',
  REFUND_PENDING: 'bg-amber-500/20 text-amber-200 ring-amber-400/40',
  REFUNDING: 'bg-amber-500/20 text-amber-200 ring-amber-400/40',
  REQUIRES_PAYMENT: 'bg-amber-500/20 text-amber-200 ring-amber-400/40',
  COMPENSATING: 'bg-amber-500/20 text-amber-200 ring-amber-400/40',
  DUPLICATE: 'bg-amber-500/20 text-amber-200 ring-amber-400/40',
  SKIPPED: 'bg-slate-500/20 text-slate-300 ring-slate-400/30',
  CANCELLED: 'bg-rose-500/20 text-rose-300 ring-rose-400/40',
  FAILED: 'bg-rose-500/20 text-rose-300 ring-rose-400/40',
  DECLINED: 'bg-rose-500/20 text-rose-300 ring-rose-400/40',
  EXPIRED: 'bg-rose-500/20 text-rose-300 ring-rose-400/40',
  RELEASED: 'bg-slate-500/20 text-slate-300 ring-slate-400/30',
  COMPENSATED: 'bg-violet-500/20 text-violet-200 ring-violet-400/40',
  REPROCESSED: 'bg-emerald-500/20 text-emerald-300 ring-emerald-400/40',
  Stable: 'bg-emerald-500/20 text-emerald-300 ring-emerald-400/40',
  DELIVERED: 'bg-emerald-500/20 text-emerald-300 ring-emerald-400/40',
  RECEIVED: 'bg-emerald-500/20 text-emerald-300 ring-emerald-400/40',
  PAUSED: 'bg-amber-500/20 text-amber-200 ring-amber-400/40',
  DROPPED: 'bg-rose-500/20 text-rose-300 ring-rose-400/40',
  KILL_SWITCH: 'bg-rose-500/20 text-rose-300 ring-rose-400/40',
  REJECTED: 'bg-rose-500/20 text-rose-300 ring-rose-400/40',
  REFUNDED: 'bg-violet-500/20 text-violet-200 ring-violet-400/40',
  CAPTURED: 'bg-violet-500/20 text-violet-200 ring-violet-400/40',
}

export function Status({ value, className }: { value?: string | null; className?: string }) {
  if (!value) return <span className="text-slate-500">—</span>
  return (
    <span className={cx('inline-flex items-center rounded-md px-2 py-0.5 text-xs font-semibold ring-1 whitespace-nowrap',
      STATUS_COLORS[value] ?? 'bg-slate-500/20 text-slate-200 ring-slate-400/30', className)}>
      {value}
    </span>
  )
}

export function Card({ title, subtitle, right, children, className }: {
  title?: ReactNode; subtitle?: ReactNode; right?: ReactNode; children: ReactNode; className?: string
}) {
  return (
    <section className={cx('rounded-2xl border border-navy-700/80 bg-navy-900/80 shadow-xl shadow-black/20 backdrop-blur', className)}>
      {(title || right) && (
        <header className="flex items-start justify-between gap-3 border-b border-navy-700/70 px-4 py-3">
          <div>
            <h2 className="text-[15px] font-bold tracking-wide text-white">{title}</h2>
            {subtitle && <p className="mt-0.5 text-xs text-slate-400">{subtitle}</p>}
          </div>
          {right}
        </header>
      )}
      <div className="p-4">{children}</div>
    </section>
  )
}

export function Button({ children, onClick, variant = 'primary', disabled, small, title, className }: {
  children: ReactNode; onClick?: () => void; variant?: 'primary' | 'secondary' | 'danger' | 'ghost' | 'warn'
  disabled?: boolean; small?: boolean; title?: string; className?: string
}) {
  const v = {
    primary: 'bg-brand-green text-navy-950 hover:brightness-110 shadow shadow-emerald-500/20',
    secondary: 'bg-navy-700 text-white hover:bg-navy-600 ring-1 ring-navy-600',
    danger: 'bg-rose-500 text-white hover:bg-rose-400',
    warn: 'bg-amber-400 text-navy-950 hover:bg-amber-300',
    ghost: 'bg-transparent text-brand-cyan hover:bg-navy-800 ring-1 ring-navy-700',
  }[variant]
  return (
    <button title={title} disabled={disabled} onClick={onClick}
      className={cx('inline-flex items-center justify-center gap-1.5 rounded-lg font-semibold transition disabled:cursor-not-allowed disabled:opacity-40',
        small ? 'px-2.5 py-1 text-xs' : 'px-3.5 py-2 text-sm', v, className)}>
      {children}
    </button>
  )
}

export function Toggle({ checked, onChange, label, hint, danger }: {
  checked: boolean; onChange: (v: boolean) => void; label: ReactNode; hint?: string; danger?: boolean
}) {
  return (
    <label className="flex cursor-pointer items-center justify-between gap-3 py-1" title={hint}>
      <span className="text-sm text-slate-200">{label}</span>
      <button type="button" onClick={() => onChange(!checked)}
        className={cx('relative h-6 w-11 shrink-0 rounded-full transition',
          checked ? (danger ? 'bg-rose-500' : 'bg-brand-green') : 'bg-navy-700 ring-1 ring-navy-600')}>
        <span className={cx('absolute top-0.5 h-5 w-5 rounded-full bg-white shadow transition-all', checked ? 'left-5.5' : 'left-0.5')} />
      </button>
    </label>
  )
}

export function Select({ value, onChange, options, label }: {
  value: string; onChange: (v: string) => void; options: { value: string; label: string }[]; label?: ReactNode
}) {
  return (
    <label className="flex items-center justify-between gap-3 py-1">
      {label && <span className="text-sm text-slate-200">{label}</span>}
      <select value={value} onChange={e => onChange(e.target.value)}
        className="rounded-lg border border-navy-600 bg-navy-800 px-2 py-1 text-sm text-white outline-none focus:border-brand-cyan">
        {options.map(o => <option key={o.value} value={o.value}>{o.label}</option>)}
      </select>
    </label>
  )
}

export function Mono({ children, className }: { children: ReactNode; className?: string }) {
  return <span className={cx('font-mono text-[12px] text-cyan-200/90', className)}>{children}</span>
}

export function Table({ columns, rows, empty = 'Nenhum registro', rowClass }: {
  columns: { key: string; label: string; render?: (r: any) => ReactNode; className?: string }[]
  rows: any[]; empty?: string; rowClass?: (r: any) => string | undefined
}) {
  return (
    <div className="overflow-auto rounded-lg border border-navy-700">
      <table className="w-full text-left text-[13px]">
        <thead className="sticky top-0 bg-navy-800 text-xs uppercase tracking-wider text-slate-400">
          <tr>{columns.map(c => <th key={c.key} className="px-3 py-2 font-semibold whitespace-nowrap">{c.label}</th>)}</tr>
        </thead>
        <tbody>
          {rows.length === 0 && <tr><td colSpan={columns.length} className="px-3 py-4 text-center text-slate-500">{empty}</td></tr>}
          {rows.map((r, i) => (
            <tr key={i} className={cx('border-t border-navy-800 hover:bg-navy-800/50', rowClass?.(r))}>
              {columns.map(c => (
                <td key={c.key} className={cx('px-3 py-1.5 align-top', c.className)}>
                  {c.render ? c.render(r) : fmtCell(r[c.key])}
                </td>
              ))}
            </tr>
          ))}
        </tbody>
      </table>
    </div>
  )
}

export function fmtCell(v: any): ReactNode {
  if (v === null || v === undefined) return <span className="text-slate-600">null</span>
  if (typeof v === 'boolean') return <span className={v ? 'text-emerald-300' : 'text-slate-400'}>{String(v)}</span>
  if (typeof v === 'object') return <Mono className="break-all">{JSON.stringify(v).slice(0, 160)}</Mono>
  const s = String(v)
  if (/^\d{4}-\d{2}-\d{2}T/.test(s)) return <Mono>{time(s)}</Mono>
  if (/^[0-9a-f]{8}-[0-9a-f]{4}-/.test(s)) return <span className="font-mono text-[12px] text-cyan-200/90" title={s}>{s.slice(0, 8)}</span>
  if (STATUS_COLORS[s]) return <Status value={s} />
  return s.length > 120 ? s.slice(0, 120) + '…' : s
}

export function Stat({ label, value, tone = 'white', hint }: { label: string; value: ReactNode; tone?: string; hint?: ReactNode }) {
  const color = { white: 'text-white', green: 'text-brand-green', cyan: 'text-brand-cyan', red: 'text-rose-300', amber: 'text-amber-300' }[tone] ?? 'text-white'
  return (
    <div className="rounded-xl border border-navy-700 bg-navy-800/60 px-4 py-3">
      <div className="text-xs uppercase tracking-wider text-slate-400">{label}</div>
      <div className={cx('mt-1 text-2xl font-extrabold tabular-nums', color)}>{value}</div>
      {hint && <div className="mt-1 text-xs text-slate-400">{hint}</div>}
    </div>
  )
}
