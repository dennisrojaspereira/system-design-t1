import { usePoll } from '../hooks'
import { Card, Mono, Stat, Status, cx } from './ui'

const STAGES = ['compile', 'unit', 'integration', 'concurrency', 'idempotency', 'dependencies', 'docker', 'deploy', 'smoke']
const STAGE_LABEL: Record<string, string> = {
  compile: 'Compilar', unit: 'Testes unitários', integration: 'Integração', concurrency: 'Concorrência', idempotency: 'Idempotência',
  dependencies: 'Dependências', docker: 'Imagens', deploy: 'Deploy local', smoke: 'Smoke',
}
const TRAIN = [
  { name: 'Trem 24.11', date: 'semana 1', items: ['checkout_v1', 'App 1.4'], status: 'EM PRODUÇÃO' },
  { name: 'Trem 24.12', date: 'semana 2', items: ['checkout_v2 (flag desligada)', 'contrato com campos opcionais', 'App 2.1 nas lojas'], status: 'EM PRODUÇÃO' },
  { name: 'Trem 25.01', date: 'semana 3', items: ['rollout v2: 10% → 50% → 100%', 'kill switch pronto'], status: 'ROLLOUT' },
  { name: 'Trem 25.02', date: 'semana 4', items: ['remover tradução legada quando App 1.4 < 2% dos acessos'], status: 'PLANEJADO' },
]

export default function ReleaseTrain() {
  const { data } = usePoll<any>('/api/lab/release', 4000)
  const p = data?.pipeline
  return (
    <div className="grid grid-cols-12 gap-4">
      <Card className="col-span-12" title="Release train" subtitle="Deploy ≠ release: o código sai no trem com a flag desligada; a liberação é uma decisão separada e reversível">
        <div className="grid grid-cols-1 gap-3 md:grid-cols-4">
          {TRAIN.map((t, i) => (
            <div key={t.name} className={cx('relative rounded-xl border p-3', t.status === 'ROLLOUT' ? 'border-amber-400/60 bg-amber-500/5' : t.status === 'PLANEJADO' ? 'border-dashed border-navy-600' : 'border-emerald-400/40 bg-emerald-500/5')}>
              <div className="flex justify-between"><b className="text-white">🚆 {t.name}</b><span className="text-xs text-slate-400">{t.date}</span></div>
              <div className="mt-1 text-xs font-bold text-brand-cyan">{t.status}</div>
              <ul className="mt-2 list-disc pl-4 text-sm text-slate-300">{t.items.map(x => <li key={x}>{x}</li>)}</ul>
              {i < TRAIN.length - 1 && <span className="absolute -right-3 top-1/2 hidden text-xl text-slate-500 md:block">›</span>}
            </div>
          ))}
        </div>
      </Card>

      <Card className="col-span-12 xl:col-span-8" title="Pipeline local (scripts/pipeline.ps1)" subtitle={p ? `Última execução: ${p.finishedAt ?? p.startedAt} · ${p.commit ?? ''}` : 'Ainda não executada: rode .\\scripts\\pipeline.ps1'}>
        <div className="flex flex-wrap items-center gap-2">
          {STAGES.map((s, i) => {
            const st = p?.stages?.find((x: any) => x.name === s)
            return (
              <div key={s} className="flex items-center gap-2">
                <div className={cx('min-w-28 rounded-lg px-3 py-2 text-center ring-1',
                  !st ? 'bg-navy-800 text-slate-500 ring-navy-600'
                    : st.status === 'PASSED' ? 'bg-emerald-500/15 text-emerald-200 ring-emerald-400/40'
                      : st.status === 'SKIPPED' ? 'bg-slate-500/15 text-slate-300 ring-slate-400/30' : 'bg-rose-500/15 text-rose-200 ring-rose-400/40')}>
                  <div className="text-sm font-semibold">{STAGE_LABEL[s]}</div>
                  <div className="text-[11px]">{st ? `${st.status} · ${Math.round((st.durationMs ?? 0) / 100) / 10}s` : '—'}</div>
                </div>
                {i < STAGES.length - 1 && <span className="text-slate-600">→</span>}
              </div>
            )
          })}
        </div>
        {p?.tests && (
          <div className="mt-3 grid grid-cols-4 gap-2">
            <Stat label="Testes" value={p.tests.total} />
            <Stat label="Passaram" value={p.tests.passed} tone="green" />
            <Stat label="Falharam" value={p.tests.failed} tone={p.tests.failed ? 'red' : 'green'} />
            <Stat label="Ignorados" value={p.tests.skipped} />
          </div>
        )}
      </Card>

      <Card className="col-span-12 xl:col-span-4" title="Versões em uso" subtitle="Pedidos por versão do checkout (em andamento terminam na própria versão)">
        <div className="space-y-2">
          {data?.versions?.map((v: any) => (
            <div key={v.checkout_version} className="flex items-center justify-between rounded-lg bg-navy-800 px-3 py-2">
              <Mono className="text-base text-white">checkout_{v.checkout_version}</Mono>
              <span className="text-sm text-slate-300">{v.orders} pedidos · <b className={v.in_flight ? 'text-amber-300' : ''}>{v.in_flight} em andamento</b></span>
            </div>
          ))}
          {data?.flags?.map((f: any) => (
            <div key={f.key} className="flex items-center justify-between text-sm">
              <Mono>{f.key}</Mono>
              <span>{f.killSwitch ? <Status value="KILL_SWITCH" /> : f.enabled ? `${f.rolloutPercent}%` : 'desligada'}</span>
            </div>
          ))}
        </div>
      </Card>
    </div>
  )
}
