import { useState } from 'react'
import { usePoll } from '../hooks'
import { Card, Table, cx, fmtCell } from './ui'

const PSP_TABLES = ['charges', 'refunds', 'webhook_events', 'psp_settings']
const HINTS: Record<string, string> = {
  inventory: 'available nunca fica negativo (CHECK). version cresce a cada escrita (lock otimista).',
  inventory_reservations: 'No máximo uma reserva ativa por pedido (índice único parcial).',
  payment_intents: 'Uma intenção por pedido (UNIQUE order_id). Várias tentativas, mesma chave no PSP.',
  payment_attempts: 'psp_idempotency_key igual em todas as tentativas = retry seguro.',
  idempotency_keys: 'Chave + fingerprint do corpo + resposta persistida.',
  webhook_events: 'PK event_id: o mesmo webhook só é aplicado uma vez.',
  ledger_entries: 'Imutável (trigger). Soma de débitos = soma de créditos por transação.',
  outbox_events: 'Gravado na mesma transação do estado.',
  processed_events: 'PK (consumer_group, event_id): dedup dos consumidores.',
  charges: 'Banco do PSP. UNIQUE idempotency_key: a mesma chave devolve a mesma cobrança.',
}

export default function Inspector() {
  const { data: tables } = usePoll<any[]>('/api/lab/tables', 3000)
  const [sel, setSel] = useState<{ src: 'app' | 'psp'; name: string }>({ src: 'app', name: 'payment_intents' })
  const path = sel.src === 'app' ? `/api/lab/tables/${sel.name}?limit=100` : `/api/lab/psp/tables/${sel.name}`
  const { data } = usePoll<any>(path, 2500, [path])
  const rows: any[] = data?.rows ?? []
  const cols: string[] = data?.columns ?? (rows[0] ? Object.keys(rows[0]) : [])
  return (
    <div className="grid grid-cols-12 gap-4">
      <Card className="col-span-12 lg:col-span-3" title="Tabelas" subtitle="Somente leitura">
        <div className="mb-1 text-xs font-bold uppercase tracking-wider text-brand-cyan">TechShop (PostgreSQL)</div>
        <div className="space-y-0.5">
          {tables?.map(t => (
            <button key={t.name} onClick={() => setSel({ src: 'app', name: t.name })}
              className={cx('flex w-full justify-between rounded px-2 py-1 text-left text-sm', sel.src === 'app' && sel.name === t.name ? 'bg-brand-cyan/20 text-white' : 'text-slate-300 hover:bg-navy-700')}>
              <span className="font-mono">{t.name}</span><span className="text-slate-500">{t.rows}</span>
            </button>
          ))}
        </div>
        <div className="mt-3 mb-1 text-xs font-bold uppercase tracking-wider text-violet-300">Fake PSP (banco próprio)</div>
        {PSP_TABLES.map(t => (
          <button key={t} onClick={() => setSel({ src: 'psp', name: t })}
            className={cx('block w-full rounded px-2 py-1 text-left font-mono text-sm', sel.src === 'psp' && sel.name === t ? 'bg-violet-500/20 text-white' : 'text-slate-300 hover:bg-navy-700')}>{t}</button>
        ))}
      </Card>
      <Card className="col-span-12 lg:col-span-9" title={<span className="font-mono">{sel.src === 'psp' ? 'psp.' : ''}{sel.name}</span>}
        subtitle={HINTS[sel.name] ?? `${rows.length} linha(s) mais recentes`}>
        <Table rows={rows} columns={cols.map(c => ({ key: c, label: c, render: (r: any) => fmtCell(r[c]) }))} />
      </Card>
    </div>
  )
}
