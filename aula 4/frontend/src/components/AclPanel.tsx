import { useEffect, useState } from 'react'
import { put } from '../api'
import { usePoll } from '../hooks'
import { Button, Card, Mono, Status, Table, Toggle, cx, short, time } from './ui'

type Decision = { provider: string; source: string; detail: string }
type Routing = {
  flagsmithConfigured: boolean
  flagsmithReady: boolean
  flagsmithUrl: string
  flagsmithError?: string | null
  defaultProvider: string
  sticky: boolean
  flagsmithDown: boolean
  rollout: { enabled: boolean; percent: number; control: string; variant: string } | null
  preview: Record<string, Decision>
  intents: { provider: string; intents: number; paid: number }[]
  attempts: any[]
}

const NAME: Record<string, string> = { payflow: 'PayFlow', novapay: 'NovaPay' }
const COLOR: Record<string, string> = { payflow: 'text-cyan-300 ring-cyan-400/40 bg-cyan-500/10', novapay: 'text-violet-300 ring-violet-400/40 bg-violet-500/10' }
const SOURCE: Record<string, string> = {
  flagsmith: 'Flagsmith decidiu', sticky: 'fixado no intent', default: 'provedor padrão', 'flag-off': 'flag desligada', fallback: 'fallback',
}

export function ProviderBadge({ provider }: { provider?: string | null }) {
  if (!provider) return <span className="text-slate-500">—</span>
  return <span className={cx('rounded-md px-1.5 py-0.5 text-[11px] font-bold ring-1', COLOR[provider] ?? 'text-slate-300 ring-slate-500')}>{NAME[provider] ?? provider}</span>
}

/** Controles da ACL: rollout do NovaPay no Flagsmith, kill switch, roteamento fixo × vulnerável e queda simulada. */
export function AclControls({ compact }: { compact?: boolean }) {
  const { data: r, refresh } = usePoll<Routing>('/api/lab/psp-routing', 2000)
  const [pct, setPct] = useState(0)
  const [busy, setBusy] = useState(false)
  const [err, setErr] = useState<string | null>(null)
  useEffect(() => { if (r?.rollout) setPct(Math.round(r.rollout.percent)) }, [r?.rollout?.percent])

  async function rollout(body: Record<string, unknown>) {
    setBusy(true); setErr(null)
    try { await put('/api/lab/psp-routing', body) } catch (e: any) { setErr(e.message) }
    setBusy(false); refresh()
  }
  async function setting(k: string, v: string) {
    await put('/api/lab/settings', { [k]: v })
    refresh()
  }

  const ready = !!r?.flagsmithReady
  const on = r?.rollout?.enabled ?? true
  return (
    <div className="flex flex-col gap-3">
      <div className="flex flex-wrap items-center gap-2 text-xs">
        <span className={cx('rounded-full px-2 py-0.5 font-semibold ring-1',
          r?.flagsmithDown ? 'bg-rose-500/15 text-rose-300 ring-rose-400/50'
            : ready ? 'bg-emerald-500/15 text-emerald-300 ring-emerald-400/40' : 'bg-amber-500/15 text-amber-300 ring-amber-400/40')}>
          Flagsmith {r?.flagsmithDown ? 'fora do ar (simulado)' : ready ? 'conectado' : r?.flagsmithConfigured ? 'inicializando…' : 'não configurado'}
        </span>
        <span className="text-slate-400">flag <Mono>psp_provider</Mono> · padrão <ProviderBadge provider={r?.defaultProvider} /></span>
        {r?.flagsmithUrl && <a className="text-brand-cyan hover:underline" href="http://localhost:8096" target="_blank" rel="noreferrer">abrir Flagsmith ↗</a>}
      </div>

      <div className={cx('rounded-xl border border-navy-700 bg-navy-900/60 p-3', !ready && 'opacity-60')}>
        <div className="mb-1 flex items-center justify-between text-sm">
          <span className="text-slate-200">Pagamentos novos no <b className="text-violet-300">NovaPay</b></span>
          <span className="font-mono text-lg font-bold text-white">{pct}%</span>
        </div>
        <input type="range" min={0} max={100} step={5} value={pct} disabled={!ready || busy}
          onChange={e => setPct(Number(e.target.value))} className="w-full accent-violet-400" />
        <div className="mt-1 flex flex-wrap items-center gap-2">
          {[0, 20, 50, 100].map(p => (
            <Button key={p} small variant="ghost" disabled={!ready || busy} onClick={() => { setPct(p); rollout({ percent: p }) }}>{p}%</Button>
          ))}
          <Button small disabled={!ready || busy || pct === Math.round(r?.rollout?.percent ?? -1)} onClick={() => rollout({ percent: pct })}>Aplicar no Flagsmith</Button>
        </div>
        <div className="mt-2">
          <Toggle label="Flag ligada (desligar = kill switch: todos no PayFlow)" checked={on} danger={!on}
            onChange={v => rollout({ enabled: v })} />
        </div>
      </div>

      <div className="grid grid-cols-2 gap-2">
        {Object.entries(r?.preview ?? {}).map(([c, d]) => (
          <div key={c} className="rounded-lg border border-navy-700 bg-navy-900/50 px-3 py-2" title={d.detail}>
            <div className="flex items-center justify-between">
              <span className="text-sm font-semibold capitalize text-white">{c}</span>
              <ProviderBadge provider={d.provider} />
            </div>
            <div className="text-[11px] text-slate-400">{SOURCE[d.source] ?? d.source}</div>
          </div>
        ))}
      </div>

      <div>
        <Toggle label="Retry no mesmo PSP (provedor fixo no Payment Intent)" checked={!!r?.sticky}
          hint="Desligado = modo vulnerável: a flag é avaliada de novo a cada tentativa" onChange={v => setting('psp.sticky_routing', String(v))} />
        <Toggle label="Simular Flagsmith fora do ar" checked={!!r?.flagsmithDown} danger
          hint="O roteador usa o provedor padrão; o checkout não para" onChange={v => setting('flagsmith.simulate_down', String(v))} />
        {!compact && (
          <Toggle label="Provedor padrão = NovaPay" checked={r?.defaultProvider === 'novapay'}
            hint="Usado quando o Flagsmith está fora, a flag está desligada ou não há Flagsmith"
            onChange={v => setting('psp.default_provider', v ? 'novapay' : 'payflow')} />
        )}
      </div>
      {(err || (r?.flagsmithError && !ready)) && <div className="text-xs text-amber-300">{err ?? r?.flagsmithError}</div>}
    </div>
  )
}

const CONTRACT: [string, string, string, string][] = [
  ['Dinheiro', 'amountCents: 10000', 'amount: {"value": "100.00", "currency": "BRL"}', 'amountCents (long), BigDecimal exato'],
  ['Idempotência', 'Idempotency-Key', 'X-Request-Id', 'chave pi_<intent>, por provedor'],
  ['Aprovado', 'HTTP 200 · status APPROVED', 'HTTP 201 · state AUTHORIZED', 'APPROVED'],
  ['Recusado', 'HTTP 402 · DECLINED', 'HTTP 200 · state REFUSED', 'DECLINED (não é exceção)'],
  ['Indisponível', 'HTTP 503', 'HTTP 429 + Retry-After', 'PspExceptions.Unavailable'],
  ['Chave reusada', 'HTTP 422', 'HTTP 409 REQUEST_ID_CONFLICT', 'PspExceptions.Rejected'],
  ['Listagem', '[ ... ]', '{"data": [ ... ], "has_more"}', 'List<GatewayCharge>'],
  ['Estorno', 'POST /v1/refunds {chargeId}', 'POST /payments/{id}/refunds', 'refund(provider, chave, cobrança)'],
  ['Webhook', 'PSP-Signature t=,v1=hex · {id, type, data}', 'X-NovaPay-Signature sha256=base64 · {event_id, topic, resource}', 'InboundWebhook (Kind)'],
  ['Eventos', 'charge.succeeded / refund.succeeded', 'payment.authorized / refund.completed', 'PAYMENT_SUCCEEDED / REFUND_SUCCEEDED'],
]

/** Aba completa: controles, contrato comparado e tentativas por provedor. */
export default function AclPanel() {
  const { data: r } = usePoll<Routing>('/api/lab/psp-routing', 2000)
  return (
    <div className="grid grid-cols-12 gap-4">
      <Card className="col-span-12 xl:col-span-4" title="Roteamento entre PSPs" subtitle="Flagsmith decide a porcentagem; a ACL esconde os contratos">
        <AclControls />
      </Card>
      <Card className="col-span-12 xl:col-span-8" title="Camada anticorrupção: o mesmo pagamento em dois contratos"
        subtitle="payments/acl: PspAdapter → PayFlowAdapter, NovaPayAdapter · o domínio só vê GatewayCharge e InboundWebhook">
        <Table columns={[
          { key: '0', label: 'Aspecto', className: 'font-semibold text-slate-200 whitespace-nowrap' },
          { key: '1', label: 'PayFlow (/v1)', render: x => <Mono className="text-cyan-200">{x[1]}</Mono> },
          { key: '2', label: 'NovaPay (/novapay/v2)', render: x => <Mono className="text-violet-200">{x[2]}</Mono> },
          { key: '3', label: 'Domínio TechShop', render: x => <Mono className="text-emerald-200">{x[3]}</Mono> },
        ]} rows={CONTRACT} />
      </Card>
      <Card className="col-span-12 xl:col-span-4" title="Payment Intents por provedor">
        <Table columns={[
          { key: 'provider', label: 'Provedor', render: x => <ProviderBadge provider={x.provider === '—' ? null : x.provider} /> },
          { key: 'intents', label: 'Intents' }, { key: 'paid', label: 'Pagos' },
        ]} rows={r?.intents ?? []} empty="Nenhum pagamento ainda" />
        <p className="mt-3 text-xs leading-relaxed text-slate-400">
          O provedor é gravado no intent na <b>primeira</b> tentativa. Mudar o rollout só afeta pagamentos novos:
          a Idempotency-Key do PayFlow não existe no NovaPay, então um retry em outro PSP é uma cobrança nova.
        </p>
      </Card>
      <Card className="col-span-12 xl:col-span-8" title="Tentativas recentes" subtitle="payment_attempts.psp_provider · routing_source">
        <Table columns={[
          { key: 'created_at', label: 'Hora', render: x => time(x.created_at) },
          { key: 'customer_id', label: 'Cliente', className: 'capitalize' },
          { key: 'attempt_no', label: '#' },
          { key: 'psp_provider', label: 'PSP', render: x => <ProviderBadge provider={x.psp_provider} /> },
          { key: 'routing_source', label: 'Quem decidiu', render: x => SOURCE[x.routing_source] ?? x.routing_source ?? '—' },
          { key: 'psp_idempotency_key', label: 'Chave', render: x => <Mono>{short(x.psp_idempotency_key, 14)}</Mono> },
          { key: 'status', label: 'Status', render: x => <Status value={x.status} /> },
          { key: 'psp_charge_id', label: 'Cobrança', render: x => <Mono>{x.psp_charge_id ?? '—'}</Mono> },
        ]} rows={r?.attempts ?? []} empty="Nenhuma tentativa ainda"
          rowClass={x => x.routing_source && x.attempt_no > 1 && x.routing_source !== 'sticky' ? 'bg-rose-500/10' : undefined} />
      </Card>
    </div>
  )
}
