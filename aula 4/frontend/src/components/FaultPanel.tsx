import { useState, type ReactNode } from 'react'
import { post, put, type Overview } from '../api'
import { Button, Card, Select, Toggle, cx } from './ui'

/** Painel de controle de falhas: tudo aqui altera o comportamento real do backend e do fake-psp. */
export default function FaultPanel({ overview, refresh, onReset }: { overview: Overview | null; refresh: () => void; onReset: () => void }) {
  const s = overview?.settings ?? {}
  const psp = overview?.psp ?? {}
  const [msg, setMsg] = useState<string | null>(null)

  async function setLab(k: string, v: string) {
    await put('/api/lab/settings', { [k]: v })
    refresh()
  }
  async function setPsp(changes: Record<string, unknown>) {
    await put('/api/lab/psp', changes)
    refresh()
  }
  async function act(label: string, path: string) {
    setMsg(`${label}…`)
    try {
      const r = await post(path)
      setMsg(`${label}: ${JSON.stringify(r).slice(0, 140)}`)
    } catch (e: any) {
      setMsg(`${label} falhou: ${e.message}`)
    }
    refresh()
  }

  const worker = s['outbox.worker'] === 'RUNNING'
  return (
    <Card title="Painel de controle de falhas" subtitle="Somente no ambiente local de demonstração (techshop.lab.enabled)"
      right={<Button variant="danger" small onClick={async () => { if (confirm('Resetar todos os dados do laboratório?')) { await post('/api/lab/reset'); onReset(); refresh() } }}>⟲ Resetar laboratório</Button>}>
      <div className="grid grid-cols-1 gap-x-6 gap-y-1 md:grid-cols-3">
        <Group title="Fake PSP — cobrança">
          <Select label="Comportamento" value={String(psp.chargeMode ?? 'APPROVE')} onChange={v => setPsp({ chargeMode: v })}
            options={[
              { value: 'APPROVE', label: 'Aprovar' }, { value: 'DROP', label: 'Ativar timeout (cobra e perde a resposta)' },
              { value: 'DELAY', label: 'Atrasar resposta' }, { value: 'DECLINE', label: 'Recusar' },
              { value: 'UNAVAILABLE', label: 'Indisponível (503)' },
            ]} />
          <Toggle label="Só na próxima chamada" checked={!!psp.chargeModeOnce} onChange={v => setPsp({ chargeModeOnce: v })} />
          <Select label="Atraso (DELAY)" value={String(psp.delayMs ?? 3500)} onChange={v => setPsp({ delayMs: v })}
            options={[{ value: '1200', label: '1,2 s (abaixo do timeout)' }, { value: '3500', label: '3,5 s (acima do timeout)' }]} />
          <Select label="Timeout do cliente PSP" value={s['psp.timeout_ms'] ?? '2000'} onChange={v => setLab('psp.timeout_ms', v)}
            options={[{ value: '1000', label: '1 s' }, { value: '2000', label: '2 s' }, { value: '5000', label: '5 s' }]} />
        </Group>
        <Group title="Fake PSP — webhook e estorno">
          <Select label="Webhook" value={String(psp.webhookMode ?? 'NORMAL')} onChange={v => setPsp({ webhookMode: v })}
            options={[
              { value: 'NORMAL', label: 'Normal' }, { value: 'DUPLICATE', label: 'Duplicar webhook' }, { value: 'DROP', label: 'Descartar webhook' },
              { value: 'OUT_OF_ORDER', label: 'Fora de ordem' }, { value: 'DELAY', label: 'Atrasar (8 s)' },
            ]} />
          <Select label="Atraso do webhook" value={String(psp.webhookDelayMs ?? 600)} onChange={v => setPsp({ webhookDelayMs: v })}
            options={[{ value: '600', label: '0,6 s' }, { value: '3000', label: '3 s (depois do timeout)' }]} />
          <Select label="Estorno" value={String(psp.refundMode ?? 'APPROVE')} onChange={v => setPsp({ refundMode: v })}
            options={[{ value: 'APPROVE', label: 'Aprovar' }, { value: 'TIMEOUT', label: 'Timeout (estorna e perde a resposta)' }, { value: 'UNAVAILABLE', label: 'Indisponível' }]} />
          <Toggle label="Estorno: só na próxima" checked={!!psp.refundModeOnce} onChange={v => setPsp({ refundModeOnce: v })} />
        </Group>
        <Group title="Consistência e concorrência">
          <Select label="Estoque" value={s['inventory.strategy'] ?? 'ATOMIC'} onChange={v => setLab('inventory.strategy', v)}
            options={[
              { value: 'NAIVE', label: 'SELECT + UPDATE (vulnerável)' }, { value: 'ATOMIC', label: 'UPDATE condicional' },
              { value: 'OPTIMISTIC', label: 'Lock otimista (@Version)' }, { value: 'PESSIMISTIC', label: 'Lock pessimista (FOR UPDATE)' },
            ]} />
          <Toggle label={<>Idempotência {s['idempotency.enabled'] === 'false' && <b className="text-rose-300">(DESLIGADA — modo didático)</b>}</>}
            checked={s['idempotency.enabled'] !== 'false'} onChange={v => setLab('idempotency.enabled', String(v))} />
          <Select label="TTL da reserva" value={s['reservation.ttl_seconds'] ?? '600'} onChange={v => setLab('reservation.ttl_seconds', v)}
            options={[{ value: '600', label: '10 minutos' }, { value: '10', label: '10 segundos (demo)' }, { value: '30', label: '30 segundos' }]} />
          <Toggle label="Reconciliação automática (5 s)" checked={s['reconciliation.auto'] === 'true'} onChange={v => setLab('reconciliation.auto', String(v))} />
        </Group>
        <Group title="Eventos (Outbox × dual write)">
          <div className="flex items-center justify-between py-1">
            <span className="text-sm">Worker da outbox <b className={worker ? 'text-emerald-300' : 'text-rose-300'}>{worker ? 'rodando' : 'parado'}</b>
              <span className="ml-1 text-xs text-slate-400">({overview?.outbox.pending ?? 0} pendentes)</span></span>
            {worker
              ? <Button small variant="danger" onClick={() => act('Interromper worker', '/api/lab/outbox/worker/stop')}>Interromper</Button>
              : <Button small onClick={() => act('Reiniciar worker', '/api/lab/outbox/worker/start')}>Reiniciar</Button>}
          </div>
          <Select label="Publicação" value={s['events.mode'] ?? 'OUTBOX'} onChange={v => setLab('events.mode', v)}
            options={[{ value: 'OUTBOX', label: 'Transactional Outbox' }, { value: 'DUAL_WRITE', label: 'Dual write (commit + Kafka)' }]} />
          <Toggle danger label="Queda após o commit (dual write)" checked={s['dualwrite.crash_after_commit'] === 'true'} onChange={v => setLab('dualwrite.crash_after_commit', String(v))} />
          <Toggle danger label="Kafka falha na publicação (outbox)" checked={s['outbox.fail_publish'] === 'true'} onChange={v => setLab('outbox.fail_publish', String(v))} />
        </Group>
        <Group title="Saga e consumidores">
          <Toggle danger label="Orquestrador cai após reservar" checked={s['saga.crash_after_reserve'] === 'true'} onChange={v => setLab('saga.crash_after_reserve', String(v))} />
          <Toggle danger label="Consumidor do ledger falhando" checked={s['ledger.fail_consumer'] === 'true'} onChange={v => setLab('ledger.fail_consumer', String(v))} />
          <Select label="Analytics (lag)" value={s['analytics.delay_ms'] ?? '0'} onChange={v => setLab('analytics.delay_ms', v)}
            options={[{ value: '0', label: 'rápido' }, { value: '1500', label: '1,5 s por mensagem' }, { value: '4000', label: '4 s por mensagem' }]} />
        </Group>
        <Group title="Ações">
          <div className="grid grid-cols-2 gap-2 pt-1">
            <Button small variant="secondary" onClick={() => act('Retomar sagas', '/api/lab/sagas/recover')}>▶ Retomar sagas</Button>
            <Button small variant="secondary" onClick={() => act('Reconciliação', '/api/finance/reconcile')}>⚖ Rodar reconciliação</Button>
            <Button small variant="secondary" onClick={() => act('Expirar reservas', '/api/lab/reservations/expire')}>⏳ Expirar reservas</Button>
            <Button small variant="secondary" onClick={() => act('Mensagem envenenada', '/api/lab/kafka/poison')}>☠ Evento inválido</Button>
          </div>
        </Group>
      </div>
      {msg && <div className="mt-2 truncate rounded bg-navy-950/60 px-2 py-1 font-mono text-[11px] text-slate-400">{msg}</div>}
    </Card>
  )
}

function Group({ title, children }: { title: string; children: ReactNode }) {
  return (
    <div className={cx('border-t border-navy-700/60 pt-2')}>
      <div className="mb-1 text-[11px] font-bold uppercase tracking-wider text-brand-cyan">{title}</div>
      {children}
    </div>
  )
}
