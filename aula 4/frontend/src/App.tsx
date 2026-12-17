import { useCallback, useState } from 'react'
import { post, put, type Overview, type TimelineEvent } from './api'
import { usePoll, useTimeline } from './hooks'
import AclPanel, { AclControls } from './components/AclPanel'
import Architecture from './components/Architecture'
import Events from './components/Events'
import FaultPanel from './components/FaultPanel'
import Finance from './components/Finance'
import Inspector from './components/Inspector'
import MobileFlags from './components/MobileFlags'
import ReleaseTrain from './components/ReleaseTrain'
import Sagas from './components/Sagas'
import Scenarios from './components/Scenarios'
import Store from './components/Store'
import Timeline from './components/Timeline'
import { Card, cx } from './components/ui'

const TABS = [
  ['lab', 'Laboratório'], ['scenarios', 'Cenários'], ['finance', 'Financeiro'], ['acl', 'ACL · PSPs'], ['events', 'Eventos & Kafka'],
  ['sagas', 'Sagas'], ['inspector', 'Inspetor de dados'], ['mobile', 'Mobile & Flags'], ['release', 'Release train'],
] as const
type Tab = typeof TABS[number][0]

const LINKS = [
  ['Grafana', 'http://localhost:3004'], ['Flagsmith', 'http://localhost:8096'], ['Jaeger', 'http://localhost:16694'], ['Kafka UI', 'http://localhost:8086'], ['Prometheus', 'http://localhost:9194'],
]

export default function App() {
  const [tab, setTab] = useState<Tab>('lab')
  const [last, setLast] = useState<TimelineEvent | null>(null)
  const { data: overview, refresh, error } = usePoll<Overview>('/api/lab/overview', 1500)
  const { events, connected } = useTimeline(useCallback((e: TimelineEvent) => { setLast(e); refresh() }, [refresh]), refresh)
  const s = overview?.settings ?? {}
  const sagaMode = s['saga.default_mode'] ?? 'ORCHESTRATED'
  const setSagaMode = async (m: string) => { await put('/api/lab/settings', { 'saga.default_mode': m }); refresh() }

  return (
    <div className="flex min-h-full flex-col">
      <header className="sticky top-0 z-10 border-b border-navy-700 bg-navy-950/90 backdrop-blur">
        <div className="flex items-center gap-4 px-5 py-2.5">
          <div className="flex items-center gap-3">
            <div className="grid h-10 w-10 place-items-center rounded-xl bg-gradient-to-br from-brand-green to-brand-cyan text-lg font-black text-navy-950">TP</div>
            <div>
              <div className="text-[11px] font-semibold uppercase tracking-[0.18em] text-brand-cyan">Tech na Prática · System Design na Prática</div>
              <div className="text-xl font-extrabold leading-tight text-white">Aula 04 — Checkout, Pagamentos e Carteira Digital</div>
            </div>
          </div>
          <div className="ml-auto flex flex-wrap items-center gap-1.5 text-xs">
            <Badge ok={s['inventory.strategy'] !== 'NAIVE'} label={`estoque ${s['inventory.strategy'] ?? '…'}`} />
            <Badge ok={s['idempotency.enabled'] !== 'false'} label={`idempotência ${s['idempotency.enabled'] === 'false' ? 'OFF' : 'ON'}`} />
            <Badge ok={s['events.mode'] !== 'DUAL_WRITE'} label={s['events.mode'] === 'DUAL_WRITE' ? 'dual write' : 'outbox'} />
            <Badge ok={s['outbox.worker'] !== 'STOPPED'} label={`worker ${s['outbox.worker'] === 'STOPPED' ? 'parado' : 'ok'}`} />
            <Badge ok label={`saga ${sagaMode === 'ORCHESTRATED' ? 'orquestrada' : 'coreografada'}`} />
            <Badge ok={s['reservation.ttl_seconds'] === '600'} label={`TTL ${s['reservation.ttl_seconds'] ?? '…'}s`} />
            <span className={cx('ml-2 flex items-center gap-1', connected ? 'text-emerald-300' : 'text-rose-300')}>
              <span className={cx('h-2 w-2 rounded-full', connected ? 'bg-emerald-400' : 'bg-rose-400')} />{connected ? 'ao vivo' : 'reconectando'}
            </span>
          </div>
        </div>
        <nav className="flex items-center gap-1 px-4">
          {TABS.map(([id, label]) => (
            <button key={id} onClick={() => setTab(id)}
              className={cx('rounded-t-lg px-4 py-2 text-sm font-semibold', tab === id ? 'bg-navy-800 text-white shadow-[inset_0_2px_0_#22d3ee]' : 'text-slate-400 hover:text-white')}>
              {label}
            </button>
          ))}
          <div className="ml-auto flex gap-3 pb-1 text-xs">
            {LINKS.map(([l, u]) => <a key={l} href={u} target="_blank" rel="noreferrer" className="text-slate-400 hover:text-brand-cyan">{l} ↗</a>)}
          </div>
        </nav>
      </header>

      {error && <div className="mx-5 mt-3 rounded-lg border border-rose-400/50 bg-rose-500/10 px-3 py-2 text-rose-200">Backend indisponível: {error}</div>}

      <main className="flex-1 p-4">
        {tab === 'lab' && (
          <div className="grid grid-cols-12 gap-4">
            <div className="col-span-12 flex flex-col gap-4 xl:col-span-3">
              <Store overview={overview} refresh={refresh} sagaMode={sagaMode} setSagaMode={setSagaMode} />
              <Card title="ACL · PSPs" subtitle="Flagsmith decide qual PSP atende cada cliente"><AclControls compact /></Card>
            </div>
            <div className="col-span-12 flex flex-col gap-4 xl:col-span-6">
              <Card title="Arquitetura em tempo real" subtitle="Componentes acendem com os eventos reais da linha do tempo"
                right={last && <span className="max-w-72 truncate text-xs text-slate-400">{last.title}</span>}>
                <div className="h-[430px]"><Architecture last={last} /></div>
              </Card>
              <FaultPanel overview={overview} refresh={refresh} onReset={() => setLast(null)} />
            </div>
            <div className="col-span-12 xl:col-span-3">
              <Card title="Linha do tempo" subtitle="Eventos reais com correlationId" className="h-[calc(100vh-130px)] min-h-[600px] xl:sticky xl:top-[118px]">
                <div className="h-[calc(100%-48px)]"><Timeline events={events} /></div>
              </Card>
            </div>
          </div>
        )}
        {tab === 'scenarios' && <Scenarios onApplied={() => { refresh(); setTab('lab') }} />}
        {tab === 'finance' && <Finance />}
        {tab === 'acl' && <AclPanel />}
        {tab === 'events' && <Events />}
        {tab === 'sagas' && <Sagas />}
        {tab === 'inspector' && <Inspector />}
        {tab === 'mobile' && <MobileFlags />}
        {tab === 'release' && <ReleaseTrain />}
      </main>
      <footer className="px-5 pb-3 text-xs text-slate-600">
        Ambiente local de demonstração · simulações de falha habilitadas por <span className="font-mono">techshop.lab.enabled</span> ·
        <button className="ml-2 underline hover:text-slate-400" onClick={() => post('/api/lab/reset').then(refresh)}>resetar dados do laboratório</button>
      </footer>
    </div>
  )
}

function Badge({ ok, label }: { ok: boolean; label: string }) {
  return <span className={cx('rounded-full px-2.5 py-1 font-semibold ring-1', ok ? 'bg-navy-800 text-slate-200 ring-navy-600' : 'bg-rose-500/20 text-rose-200 ring-rose-400/50')}>{label}</span>
}
