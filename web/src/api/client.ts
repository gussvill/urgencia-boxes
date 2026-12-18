import { operations, type Error as ErrorDocument, type Operations } from './contract'

export type OperationId = keyof Operations

export interface CallOptions<K extends OperationId> {
  params?: Operations[K]['params']
  body?: Operations[K]['body']
  csrfToken?: string
  /** The same key in two calls makes the service apply the action once. */
  key?: string
}

interface Details {
  status?: number
  detail?: string
  traceId?: string
  retryAfter?: number
}

/** A call without the answer of the contract, with the code that the service gave or one that describes the failure. */
export class ServiceFailure extends Error {
  readonly status: number | undefined
  readonly detail: string | undefined
  readonly traceId: string | undefined
  /** Seconds that the service asks to wait. */
  readonly retryAfter: number | undefined
  /** The service may have applied the action: only the same key can repeat it. */
  readonly uncertain: boolean

  constructor(readonly code: string, details: Details = {}) {
    super(code)
    this.status = details.status
    this.detail = details.detail
    this.traceId = details.traceId
    this.retryAfter = details.retryAfter
    this.uncertain = details.status === undefined || details.status < 400 || details.status >= 500
  }
}

// The proxy waits 30 seconds for the application, so an action outlives that limit.
const patience = { GET: 10_000, POST: 40_000 }

export async function call<K extends OperationId>(id: K, options: CallOptions<K> = {}): Promise<Operations[K]['response']> {
  const { method, path, success, contentType, csrf } = operations[id]
  const { body, csrfToken, key } = options
  const headers: Record<string, string> = { Accept: 'application/json' }
  if (contentType) headers['Content-Type'] = contentType
  if (csrf && csrfToken) headers['X-CSRF-Token'] = csrfToken
  if (key) headers['Idempotency-Key'] = key

  const waiting = new AbortController()
  const timer = setTimeout(() => waiting.abort(), patience[method])
  try {
    const answer = await fetch(addressOf(path, options.params), {
      method,
      headers,
      body: body === undefined || body instanceof Uint8Array ? body : JSON.stringify(body),
      cache: 'no-store',
      credentials: 'same-origin',
      signal: waiting.signal,
    })
    const content = parse(await answer.text())
    if (answer.status === success && content) return content as Operations[K]['response']
    throw failureOf(answer, content)
  } catch (reason) {
    if (reason instanceof ServiceFailure) throw reason
    throw new ServiceFailure('no_answer')
  } finally {
    clearTimeout(timer)
  }
}

/** The route with each `{name}` of the path replaced by the value of the same name. */
function addressOf(path: string, params: Record<string, string> | undefined): string {
  return path.replace(/\{(\w+)\}/g, (_, name: string) => encodeURIComponent(params?.[name] ?? ''))
}

function parse(text: string): object | undefined {
  try {
    const value: unknown = JSON.parse(text)
    return typeof value === 'object' && value !== null ? value : undefined
  } catch {
    return undefined
  }
}

function failureOf(answer: Response, content: object | undefined): ServiceFailure {
  const { status } = answer
  if (status < 400) return new ServiceFailure('unreadable_answer', { status })
  const { code, message, traceId, retryAfterSeconds } = (content ?? {}) as Partial<ErrorDocument> & { retryAfterSeconds?: number }
  const wait = Number(answer.headers.get('Retry-After') ?? retryAfterSeconds ?? NaN)
  return new ServiceFailure(code ?? `http_${status}`, {
    status,
    detail: message,
    traceId,
    retryAfter: Number.isFinite(wait) ? wait : undefined,
  })
}
