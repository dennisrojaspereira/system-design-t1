// Cliente fino da API. Tudo o que a interface mostra vem do backend real.
export class ApiError extends Error {
  constructor(public status: number, public body: any) {
    super(body?.message ?? `HTTP ${status}`)
  }
}

export interface RawResponse<T = any> {
  status: number
  headers: Headers
  body: T
}

export async function raw<T = any>(path: string, init: RequestInit = {}): Promise<RawResponse<T>> {
  const res = await fetch(path, {
    ...init,
    headers: { 'Content-Type': 'application/json', ...(init.headers ?? {}) },
  })
  const text = await res.text()
  let body: any = null
  try { body = text ? JSON.parse(text) : null } catch { body = text }
  return { status: res.status, headers: res.headers, body }
}

export async function get<T = any>(path: string): Promise<T> {
  const r = await raw<T>(path)
  if (r.status >= 400) throw new ApiError(r.status, r.body)
  return r.body
}

export async function post<T = any>(path: string, body?: unknown, headers?: Record<string, string>): Promise<T> {
  const r = await raw<T>(path, { method: 'POST', body: body === undefined ? undefined : JSON.stringify(body), headers })
  if (r.status >= 400) throw new ApiError(r.status, r.body)
  return r.body
}

export async function put<T = any>(path: string, body: unknown): Promise<T> {
  const r = await raw<T>(path, { method: 'PUT', body: JSON.stringify(body) })
  if (r.status >= 400) throw new ApiError(r.status, r.body)
  return r.body
}

export const uid = () => crypto.randomUUID().slice(0, 8)

// ---------- tipos ----------
export interface Product { sku: string; name: string; price_cents: number; available: number; version: number; active_reservations: number }
export interface Wallet { customer_id: string; name: string; balance_cents: number; held_cents: number; available_cents: number }
export interface OrderRow {
  id: string; customer_id: string; sku: string; amount_cents: number; status: string; cancel_reason?: string
  saga_mode: string; checkout_version: string; correlation_id: string; created_at: string; intent_id?: string
  payment_status?: string; psp_charge_id?: string; psp_provider?: string | null; attempts: number; reservation_status?: string
  reservation_expires_at?: string; saga_status?: string; saga_step?: string
}
export interface Overview {
  products: Product[]; wallets: Wallet[]; settings: Record<string, string>
  outbox: { pending: number; worker: string }; orders: OrderRow[]; psp: Record<string, any>
}
export interface TimelineEvent {
  id: number; at: string; type: string; component: string; flow?: string; title: string; detail?: string
  level: string; correlationId?: string; orderId?: string; paymentAttemptId?: string; eventId?: string; customerId?: string
}
