import { post } from '../api'
import { usePoll } from '../hooks'
import { Button, Card, Mono, Status, cx, short, time } from './ui'

const ORCH = ['CREATE_ORDER', 'RESERVE_STOCK', 'REQUEST_PAYMENT', 'CONFIRM_ORDER']
const STEP_LABEL: Record<string, string> = {
  CREATE_ORDER: 'Criar pedido', RESERVE_STOCK: 'Reservar estoque', REQUEST_PAYMENT: 'Cobrar', CONFIRM_ORDER: 'Confirmar',
  RELEASE_STOCK: 'Liberar estoque', CANCEL_ORDER: 'Cancelar pedido', REFUND_PAYMENT: 'Estornar', EXPIRE_RESERVATION: 'Expirar reserva',
}

export default function Sagas() {
  const { data, refresh } = usePoll<any[]>('/api/lab/sagas?limit=10', 2000)
  return (
    <div className="grid grid-cols-12 gap-4">
      <Card className="col-span-12" title="Orquestração × Coreografia" subtitle="A mesma compra, duas formas de coordenar transações locais. Cada pedido usa exatamente um modelo.">
        <div className="grid grid-cols-1 gap-4 lg:grid-cols-2">
          <Compare title="Orquestrada" color="text-cyan-300" items={[
            ['Quem decide o próximo passo', 'O orquestrador (Checkout), com estado persistido em saga_instances'],
            ['Visibilidade', 'Alta: uma linha mostra onde a compra está'],
            ['Acoplamento', 'Orquestrador conhece todos os participantes'],
            ['Queda no meio', 'Retomada pelo estado salvo (botão Retomar sagas / job no startup)'],
            ['Compensação', 'Explícita, em ordem reversa'],
            ['Quando usar', 'Fluxos financeiros com muitos passos e regras'],
          ]} />
          <Compare title="Coreografada" color="text-violet-300" items={[
            ['Quem decide o próximo passo', 'Cada serviço reage a eventos (OrderCreated → StockReserved → PaymentConfirmed)'],
            ['Visibilidade', 'Baixa: o fluxo está espalhado; precisa de tracing e correlationId'],
            ['Acoplamento', 'Baixo entre serviços, alto no contrato dos eventos'],
            ['Queda no meio', 'Eventos ficam no Kafka/outbox e são consumidos ao voltar'],
            ['Compensação', 'Cada serviço escuta eventos de falha (OrderCancelled → libera estoque)'],
            ['Quando usar', 'Poucos passos, times independentes, reações simples'],
          ]} />
        </div>
      </Card>
      <Card className="col-span-12" title="Sagas recentes" subtitle="Estado persistido de cada saga e seus passos"
        right={<Button small variant="secondary" onClick={async () => { await post('/api/lab/sagas/recover'); refresh() }}>▶ Retomar sagas interrompidas</Button>}>
        <div className="space-y-3">
          {data?.length === 0 && <div className="py-6 text-center text-slate-500">Nenhuma saga ainda.</div>}
          {data?.map(s => <SagaRow key={s.id} s={s} />)}
        </div>
      </Card>
    </div>
  )
}

function SagaRow({ s }: { s: any }) {
  const done = new Set(s.steps.filter((x: any) => x.status === 'DONE').map((x: any) => x.step))
  const failed = new Set(s.steps.filter((x: any) => x.status === 'FAILED').map((x: any) => x.step))
  const comp = s.steps.filter((x: any) => !ORCH.includes(x.step))
  return (
    <div className={cx('rounded-xl border px-4 py-3', s.mode === 'ORCHESTRATED' ? 'border-cyan-400/30' : 'border-violet-400/30')}>
      <div className="flex flex-wrap items-center gap-2 text-sm">
        <b className="capitalize text-white">{s.customer_id}</b>
        <Mono>{short(s.order_id)}</Mono>
        <span className={s.mode === 'ORCHESTRATED' ? 'text-cyan-300' : 'text-violet-300'}>{s.mode === 'ORCHESTRATED' ? 'orquestrada' : 'coreografada'}</span>
        <Status value={s.status} /> <span className="text-slate-400">pedido</span> <Status value={s.order_status} />
        {s.last_error && <span className="text-xs text-amber-200">· {s.last_error}</span>}
        <span className="ml-auto text-xs text-slate-500">{time(s.updated_at)}</span>
      </div>
      <div className="mt-2 flex items-center gap-1">
        {ORCH.map((st, i) => (
          <div key={st} className="flex items-center gap-1">
            <div className={cx('rounded-lg px-3 py-1.5 text-xs font-semibold ring-1',
              done.has(st) ? 'bg-emerald-500/15 text-emerald-200 ring-emerald-400/40'
                : failed.has(st) ? 'bg-rose-500/15 text-rose-200 ring-rose-400/40'
                  : s.current_step === st ? 'animate-pulse bg-amber-500/15 text-amber-200 ring-amber-400/50'
                    : 'bg-navy-800 text-slate-500 ring-navy-600')}>
              {STEP_LABEL[st]}
            </div>
            {i < ORCH.length - 1 && <span className="text-slate-600">→</span>}
          </div>
        ))}
        {comp.length > 0 && <span className="mx-2 text-slate-500">|</span>}
        {comp.map((c: any, i: number) => (
          <span key={i} className="rounded-lg bg-violet-500/15 px-2 py-1 text-xs font-semibold text-violet-200 ring-1 ring-violet-400/40">↩ {STEP_LABEL[c.step] ?? c.step} {c.status !== 'DONE' && `(${c.status})`}</span>
        ))}
      </div>
      <details className="mt-2">
        <summary className="cursor-pointer text-xs text-slate-400">{s.steps.length} registro(s) de passo</summary>
        <ol className="mt-1 space-y-0.5 font-mono text-[11px] text-slate-400">
          {s.steps.map((x: any, i: number) => <li key={i}>{time(x.created_at)} · <span className="text-slate-200">{x.step}</span> {x.status} · {x.actor}{x.detail ? ` · ${x.detail}` : ''}</li>)}
        </ol>
      </details>
    </div>
  )
}

function Compare({ title, color, items }: { title: string; color: string; items: [string, string][] }) {
  return (
    <div className="rounded-xl bg-navy-800/50 p-3">
      <div className={cx('mb-2 text-lg font-bold', color)}>{title}</div>
      <dl className="space-y-1.5 text-sm">
        {items.map(([k, v]) => <div key={k}><dt className="text-xs uppercase tracking-wide text-slate-500">{k}</dt><dd className="text-slate-200">{v}</dd></div>)}
      </dl>
    </div>
  )
}
