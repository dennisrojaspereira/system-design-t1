import { useState } from 'react'
import { put, raw } from '../api'
import { usePoll } from '../hooks'
import { Button, Card, Mono, Toggle, cx } from './ui'

const APPS = [
  { version: '1.4.0', label: 'App 1.4 (antigo)', color: 'from-slate-500 to-slate-700', note: 'Conhece só CREATED/PENDING/CONFIRMED/CANCELLED. Lê "total" em reais.' },
  { version: '2.1.0', label: 'App 2.1 (novo)', color: 'from-emerald-400 to-cyan-500', note: 'Lê status detalhado, nextAction e totalAmount (centavos). Ignora campos desconhecidos (tolerant reader).' },
]

export default function MobileFlags() {
  const { data: flags, refresh } = usePoll<any[]>('/api/flags', 3000)
  const { data: matrix, refresh: rM } = usePoll<any>('/api/flags/matrix', 3000)
  const { data: settings, refresh: rS } = usePoll<Record<string, string>>('/api/lab/settings', 3000)
  const update = async (key: string, changes: Record<string, unknown>) => { await put(`/api/flags/${key}`, changes); refresh(); rM() }

  return (
    <div className="grid grid-cols-12 gap-4">
      <Card className="col-span-12 xl:col-span-7" title="Feature flags" subtitle="Rollout percentual com segmentação determinística: bucket = crc32(flag:cliente) % 100">
        <div className="space-y-4">
          {flags?.map(f => (
            <div key={f.key} className={cx('rounded-xl border p-3', f.killSwitch ? 'border-rose-400/60 bg-rose-500/5' : 'border-navy-700')}>
              <div className="flex items-center justify-between">
                <div><Mono className="text-base text-white">{f.key}</Mono> <span className="ml-2 text-xs text-slate-500">v{f.version}</span></div>
                <div className="flex items-center gap-3">
                  <Toggle label="ligada" checked={f.enabled} onChange={v => update(f.key, { enabled: v })} />
                  <Toggle danger label="kill switch" checked={f.killSwitch} onChange={v => update(f.key, { killSwitch: v })} />
                </div>
              </div>
              <div className="text-sm text-slate-400">{f.description}</div>
              <div className="mt-2 flex items-center gap-3">
                <input type="range" min={0} max={100} step={5} value={f.rolloutPercent}
                  onChange={e => update(f.key, { rolloutPercent: Number(e.target.value) })} className="flex-1 accent-cyan-400" />
                <b className="w-14 text-right text-lg text-white">{f.rolloutPercent}%</b>
              </div>
              <div className="mt-2 grid grid-cols-2 gap-2">
                {['lia', 'rafa'].map(c => {
                  const d = matrix?.[f.key]?.[c]
                  return (
                    <div key={c} className={cx('rounded-lg px-3 py-1.5 text-sm', d?.enabled ? 'bg-emerald-500/10 text-emerald-200' : 'bg-navy-800 text-slate-400')}>
                      <b className="capitalize">{c}</b>: {d?.enabled ? 'recebe' : 'não recebe'} <span className="text-xs">· bucket {d?.bucket} · {d?.reason}</span>
                    </div>
                  )
                })}
              </div>
            </div>
          ))}
        </div>
        <div className="mt-3 text-xs text-slate-400">
          Desligar a v2 não abandona transações em andamento: o pedido guarda <Mono>checkout_version</Mono> e termina na versão em que começou.
        </div>
      </Card>

      <Card className="col-span-12 xl:col-span-5" title="Contrato da API mobile" subtitle="Backend novo precisa continuar servindo o app antigo">
        <Toggle label="Traduzir estados novos para o app antigo (REFUND_PENDING → CANCELLED)" checked={settings?.['mobile.legacy_translation'] !== 'false'}
          onChange={async v => { await put('/api/lab/settings', { 'mobile.legacy_translation': String(v) }); rS() }} />
        <ul className="mt-2 list-disc space-y-1 pl-5 text-sm text-slate-300">
          <li>Campos só são <b>adicionados</b>, nunca renomeados ou removidos.</li>
          <li><Mono>total</Mono> (reais) continua existindo; <Mono>totalAmount</Mono> (centavos) é o campo novo.</li>
          <li>Estados novos são traduzidos para o app antigo, que não sabe exibi-los.</li>
          <li>O app novo trata estados desconhecidos como “em processamento”.</li>
        </ul>
      </Card>

      {APPS.map(a => <Phone key={a.version} app={a} />)}
    </div>
  )
}

function Phone({ app }: { app: typeof APPS[number] }) {
  const [customer, setCustomer] = useState('lia')
  const [resp, setResp] = useState<any>(null)
  const [busy, setBusy] = useState(false)
  async function buy() {
    setBusy(true)
    const r = await raw('/api/mobile/checkout', { method: 'POST', body: JSON.stringify({ customerId: customer }), headers: { 'X-App-Version': app.version } })
    setResp(r.body); setBusy(false)
  }
  async function reload() {
    if (!resp?.orderId) return
    const r = await raw(`/api/mobile/orders/${resp.orderId}`, { headers: { 'X-App-Version': app.version } })
    setResp(r.body)
  }
  const known = ['CREATED', 'PENDING', 'CONFIRMED', 'CANCELLED']
  const isV2 = app.version.startsWith('2')
  const label = (s?: string) => {
    if (!s) return ''
    if (!isV2) return known.includes(s) ? s : `⚠ estado desconhecido: ${s}`
    return ({ CONFIRMED: 'Pedido confirmado', CANCELLED: 'Pedido cancelado', PAYMENT_PENDING: 'Confirmando pagamento…', REFUND_PENDING: 'Estorno em andamento', REFUNDED: 'Estornado' } as any)[s] ?? 'Em processamento'
  }
  return (
    <Card className="col-span-12 md:col-span-6" title={app.label} subtitle={app.note}>
      <div className="flex gap-4">
        <div className={cx('w-56 shrink-0 rounded-[2rem] bg-gradient-to-b p-2 shadow-xl', app.color)}>
          <div className="flex h-96 flex-col rounded-[1.6rem] bg-navy-950 p-3">
            <div className="mx-auto mb-3 h-1.5 w-16 rounded-full bg-navy-700" />
            <div className="text-xs text-slate-500">TechShop · X-App-Version {app.version}</div>
            <div className="mt-2 rounded-xl bg-navy-800 p-2 text-sm">🔌 Carregador turbo 65W<div className="font-bold text-brand-green">R$ 100,00</div></div>
            <select value={customer} onChange={e => setCustomer(e.target.value)} className="mt-2 rounded bg-navy-800 px-2 py-1 text-sm">
              <option value="lia">Lia</option><option value="rafa">Rafa</option>
            </select>
            <Button className="mt-2" small disabled={busy} onClick={buy}>Comprar</Button>
            {resp && (
              <div className="mt-3 flex-1 rounded-xl bg-navy-800 p-2 text-sm">
                <div className={cx('font-bold', String(label(resp.status)).startsWith('⚠') ? 'text-rose-300' : 'text-white')}>{label(resp.status)}</div>
                {isV2 && resp.statusDetail && <div className="text-xs text-slate-400">{resp.statusDetail}</div>}
                {isV2 && resp.nextAction && <div className="mt-1 text-xs text-amber-200">→ {resp.nextAction}</div>}
                <div className="mt-1 text-xs text-slate-400">total R$ {Number(resp.total ?? 0).toFixed(2).replace('.', ',')}</div>
                <button className="mt-2 text-xs text-cyan-300 underline" onClick={reload}>atualizar</button>
              </div>
            )}
          </div>
        </div>
        <pre className="max-h-96 flex-1 overflow-auto rounded-xl bg-navy-950 p-3 font-mono text-[11.5px] text-slate-300">{resp ? JSON.stringify(resp, null, 2) : '// resposta da API aparece aqui'}</pre>
      </div>
    </Card>
  )
}
