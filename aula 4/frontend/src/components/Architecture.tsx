import { useEffect, useState } from 'react'
import type { TimelineEvent } from '../api'
import { cx } from './ui'

/** Componentes do monólito modular + fronteiras externas. Acendem conforme os eventos REAIS da linha do tempo. */
const NODES: Record<string, { x: number; y: number; label: string; sub: string; external?: boolean; kind?: 'db' | 'queue' }> = {
  checkout: { x: 40, y: 30, label: 'Checkout', sub: 'orders · saga' },
  inventory: { x: 40, y: 175, label: 'Inventory', sub: 'reserva · TTL' },
  payments: { x: 290, y: 175, label: 'Payments', sub: 'intent · webhook' },
  acl: { x: 560, y: 175, label: 'ACL', sub: 'tradução de contratos' },
  psp: { x: 800, y: 175, label: 'PSPs', sub: 'PayFlow · NovaPay', external: true },
  flagsmith: { x: 800, y: 30, label: 'Flagsmith', sub: 'psp_provider · rollout %', external: true },
  postgres: { x: 165, y: 320, label: 'PostgreSQL', sub: 'techshop', kind: 'db' },
  outbox: { x: 290, y: 30, label: 'Outbox', sub: 'worker', kind: 'db' },
  kafka: { x: 560, y: 30, label: 'Kafka', sub: '7 tópicos · DLT', kind: 'queue' },
  ledger: { x: 560, y: 320, label: 'Ledger', sub: 'wallet · partidas dobradas' },
  reconciliation: { x: 410, y: 420, label: 'Reconciliation', sub: 'PSP × ledger' },
}
const W = 190, H = 70

const EDGES: [string, string][] = [
  ['checkout', 'inventory'], ['checkout', 'payments'], ['checkout', 'postgres'], ['checkout', 'outbox'],
  ['inventory', 'postgres'], ['payments', 'postgres'], ['payments', 'acl'], ['acl', 'psp'], ['acl', 'flagsmith'], ['payments', 'outbox'],
  ['outbox', 'kafka'], ['postgres', 'outbox'], ['kafka', 'ledger'], ['kafka', 'inventory'], ['kafka', 'payments'],
  ['kafka', 'checkout'], ['ledger', 'postgres'], ['payments', 'ledger'], ['reconciliation', 'acl'], ['reconciliation', 'payments'],
]

const COMPONENT_ALIAS: Record<string, string> = { wallet: 'ledger' }

const LEVEL_COLOR: Record<string, string> = { info: '#22d3ee', success: '#2ee6a6', warn: '#fbbf24', error: '#fb7185' }

export default function Architecture({ last }: { last: TimelineEvent | null }) {
  const [active, setActive] = useState<Record<string, { at: number; color: string }>>({})
  const [edges, setEdges] = useState<Record<string, { at: number; color: string }>>({})
  const [, tick] = useState(0)

  useEffect(() => {
    if (!last) return
    const now = Date.now()
    const color = LEVEL_COLOR[last.level] ?? LEVEL_COLOR.info
    const path = (last.flow ?? last.component).split('>').map(p => COMPONENT_ALIAS[p] ?? p)
    setActive(a => {
      const n = { ...a }
      path.forEach(p => { if (NODES[p]) n[p] = { at: now, color } })
      return n
    })
    setEdges(e => {
      const n = { ...e }
      for (let i = 0; i < path.length - 1; i++) n[key(path[i], path[i + 1])] = { at: now, color }
      return n
    })
  }, [last])

  useEffect(() => {
    const t = setInterval(() => tick(x => x + 1), 250)
    return () => clearInterval(t)
  }, [])

  const now = Date.now()
  const lit = (at?: number) => (at ? Math.max(0, 1 - (now - at) / 2200) : 0)

  return (
    <svg viewBox="0 0 1010 510" className="h-full w-full">
      <defs>
        <filter id="glow" x="-50%" y="-50%" width="200%" height="200%">
          <feGaussianBlur stdDeviation="6" result="b" />
          <feMerge><feMergeNode in="b" /><feMergeNode in="SourceGraphic" /></feMerge>
        </filter>
      </defs>
      {/* fronteira do monólito */}
      <rect x="20" y="10" width="760" height="400" rx="18" fill="none" stroke="#234181" strokeDasharray="6 6" />
      <text x="34" y="404" fill="#4f6aa8" fontSize="12" fontWeight="600">TechShop · monólito modular · uma transação local por vez</text>
      <rect x="788" y="15" width="210" height="245" rx="16" fill="none" stroke="#7c3aed55" strokeDasharray="4 4" />
      <text x="800" y="278" fill="#7c3aed" fontSize="11" fontWeight="600">serviços externos</text>

      {EDGES.map(([a, b]) => {
        const A = NODES[a], B = NODES[b]
        const e = edges[key(a, b)]
        const l = lit(e?.at)
        return (
          <line key={a + b} x1={A.x + W / 2} y1={A.y + H / 2} x2={B.x + W / 2} y2={B.y + H / 2}
            stroke={l > 0 ? e.color : '#1d3566'} strokeWidth={l > 0 ? 3 : 1.5} opacity={l > 0 ? 0.4 + l * 0.6 : 0.8}
            className={cx(l > 0 && 'edge-active')} />
        )
      })}
      {Object.entries(NODES).map(([id, n]) => {
        const a = active[id]
        const l = lit(a?.at)
        const stroke = l > 0 ? a.color : n.external ? '#7c3aed' : '#2a4a8c'
        return (
          <g key={id} filter={l > 0.2 ? 'url(#glow)' : undefined}>
            <rect x={n.x} y={n.y} width={W} height={H} rx={n.kind === 'db' ? 22 : 12}
              fill={l > 0 ? '#0f2a55' : '#0c1c3d'} stroke={stroke} strokeWidth={l > 0 ? 3 : 1.5}
              strokeDasharray={n.external ? '6 4' : undefined} />
            {l > 0 && <rect x={n.x} y={n.y} width={W} height={H} rx={n.kind === 'db' ? 22 : 12} fill={a.color} opacity={l * 0.18} />}
            <text x={n.x + W / 2} y={n.y + 30} textAnchor="middle" fill="#fff" fontSize="18" fontWeight="700">{n.label}</text>
            <text x={n.x + W / 2} y={n.y + 52} textAnchor="middle" fill="#8ea7d8" fontSize="12">{n.sub}</text>
          </g>
        )
      })}
    </svg>
  )
}

function key(a: string, b: string) {
  return [a, b].sort().join('|')
}
