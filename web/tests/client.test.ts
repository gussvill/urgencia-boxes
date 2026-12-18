import { describe, expect, it, vi } from 'vitest'
import { call, ServiceFailure } from '../src/api/client'

async function failureOf(pending: Promise<unknown>): Promise<ServiceFailure> {
  const reason: unknown = await pending.then(() => undefined, (error: unknown) => error)
  if (!(reason instanceof ServiceFailure)) throw new Error('The call did not fail as expected')
  return reason
}

const respond = (body: string, init: ResponseInit) => vi.stubGlobal('fetch', vi.fn(() => Promise.resolve(new Response(body, init))))
const advance = () => call('advanceClock', { body: { seconds: 1 }, csrfToken: 'csrf', key: 'key-1' })

describe('the client of the service', () => {
  it('sends the route, the headers and the body of the contract from the same origin', async () => {
    const fetch = vi.fn<(path: string, init: RequestInit) => Promise<Response>>(() =>
      Promise.resolve(new Response('{"revision":2,"now":"2026-12-16T11:00:01-03:00"}')))
    vi.stubGlobal('fetch', fetch)
    expect(await advance()).toEqual({ revision: 2, now: '2026-12-16T11:00:01-03:00' })
    const [path, init] = fetch.mock.calls[0] ?? []
    expect(path).toBe('/api/v1/clock/advance')
    expect(init).toMatchObject({ method: 'POST', body: '{"seconds":1}', cache: 'no-store' })
    expect(init?.credentials).toBe('same-origin')
    expect(Object.fromEntries(new Headers(init?.headers))).toEqual({
      accept: 'application/json', 'content-type': 'application/json', 'x-csrf-token': 'csrf', 'idempotency-key': 'key-1',
    })
  })

  it('writes the run in the path', async () => {
    respond('{}', { status: 200 })
    await call('readEvidence', { params: { runId: 'run-7' } })
    expect(vi.mocked(fetch).mock.calls[0]?.[0]).toBe('/api/v1/runs/run-7/evidence')
  })

  it('writes the operation in the path', async () => {
    respond('{}', { status: 200 })
    await call('readDispatch', { params: { operationId: 'op-21' } })
    expect(vi.mocked(fetch).mock.calls[0]?.[0]).toBe('/api/v1/dispatches/op-21')
  })

  it('writes the case in the path', async () => {
    respond('{"runId":"run-9"}', { status: 202 })
    await call('runCase', { params: { caseId: 'CA5' }, body: {}, csrfToken: 'csrf', key: 'key-3' })
    expect(vi.mocked(fetch).mock.calls[0]?.[0]).toBe('/api/v1/cases/CA5')
  })

  it('takes the wait of a refusal from its document when the header is missing', async () => {
    respond('{"code":"probe_not_due","retryAfterSeconds":17}', { status: 409 })
    const failure = await failureOf(call('controlDispatch', { body: { action: 'reconcile' }, csrfToken: 'csrf', key: 'key-2' }))
    expect(failure).toMatchObject({ status: 409, code: 'probe_not_due', retryAfter: 17, uncertain: false })
  })

  it('reads the code, the message, the reference and the wait of a refusal', async () => {
    respond('{"code":"write_quota","message":"Demasiadas acciones","traceId":"trace-1"}', { status: 429, headers: { 'Retry-After': '30' } })
    const failure = await failureOf(advance())
    expect(failure).toMatchObject({ status: 429, code: 'write_quota', detail: 'Demasiadas acciones', traceId: 'trace-1', retryAfter: 30, uncertain: false })
  })

  it.each([
    ['an error without the document of the contract', '<html>', 400, 'http_400', false],
    ['a failure of the proxy', '{"code":"service_unavailable"}', 504, 'service_unavailable', true],
    ['a success that cannot be read', '<html>', 200, 'unreadable_answer', true],
  ])('describes %s', async (_, body, status, code, uncertain) => {
    respond(body, { status })
    expect(await failureOf(advance())).toMatchObject({ status, code, uncertain })
  })

  it('does not know the result when there is no answer', async () => {
    vi.stubGlobal('fetch', () => Promise.reject(new TypeError('Failed to fetch')))
    expect(await failureOf(advance())).toMatchObject({ status: undefined, code: 'no_answer', uncertain: true })
  })

  it.each([['readQueue', 10_000], ['advanceClock', 40_000]] as const)('stops waiting for %s after its limit', async (operation, limit) => {
    vi.useFakeTimers()
    vi.stubGlobal('fetch', (_: string, init: RequestInit) => new Promise((_resolve, reject) => {
      init.signal?.addEventListener('abort', () => reject(new DOMException('Aborted', 'AbortError')))
    }))
    const settled = vi.fn()
    const pending = operation === 'readQueue' ? call('readQueue') : advance()
    void pending.catch(settled)
    await vi.advanceTimersByTimeAsync(limit - 1)
    expect(settled).not.toHaveBeenCalled()
    await vi.advanceTimersByTimeAsync(1)
    expect(await failureOf(pending)).toMatchObject({ code: 'no_answer', uncertain: true })
  })
})
