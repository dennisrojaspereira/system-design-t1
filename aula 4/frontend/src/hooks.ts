import { useCallback, useEffect, useRef, useState } from 'react'
import { get, type TimelineEvent } from './api'

/** Busca periódica. Retorna dados, erro e um refresh manual. */
export function usePoll<T>(path: string | null, ms: number, deps: unknown[] = []) {
  const [data, setData] = useState<T | null>(null)
  const [error, setError] = useState<string | null>(null)
  const alive = useRef(true)
  const load = useCallback(async () => {
    if (!path) return
    try {
      const d = await get<T>(path)
      if (alive.current) { setData(d); setError(null) }
    } catch (e: any) {
      if (alive.current) setError(e.message ?? String(e))
    }
  }, [path])
  useEffect(() => {
    alive.current = true
    load()
    const t = setInterval(load, ms)
    return () => { alive.current = false; clearInterval(t) }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [load, ms, ...deps])
  return { data, error, refresh: load }
}

/** Linha do tempo em tempo real via SSE, com carga inicial do histórico. */
export function useTimeline(onEvent: (e: TimelineEvent) => void, onReset: () => void) {
  const [events, setEvents] = useState<TimelineEvent[]>([])
  const [connected, setConnected] = useState(false)
  const cb = useRef({ onEvent, onReset })
  cb.current = { onEvent, onReset }

  useEffect(() => {
    let es: EventSource | null = null
    let stop = false
    get<TimelineEvent[]>('/api/lab/timeline?limit=200').then(l => setEvents(l)).catch(() => {})
    const connect = () => {
      if (stop) return
      es = new EventSource('/api/lab/stream')
      es.addEventListener('hello', () => setConnected(true))
      es.addEventListener('timeline', (m: MessageEvent) => {
        const ev = JSON.parse(m.data) as TimelineEvent
        setEvents(prev => (prev.some(p => p.id === ev.id) ? prev : [ev, ...prev].slice(0, 500)))
        cb.current.onEvent(ev)
      })
      es.addEventListener('reset', () => {
        get<TimelineEvent[]>('/api/lab/timeline?limit=200').then(l => setEvents(l)).catch(() => setEvents([]))
        cb.current.onReset()
      })
      es.onerror = () => {
        setConnected(false)
        es?.close()
        setTimeout(connect, 2000)
      }
    }
    connect()
    return () => { stop = true; es?.close() }
  }, [])
  return { events, connected, clear: () => setEvents([]) }
}
