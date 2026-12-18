import { vi } from 'vitest'
import { find, type Operation } from '../../scripts/contract.ts'
import type { Alerts, Evidence, History, Operations, Queue } from '../../src/api/contract'
import { contract, violation } from './contract'

export type OperationId = keyof Operations

/** A request as the service receives it. */
export interface Received {
  runId: string | undefined
  /** The operation or the case that the path names. */
  target: string | undefined
  body: unknown
  key: string | null
  csrfToken: string | null
}

export interface Answer {
  status: number
  body: unknown
  headers?: Record<string, string>
}

type Handler = (request: Received) => Answer | Promise<Answer>

/** What the service would answer to the reads of a run. A test replaces it to move the shift. */
export interface Shift {
  queue: Queue
  alerts: Alerts
  history: History
}

export const answer = (status: number, body: unknown, headers?: Record<string, string>): Answer => ({ status, body, headers })
export const refusal = (status: number, code: string, more: { message?: string; traceId?: string } = {}): Answer =>
  answer(status, { code, ...more })

/** The service did its work, if any, and the browser lost the answer. */
export class LostAnswer extends Error {}

const problems: string[] = []

/** Requests or answers outside the contract. Read after every test, because the console handles them as failures. */
export function takeProblems(): string[] {
  return problems.splice(0)
}

/** Plain labels the fake service hands out as the CSRF value of a page. Tests compare them as they are. */
export const csrfMark = { session: 'csrf-of-the-session', opening: 'csrf-to-open', renewed: 'csrf-renewed' }

/**
 * Replaces `fetch`, the only boundary with the service. It checks every request and every answer against the contract
 * and has no rules of its own: each test states what the service answers.
 */
export class Service {
  readonly received: { operation: OperationId; request: Received }[] = []
  readonly evidence = new Map<string, Evidence>()
  csrfToken = csrfMark.session
  private readonly handlers = new Map<OperationId, Handler>()

  constructor(public shift: Shift | undefined) {
    vi.stubGlobal('fetch', (path: string, init: RequestInit) => this.fetch(path, init))
    this.on('getBootstrap', () =>
      answer(200, this.shift
        ? { csrfToken: this.csrfToken, runId: this.shift.queue.runId, revision: this.shift.queue.revision }
        : { csrfToken: csrfMark.opening }))
    this.on('readQueue', () => this.read((shift) => shift.queue))
    this.on('readAlerts', () => this.read((shift) => shift.alerts))
    this.on('readHistory', () => this.read((shift) => shift.history))
    this.on('readEvidence', ({ runId }) => {
      const evidence = this.evidence.get(runId ?? '')
      return evidence ? answer(200, evidence) : refusal(404, 'run_not_found')
    })
  }

  on(operation: OperationId, handler: Handler): void {
    this.handlers.set(operation, handler)
  }

  /** Prepares the next answer of an operation and keeps it on the way until the returned function is called. */
  hold(operation: OperationId): () => void {
    const handler = this.handlers.get(operation)
    if (!handler) throw new Error(`No answer for ${operation}`)
    let release = () => {}
    const released = new Promise<void>((resolve) => { release = resolve })
    this.on(operation, async (request) => {
      this.on(operation, handler)
      const ready = await handler(request)
      await released
      return ready
    })
    return release
  }

  requests(operation: OperationId): Received[] {
    return this.received.filter((call) => call.operation === operation).map((call) => call.request)
  }

  private read(part: (shift: Shift) => unknown): Answer {
    return this.shift ? answer(200, part(this.shift)) : refusal(401, 'session_required')
  }

  private async fetch(path: string, init: RequestInit): Promise<Response> {
    const { id, operation, runId, target } = match(path, init.method ?? 'GET')
    const headers = new Headers(init.headers)
    const request: Received = {
      runId,
      target,
      body: typeof init.body === 'string' ? JSON.parse(init.body) as unknown : init.body,
      key: headers.get('Idempotency-Key'),
      csrfToken: headers.get('X-CSRF-Token'),
    }
    this.received.push({ operation: id, request })
    const parameters = (operation.parameters ?? []).map(({ $ref }) => $ref.split('/').at(-1))
    if (parameters.includes('IdempotencyKey') && !request.key) problems.push(`${id} without Idempotency-Key`)
    if (parameters.includes('Csrf') && !request.csrfToken) problems.push(`${id} without X-CSRF-Token`)
    const [mediaType, content] = Object.entries(operation.requestBody?.content ?? {})[0] ?? []
    if (mediaType && headers.get('Content-Type') !== mediaType) problems.push(`${id} with ${headers.get('Content-Type')}`)
    if (mediaType === 'application/json' && content) {
      const reason = violation(content.schema, request.body)
      if (reason) problems.push(`${id} request: ${reason}`)
    }
    const handler = this.handlers.get(id)
    if (!handler) problems.push(`The test has no answer for ${id}`)
    try {
      const reply = await handler?.(request) ?? refusal(503, 'storage_unavailable')
      check(id, operation, reply)
      return new Response(JSON.stringify(reply.body), {
        status: reply.status,
        headers: { 'Content-Type': 'application/json', ...reply.headers },
      })
    } catch (error) {
      if (error instanceof LostAnswer) throw new TypeError('Failed to fetch', { cause: error })
      problems.push(String(error))
      throw error
    }
  }
}

const templates: [RegExp, string][] = [
  [/^\/api\/v1\/runs\/([^/]+)\/evidence$/, '/api/v1/runs/{runId}/evidence'],
  [/^\/api\/v1\/dispatches\/([^/]+)$/, '/api/v1/dispatches/{operationId}'],
  [/^\/api\/v1\/cases\/([^/]+)$/, '/api/v1/cases/{caseId}'],
]

function match(path: string, method: string): { id: OperationId; operation: Operation; runId: string | undefined; target: string | undefined } {
  const found = templates.map(([pattern, template]) => ({ value: pattern.exec(path)?.[1], template })).find(({ value }) => value)
  const operation = contract.paths[found?.template ?? path]?.[method.toLowerCase() as 'get' | 'post']
  if (!operation) {
    problems.push(`${method} ${path} is not in the contract`)
    throw new TypeError('Failed to fetch')
  }
  const target = found ? decodeURIComponent(found.value ?? '') : undefined
  return { id: operation.operationId as OperationId, operation, runId: found?.template.includes('{runId}') ? target : undefined, target }
}

function check(id: OperationId, operation: Operation, reply: Answer): void {
  // The proxy can answer 502 or 504 with the same error document in any operation.
  const declared = operation.responses[reply.status] ?? ([502, 504].includes(reply.status) ? operation.responses['503'] : undefined)
  const named = declared?.$ref ? contract.components.responses[declared.$ref.split('/').at(-1) ?? ''] : declared
  const schema = named?.content?.['application/json']?.schema
  const reason = schema ? violation(schema, reply.body) : `status ${reply.status} is not declared`
  if (reason) problems.push(`${id} answer: ${reason}`)
}

/** The documented answer of an operation, as the contract shows it. */
export function example<K extends OperationId>(id: K, name?: string): Operations[K]['response'] {
  const { operation } = find(contract, id)
  const reply = Object.entries(operation.responses).find(([status]) => status.startsWith('2'))?.[1]
  const media = reply?.content?.['application/json']
  const value = name ? media?.examples?.[name]?.value : media?.example
  if (value === undefined) throw new Error(`The contract has no example of ${id}`)
  return structuredClone(value) as Operations[K]['response']
}

/** The queue, the alerts and the history that the contract shows for the isolated example. */
export function documentedShift(): Shift {
  return { queue: example('readQueue'), alerts: example('readAlerts', 'atraso'), history: example('readHistory') }
}
