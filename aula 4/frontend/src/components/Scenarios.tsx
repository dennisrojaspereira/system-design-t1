import { useState } from 'react'
import { post } from '../api'
import { usePoll } from '../hooks'
import { Button, Card, Mono, cx } from './ui'

export default function Scenarios({ onApplied }: { onApplied: () => void }) {
  const { data } = usePoll<any[]>('/api/lab/scenarios', 60000)
  const [active, setActive] = useState<string | null>(null)
  const [busy, setBusy] = useState<string | null>(null)
  async function apply(id: string) {
    setBusy(id)
    try { await post(`/api/lab/scenarios/${id}/apply`); setActive(id); onApplied() } finally { setBusy(null) }
  }
  return (
    <div className="grid grid-cols-1 gap-3 lg:grid-cols-2 2xl:grid-cols-3">
      {data?.map(s => {
        const bug = s.id.endsWith('-bug') || s.id === 'lab06-dual'
        return (
          <Card key={s.id} className={cx(active === s.id && 'ring-2 ring-brand-cyan')}>
            <div className="flex items-start justify-between gap-2">
              <div>
                <div className="flex items-center gap-2">
                  <span className="rounded bg-navy-700 px-2 py-0.5 text-xs font-bold text-brand-cyan">{s.lab}</span>
                  {bug ? <span className="rounded bg-rose-500/20 px-2 py-0.5 text-xs font-bold text-rose-300">VULNERÁVEL</span>
                    : s.id.endsWith('-fix') ? <span className="rounded bg-emerald-500/20 px-2 py-0.5 text-xs font-bold text-emerald-300">CORRIGIDO</span> : null}
                </div>
                <div className="mt-1 text-lg font-bold text-white">{s.title}</div>
              </div>
              <Button small disabled={busy === s.id} onClick={() => apply(s.id)}>{busy === s.id ? 'Aplicando…' : active === s.id ? 'Reaplicar' : 'Preparar'}</Button>
            </div>
            <p className="mt-1 text-sm text-slate-300">{s.summary}</p>
            <ol className="mt-2 list-decimal space-y-0.5 pl-5 text-sm text-slate-300">{s.steps.map((x: string) => <li key={x}>{x}</li>)}</ol>
            {(Object.keys(s.settings).length > 0 || Object.keys(s.psp).length > 0) && (
              <div className="mt-2 flex flex-wrap gap-1">
                {Object.entries({ ...s.settings, ...Object.fromEntries(Object.entries(s.psp).map(([k, v]) => ['psp.' + k, v])) }).map(([k, v]) => (
                  <Mono key={k} className="rounded bg-navy-800 px-1.5 py-0.5 text-[11px]">{k}={String(v)}</Mono>
                ))}
              </div>
            )}
          </Card>
        )
      })}
    </div>
  )
}
