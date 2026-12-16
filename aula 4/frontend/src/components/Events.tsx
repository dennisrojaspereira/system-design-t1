import { useState } from 'react'
import { post, put } from '../api'
import { usePoll } from '../hooks'
import { Button, Card, Mono, Stat, Status, Table, Toggle, cx, short, time } from './ui'

const GROUP_DESC: Record<string, string> = {
  'inventory-service': 'reserva/libera estoque (coreografia)',
  'payments-service': 'cobra quando o estoque é reservado (coreografia)',
  'orders-service': 'confirma/cancela pedidos',
  'ledger-service': 'lança no razão (partidas dobradas)',
  'notifications-service': 'avisa o cliente (dedup por eventId)',
  'analytics-service': '3 consumidores, sem dedup: idempotência por reconstrução',
}

export default function Events() {
  const { data: k, refresh } = usePoll<any>('/api/lab/kafka', 2000)
  const { data: ob, refresh: rOb } = usePoll<any>('/api/lab/outbox', 2000)
  const { data: dlt, refresh: rDlt } = usePoll<any[]>('/api/lab/kafka/dlt', 3000)
  const { data: hooks, refresh: rHooks } = usePoll<any[]>('/api/lab/psp/webhooks', 3000)
  const [msg, setMsg] = useState('')
  const all = () => { refresh(); rOb(); rDlt(); rHooks() }
  async function act(label: string, fn: () => Promise<unknown>) {
    try { const r = await fn(); setMsg(`${label}: ${JSON.stringify(r).slice(0, 160)}`) } catch (e: any) { setMsg(`${label} falhou: ${e.message}`) }
    all()
  }

  const lagByGroup: Record<string, number> = {}
  k?.lag?.forEach((l: any) => { lagByGroup[l.group] = (lagByGroup[l.group] ?? 0) + (l.lag ?? 0) })
  const worker = ob?.worker === 'RUNNING'
  const failing = ob?.events?.filter((e: any) => e.status !== 'PUBLISHED') ?? []

  return (
    <div className="grid grid-cols-12 gap-4">
      <div className="col-span-12 grid grid-cols-2 gap-3 md:grid-cols-6">
        <Stat label="Outbox pendente" value={ob?.pending ?? '—'} tone={ob?.pending ? 'amber' : 'green'} hint={`worker ${worker ? 'rodando' : 'PARADO'}`} />
        <Stat label="Lag total" value={Object.values(lagByGroup).reduce((a, b) => a + b, 0)} tone={Object.values(lagByGroup).some(v => v > 0) ? 'amber' : 'green'} hint="soma de todos os grupos" />
        <Stat label="Mensagens na DLT" value={dlt?.filter(d => !d.reprocessed).length ?? 0} tone={dlt?.some(d => !d.reprocessed) ? 'red' : 'green'} hint={`${dlt?.length ?? 0} no total`} />
        <Stat label="Tópicos" value={k?.topics?.filter((t: any) => !t.dlt).length ?? '—'} hint="3 partições cada" />
        <Stat label="Grupos" value={k?.groups?.length ?? '—'} hint="consumer groups" />
        <Stat label="Analytics" value={k?.settings?.analyticsPaused === 'true' ? 'pausado' : 'ativo'} tone={k?.settings?.analyticsPaused === 'true' ? 'amber' : 'green'} hint={`atraso ${k?.settings?.analyticsDelayMs ?? 0} ms/msg`} />
      </div>
      {k?.error && <div className="col-span-12 rounded-xl border border-rose-400/50 bg-rose-500/10 p-3 text-rose-200">{k.error}</div>}

      <Card className="col-span-12 xl:col-span-7" title="Transactional Outbox" subtitle="Evento gravado na MESMA transação do estado; o worker publica no Kafka depois"
        right={<div className="flex gap-2">
          {worker ? <Button small variant="danger" onClick={() => act('Worker parado', () => post('/api/lab/outbox/worker/stop'))}>■ Interromper worker</Button>
            : <Button small onClick={() => act('Worker reiniciado', () => post('/api/lab/outbox/worker/start'))}>▶ Reiniciar worker</Button>}
        </div>}>
        <Table rows={ob?.events ?? []} rowClass={r => r.status === 'PENDING' ? 'bg-amber-500/10' : r.status === 'FAILED' ? 'bg-rose-500/10' : undefined} columns={[
          { key: 'created_at', label: 'Criado', render: r => <Mono>{time(r.created_at)}</Mono> },
          { key: 'event_type', label: 'Evento', render: r => <b>{r.event_type}</b> },
          { key: 'status', label: 'Status', render: r => <Status value={r.status} /> },
          { key: 'attempts', label: 'Tent.' },
          { key: 'message_key', label: 'Chave (orderId)', render: r => <Mono>{short(r.message_key)}</Mono> },
          { key: 'kafka_partition', label: 'Part./offset', render: r => r.kafka_partition != null ? <Mono>p{r.kafka_partition} · {r.kafka_offset}</Mono> : '—' },
          { key: 'last_error', label: 'Erro / próxima tentativa', render: r => r.status === 'PUBLISHED' ? <span className="text-slate-500">{time(r.published_at)}</span> : <span className="text-amber-200">{r.last_error ?? 'aguardando worker'} · {time(r.next_attempt_at)}</span> },
          { key: 'id', label: '', render: r => <Button small variant="ghost" onClick={() => act('Evento republicado', () => post(`/api/lab/outbox/${r.id}/republish`))}>republicar</Button> },
        ]} />
        {failing.length > 0 && <div className="mt-2 text-xs text-amber-200">Backoff exponencial: 0,5 s · 1 s · 2 s … até 30 s. A ordem por chave é preservada: um evento travado segura os seguintes do mesmo pedido.</div>}
      </Card>

      <Card className="col-span-12 xl:col-span-5" title="Consumer groups" subtitle="Cada grupo recebe todas as mensagens; dentro do grupo, cada partição vai para um consumidor">
        <div className="space-y-2">
          {k?.groups?.map((g: any) => (
            <div key={g.group} className="rounded-lg border border-navy-700 bg-navy-800/50 px-3 py-2">
              <div className="flex items-center justify-between">
                <span className="font-semibold text-white">{g.group}</span>
                <span className="flex items-center gap-2 text-xs">
                  <Status value={g.paused ? 'PAUSED' : g.state} />
                  <span className={cx('font-mono', (lagByGroup[g.group] ?? 0) > 0 ? 'font-bold text-amber-300' : 'text-slate-400')}>lag {lagByGroup[g.group] ?? 0}</span>
                </span>
              </div>
              <div className="text-xs text-slate-400">{GROUP_DESC[g.group]}</div>
              <div className="mt-1 space-y-0.5 font-mono text-[10.5px] text-slate-500">
                {g.members?.map((m: string) => <div key={m} className="truncate" title={m}>{m}</div>)}
              </div>
            </div>
          ))}
        </div>
        <div className="mt-3 flex flex-wrap gap-2">
          {k?.settings?.analyticsPaused === 'true'
            ? <Button small onClick={() => act('Analytics retomado', () => post('/api/lab/kafka/analytics/resume'))}>▶ Retomar analytics</Button>
            : <Button small variant="warn" onClick={() => act('Analytics pausado', () => post('/api/lab/kafka/analytics/pause'))}>⏸ Pausar analytics (gera lag)</Button>}
          <Button small variant="secondary" onClick={() => act('Reprocessamento', () => post('/api/lab/kafka/analytics/reprocess'))}>⟲ Reprocessar desde o offset 0</Button>
        </div>
      </Card>

      <Card className="col-span-12 xl:col-span-6" title="Tópicos e partições" subtitle="Mesma chave (orderId) → mesma partição → ordem garantida por pedido">
        <Table rows={k?.topics ?? []} columns={[
          { key: 'topic', label: 'Tópico', render: r => <Mono className={r.dlt ? 'text-rose-300' : ''}>{r.topic}</Mono> },
          { key: 'messages', label: 'Msgs' },
          { key: 'partitions', label: 'Offsets por partição (início → fim)', render: r => (
            <div className="flex gap-1.5">{r.partitions.map((p: any) => <Mono key={p.partition} className="rounded bg-navy-800 px-1.5">p{p.partition}: {p.begin}→{p.end}</Mono>)}</div>) },
        ]} />
        <div className="mt-3 mb-1 text-xs font-bold uppercase tracking-wider text-brand-cyan">Contadores do analytics (reconstruíveis)</div>
        <div className="flex flex-wrap gap-2">
          {k?.analytics?.map((a: any) => <span key={a.event_type} className="rounded-lg bg-navy-800 px-2 py-1 text-sm">{a.event_type} <b className="text-white">{a.total}</b></span>)}
        </div>
      </Card>

      <Card className="col-span-12 xl:col-span-6" title="Dead Letter Topic" subtitle="Mensagens que falharam 3× vão para <tópico>.DLT; corrigida a causa, reprocessamos"
        right={<div className="flex gap-2">
          <Button small variant="danger" onClick={() => act('Evento inválido publicado', () => post('/api/lab/kafka/poison'))}>☠ Publicar evento inválido</Button>
        </div>}>
        <div className="mb-2"><LedgerToggle onDone={all} /></div>
        <Table rows={dlt ?? []} empty="DLT vazia" columns={[
          { key: 'topic', label: 'Tópico', render: r => <Mono>{r.topic}#{r.partition}@{r.offset}</Mono> },
          { key: 'group', label: 'Grupo' },
          { key: 'error', label: 'Causa', render: r => <span className="text-rose-200">{r.error}</span> },
          { key: 'reprocessed', label: '', render: r => r.reprocessed ? <Status value="REPROCESSED" /> :
            <Button small onClick={() => act('Reprocessado', () => post('/api/lab/kafka/dlt/reprocess', { topic: r.topic, partition: r.partition, offset: r.offset }))}>reprocessar</Button> },
        ]} />
      </Card>

      <Card className="col-span-12 xl:col-span-6" title="Webhooks emitidos pelo PSP" subtitle="Reenviar = mesmo eventId (deve ser ignorado). Adulterar = assinatura ou valor inválidos (deve ser rejeitado).">
        <Table rows={hooks ?? []} empty="Nenhum webhook" columns={[
          { key: 'created_at', label: 'Hora', render: r => <Mono>{time(r.created_at)}</Mono> },
          { key: 'type', label: 'Tipo', render: r => <b>{r.type}</b> },
          { key: 'status', label: 'Entrega', render: r => <Status value={r.status} /> },
          { key: 'deliveries', label: 'Envios' },
          { key: 'last_http', label: 'HTTP' },
          { key: 'id', label: 'Ações', render: r => (
            <div className="flex gap-1">
              <Button small variant="ghost" onClick={() => act('Reenviado', () => post(`/api/lab/psp/webhooks/${r.id}/resend`))}>reenviar</Button>
              <Button small variant="ghost" onClick={() => act('Assinatura adulterada', () => post(`/api/lab/psp/webhooks/${r.id}/resend?tamper=signature`))}>assinatura ✗</Button>
              <Button small variant="ghost" onClick={() => act('Valor adulterado', () => post(`/api/lab/psp/webhooks/${r.id}/resend?tamper=amount`))}>valor ✗</Button>
              <Button small variant="ghost" onClick={() => act('Fora de ordem', () => post(`/api/lab/psp/webhooks/resend-all?reference=${r.reference}&reverse=true`))}>todos ↺</Button>
            </div>) },
        ]} />
      </Card>

      <Card className="col-span-12 xl:col-span-6" title="Consumo (últimas mensagens)" subtitle="At-least-once: duplicatas chegam; a tabela processed_events as descarta">
        <Table rows={k?.consumed ?? []} rowClass={r => r.result === 'DUPLICATE' ? 'bg-amber-500/5' : r.result === 'FAILED' ? 'bg-rose-500/10' : undefined} columns={[
          { key: 'consumed_at', label: 'Hora', render: r => <Mono>{time(r.consumed_at)}</Mono> },
          { key: 'consumer_group', label: 'Grupo' },
          { key: 'event_type', label: 'Evento' },
          { key: 'kafka_partition', label: 'p/offset', render: r => <Mono>p{r.kafka_partition}@{r.kafka_offset}</Mono> },
          { key: 'result', label: 'Resultado', render: r => <Status value={r.result} /> },
          { key: 'detail', label: 'Detalhe' },
        ]} />
      </Card>
      {msg && <div className="col-span-12 truncate font-mono text-xs text-slate-400">{msg}</div>}
    </div>
  )
}

function LedgerToggle({ onDone }: { onDone: () => void }) {
  const { data: s, refresh } = usePoll<Record<string, string>>('/api/lab/settings', 3000)
  return (
    <Toggle danger label="Simular falha no consumidor do ledger" checked={s?.['ledger.fail_consumer'] === 'true'}
      onChange={async v => { await put('/api/lab/settings', { 'ledger.fail_consumer': String(v) }); refresh(); onDone() }} />
  )
}
