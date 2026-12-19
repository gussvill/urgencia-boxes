/**
 * Distributed faults over a whole isolated stack of the product (qa/isolated/distributed.py starts it): real restarts
 * of Urgencia, Asignaciones and PostgreSQL, a cut from Asignaciones, two sessions side by side, a phone, the protection
 * of the bed system, the two hours of outage of D1 and a stop and start of the whole stack. The cases share the stack
 * one after another, and each one leaves it answering. Every patient is fictitious.
 */

import assert from 'node:assert/strict'
import { randomBytes } from 'node:crypto'
import { readFile } from 'node:fs/promises'
import { after, before, describe, it } from 'node:test'
import { setTimeout as pause } from 'node:timers/promises'
import { address, launchBrowser } from './product.mjs'
import { compose, contextOn, desktop, dev, exchange, healthy, phone, stacks, started } from './isolated.mjs'
import {
  alerts, button, evidenceOf, eventually, factOf, factsOf, goTo, importFile, openShift, openTool, record, rows, seen, text,
} from './screen.mjs'

const slow = 90_000
const titles = {
  CA1: 'CA1 · Orden de la cola',
  CA2: 'CA2 · Escalada por espera',
  CA3: 'CA3 · Evento repetido',
  CA4: 'CA4 · Alta antes del triage',
  CA5: 'CA5 · Camas con fallos transitorios',
  CA6: 'CA6 · Camas sin conexión',
}
const at = (time) => `2026-12-16T${time}:00-03:00`
const seconds = (wire) => Date.parse(wire) / 1000
const key = () => `qa-${randomBytes(8).toString('hex')}`
// The headers that tell when an answer was sent: two answers a moment apart may differ in them and still be alike.
const instants = new Set(['date', 'expires', 'last-modified', 'age'])
/** An answer as a client can tell it from another one: its status, its body and its headers, but not its instant. */
const timeless = ({ status, body, headers }) => ({
  status,
  body,
  headers: Object.fromEntries(Object.entries(headers).filter(([name]) => !instants.has(name))),
  names: Object.keys(headers).sort(),
})

/**
 * The oracle of D1: between the two readings the clock of the shift and the wait of PAC-103 moved exactly 7200 s.
 * It is also applied to a shift whose clock moved 10800 s, where it must fail.
 */
export function twoHoursApart(first, second) {
  const wait = (queue) => queue.items.find((item) => item.patientId === 'PAC-103')?.waitSeconds
  assert.equal(seconds(second.simulatedAt) - seconds(first.simulatedAt), 7200, 'the clock did not move exactly 7200 s')
  assert.equal(wait(second) - wait(first), 7200, 'the wait of PAC-103 did not grow exactly 7200 s')
}

describe('Distributed faults over an isolated stack', () => {
  const stack = Object.values(stacks())[0]
  let browser
  const contexts = []

  before(async () => { browser = await launchBrowser() }, { timeout: 60_000 })
  after(async () => { await browser?.close() }, { timeout: 60_000 })

  async function context(options = desktop) {
    const opened = await contextOn(browser, stack, options)
    contexts.push(opened)
    return opened
  }

  /**
   * The service as the page of a context sees it: the cookie of the context and the token its session gives back. The
   * requests go to the port of the stack: a request context of the browser would go to 127.0.0.1:8080 itself.
   */
  async function api(where) {
    const call = async (method, route, data, headers = {}) => {
      const jar = (await where.cookies(address)).filter((cookie) => cookie.name === 'URGENCY_SESSION')
      const sent = { ...headers, ...(jar.length ? { cookie: jar.map((cookie) => `${cookie.name}=${cookie.value}`).join('; ') } : {}) }
      const answer = await exchange(stack, method, `/api/v1/${route}`, { body: data, headers: sent })
      return { status: answer.status, body: answer.document, headers: answer.headers }
    }
    const token = async () => (await call('GET', 'bootstrap')).body.csrfToken
    const client = {
      /** Reads a route given by its segments. Each one is encoded, so a value never changes the route around it. */
      get: (...segments) => call('GET', segments.map(encodeURIComponent).join('/')),
      async read(route) {
        const answer = await call('GET', route)
        assert.equal(answer.status, 200, `GET ${route} answered ${answer.status}`)
        return answer.body
      },
      async post(route, data, idempotencyKey = key()) {
        return call('POST', route, data, { Origin: address, 'X-CSRF-Token': await token(), 'Idempotency-Key': idempotencyKey })
      },
      async open() {
        const answer = await call('POST', 'sessions', {}, { Origin: address, 'X-CSRF-Token': await token() })
        assert.equal(answer.status, 201, `opening a session answered ${answer.status}`)
        const value = /(?:^|\n)URGENCY_SESSION=([^;]+)/.exec([answer.headers['set-cookie']].flat().join('\n'))?.[1]
        assert.ok(value, 'the opening set no session cookie')
        await where.addCookies([{ name: 'URGENCY_SESSION', value, url: address, httpOnly: true, sameSite: 'Strict' }])
        return answer.body.runId
      },
      async event(event_id, paciente_id, tipo, time, more = {}) {
        const answer = await client.post('events', { event_id, paciente_id, tipo, fecha_hora: at(time), ...more })
        assert.equal(answer.status, 200, `${tipo} of ${paciente_id} answered ${answer.status} ${answer.body?.code ?? ''}`)
        return answer.body
      },
      async waiting(patient, time, category) {
        await client.event(`${patient}-a`, patient, 'llegada', time)
        await client.event(`${patient}-t`, patient, 'triage', time, { categoria: category })
      },
      async control(action, expected = 200) {
        const answer = await client.post('control', { action })
        assert.equal(answer.status, expected, `${action} answered ${answer.status} ${answer.body?.code ?? ''}`)
        return answer.body
      },
      async simulate(mode) {
        const answer = await client.post('simulation', { mode })
        assert.equal(answer.status, 200, `the mode ${mode} answered ${answer.status} ${answer.body?.code ?? ''}`)
      },
      async advance(by) {
        const answer = await client.post('clock/advance', { seconds: by })
        assert.equal(answer.status, 200, `advancing ${by} s answered ${answer.status} ${answer.body?.code ?? ''}`)
      },
      sent: new Map(),
      async dispatch(idempotencyKey = key()) {
        const { runId, revision } = await client.read('queue')
        const body = { expectedRunId: runId, expectedRevision: revision }
        client.sent.set(idempotencyKey, body)
        const answer = await client.post('dispatches', body, idempotencyKey)
        assert.equal(answer.status, 202, `the dispatch answered ${answer.status} ${answer.body?.code ?? ''}`)
        return answer.body.operationId
      },
      /** The same dispatch again, with its key and its body. */
      repeat: (idempotencyKey) => client.post('dispatches', client.sent.get(idempotencyKey), idempotencyKey),
      /** The order once Asignaciones stopped working on it. */
      async settled(operationId, done = (order) => !['transport_pending', 'processing'].includes(order.status), patience = slow) {
        let order
        await eventually(async () => {
          order = await client.read(`dispatches/${operationId}`)
          assert.ok(done(order), `the order is still ${order.status} after ${order.attempts} attempts`)
        }, patience)
        return order
      },
      pendingAlerts: async () => (await client.read('alerts')).items.filter((alert) => alert.type === 'pending_box'),
      /** A reconciliation sent when the protection allows the probe: an early one is told how long to wait. */
      async reconcile() {
        for (;;) {
          const answer = await client.post('control', { action: 'reconcile' })
          if (answer.status !== 409 || answer.body?.code !== 'probe_not_due') return answer
          await pause(answer.body.retryAfterSeconds * 1000)
        }
      },
    }
    return client
  }

  /** A session of the service alone, without a page. */
  async function session() {
    const client = await api(await context())
    await client.open()
    return client
  }

  /** Restarts services of the stack and proves it with the instant each process started. */
  async function restart(...services) {
    const before = await Promise.all(services.map((service) => started(stack, service)))
    await compose(stack, 'restart', ...services)
    await compose(stack, 'up', '--detach', '--no-deps', '--no-recreate', '--wait', '--wait-timeout', '120', ...services)
    await healthy(stack)
    const after = await Promise.all(services.map((service) => started(stack, service)))
    services.forEach((service, index) => assert.notEqual(after[index], before[index], `${service} did not restart`))
  }

  function scenario(name, body, timeout = 240_000) {
    it(name, { timeout }, async () => {
      try {
        await body()
      } finally {
        await Promise.all(contexts.splice(0).map((opened) => opened.close().catch(() => {})))
      }
    })
  }

  scenario('SCN-008 two sessions hold PAC-103 apart: the reservation of one and the outage of the other never cross, also after a restart', async () => {
    const [first, second] = [await context(), await context()]
    const [pageA, pageB] = [await openShift(first), await openShift(second)]
    const [a, b] = [await api(first), await api(second)]
    for (const page of [pageA, pageB]) {
      await record(page, { type: 'Llegada', patient: 'PAC-103', time: '00:50:00' })
      await record(page, { type: 'Triage', patient: 'PAC-103', time: '01:00:00', category: 'C2' })
    }
    await goTo(pageA, 'Solicitudes')
    await pageA.getByLabel('Modo del simulador', { exact: true }).selectOption({ label: 'Éxito' })
    await button(pageA, 'Aplicar el modo').click()
    await eventually(async () => assert.equal(await factOf(pageA, 'Modo actual').textContent(), 'Éxito'))
    await goTo(pageB, 'Recuperación')
    await button(pageB, 'Activar la caída').click()
    await seen(text(pageB, 'Caída simulada activa. La pausa no está activa.'))

    await button(pageA, 'Solicitar el siguiente box').click()
    let operationId
    await eventually(async () => {
      operationId = (await a.read('queue')).items[0].operationId
      assert.ok(operationId, 'the page did not ask for a box')
    }, 30_000)
    const order = await a.settled(operationId)
    assert.deepEqual([order.status, order.reservations], ['reserved', 1])

    await restart('app')
    for (const page of [pageA, pageB]) await page.reload()
    const [queueA, queueB] = [await a.read('queue'), await b.read('queue')]
    assert.notEqual(queueA.runId, queueB.runId)
    assert.deepEqual(queueA.items.map((item) => [item.patientId, item.boxStatus]), [['PAC-103', 'reserved']])
    assert.deepEqual(queueB.items.map((item) => [item.patientId, item.boxStatus, item.box]), [['PAC-103', 'unassigned', null]])
    assert.deepEqual([queueB.pendingOperations, queueB.simulationMode], [[], 'offline'])
    assert.deepEqual([queueA.simulationMode, queueA.circuitOpen], ['success', false])
    assert.ok(operationId && order.box, `the order has no box: ${JSON.stringify(order)}`)
    assert.doesNotMatch(JSON.stringify(await b.read('history')), new RegExp(operationId))
    assert.doesNotMatch(JSON.stringify(await b.read('history')), new RegExp(order.box))

    // A resource of the other session answers as one that does not exist, header for header but for its instant.
    const foreign = await b.get('dispatches', operationId)
    const missing = await b.get('dispatches', 'op-' + randomBytes(16).toString('hex'))
    assert.deepEqual([foreign.status, foreign.body], [404, { code: 'not_found' }])
    assert.deepEqual(timeless(foreign), timeless(missing))
    const foreignRun = await b.get('runs', queueA.runId, 'evidence')
    const missingRun = await b.get('runs', 'run-' + randomBytes(16).toString('hex'), 'evidence')
    assert.deepEqual([foreignRun.status, foreignRun.body], [missingRun.status, missingRun.body])
    assert.equal(foreignRun.status, 404)
  })

  scenario('SCN-010 a phone completes events, clock, failures, recovery and the six cases with taps, and each result matches the service', async () => {
    const mobile = await context(phone)
    const page = await openShift(mobile)
    const client = await api(mobile)
    const tap = (scope, name) => button(scope, name).tap()
    await record(page, { type: 'Llegada', patient: 'PAC-103', time: '01:00:00' })
    await record(page, { type: 'Triage', patient: 'PAC-103', time: '01:00:00', category: 'C2' })
    await openTool(page, 'Reloj')
    await tap(page, 'Avanzar 2 horas')
    await seen(text(page, 'El reloj del turno marca 16-12-2026 03:00:00.'))
    await goTo(page, 'Alertas')
    await eventually(async () => assert.deepEqual(await alerts(page), ['Exceso del objetivo · PAC-103 · 01:10:01']))
    const queue = await client.read('queue')
    assert.deepEqual([queue.simulatedAt, queue.items.map((item) => [item.patientId, item.waitSeconds, item.excessSeconds])],
      ['2026-12-16T03:00:00-03:00', [['PAC-103', 7200, 6600]]])

    await goTo(page, 'Recuperación')
    await tap(page, 'Activar la caída')
    await seen(text(page, 'Caída simulada activa. La pausa no está activa.'))
    await tap(page, 'Pausar despachos')
    await seen(text(page, 'Despachos en pausa. La caída y la protección no cambiaron.'))
    await tap(page, 'Restaurar el servicio')
    await seen(text(page, 'Servicio restablecido. La protección no se cierra por restaurar. La pausa sigue activa.'))
    const restored = await client.read('queue')
    assert.deepEqual([restored.simulationMode, restored.paused, restored.circuitOpen], ['normal', true, false])

    const runs = []
    for (const [index, id] of Object.keys(titles).entries()) {
      await goTo(page, 'Casos')
      await page.getByRole('radio', { name: titles[id], exact: true }).tap()
      await tap(page, 'Ejecutar el caso elegido')
      await tap(page, 'Ejecutar y dejar este turno')
      const region = evidenceOf(page, id, index + 1)
      await seen(text(region, 'Aprobado'), slow)
      const run = (await client.read('queue')).runId
      runs.push(run)
      assert.equal((await factsOf(region)).Turno, run)
      const evidence = await client.read(`runs/${run}/evidence`)
      assert.deepEqual([evidence.status, evidence.caseId], ['passed', id])
      assert.deepEqual((await rows(page, 'Esperado y observado')).map((cells) => cells.slice(1)),
        evidence.checks.map(({ expected, observed }) => [expected, observed, 'Sí']))
      if (id === 'CA5' || id === 'CA6') {
        const { metrics } = await client.read('history')
        assert.deepEqual([metrics.attempts, metrics.retries], [3, 2])
        assert.equal((await client.pendingAlerts()).length, id === 'CA6' ? 1 : 0)
      }
    }
    assert.equal(new Set(runs).size, 6)
    assert.equal(await page.evaluate(() => document.documentElement.scrollWidth - document.documentElement.clientWidth), 0)
  }, 360_000)

  scenario('SCN-006 I4 keeps the pending order of CA6, its clock, key, three attempts and one alert through a reload and restarts of Urgencia and PostgreSQL, and reconciles by POST in the same session', async () => {
    const own = await context()
    const page = await openShift(own)
    const client = await api(own)
    await goTo(page, 'Casos')
    await page.getByRole('radio', { name: titles.CA6, exact: true }).check()
    await button(page, 'Ejecutar el caso elegido').click()
    await button(page, 'Ejecutar y dejar este turno').click()
    await seen(text(evidenceOf(page, 'CA6', 1), 'Aprobado'), slow)
    const snapshot = async () => {
      const queue = await client.read('queue')
      const { metrics } = await client.read('history')
      const [pending] = queue.pendingOperations
      return {
        runId: queue.runId,
        clock: queue.simulatedAt,
        orders: queue.pendingOperations.map((order) => [order.operationId, order.patientId, order.attempts, order.resolution]),
        order: pending && (await client.read(`dispatches/${pending.operationId}`)),
        attempts: [metrics.attempts, metrics.retries],
        alerts: await client.pendingAlerts(),
      }
    }
    const first = await snapshot()
    assert.equal(first.orders.length, 1)
    assert.deepEqual([first.orders[0][1], first.orders[0][2], first.orders[0][3]], ['PAC-103', 3, 'uncertain'])
    assert.deepEqual([first.attempts, first.alerts.length], [[3, 2], 1])

    await page.reload()
    await seen(page.getByRole('heading', { name: 'Cola', exact: true }))
    await restart('db')
    await restart('app')
    await eventually(async () => assert.equal((await client.get('queue')).status, 200), 30_000)
    assert.deepEqual(await snapshot(), first)

    // Camas answers again, with an empty list. After the reload the page takes its token back from the service and
    // reconciles in the same session: the doubt, its alert and its three attempts stay as they were.
    await client.simulate('success')
    await page.reload()
    await goTo(page, 'Recuperación')
    let answer
    for (;;) {
      const reconciled = page.waitForResponse((response) => response.url().endsWith('/api/v1/control') &&
        response.request().method() === 'POST' && response.request().postData().includes('reconcile'))
      await button(page, 'Conciliar').click()
      answer = await reconciled
      const body = await answer.json().catch(() => ({}))
      if (answer.status() !== 409 || body.code !== 'probe_not_due') break
      await pause(body.retryAfterSeconds * 1000)
    }
    assert.equal(answer.status(), 200, `the reconciliation answered ${answer.status()}`)
    assert.equal(answer.request().headers()['x-csrf-token']?.length > 0, true)
    const reconciled = await snapshot()
    assert.deepEqual([reconciled.runId, reconciled.clock, reconciled.orders, reconciled.attempts, reconciled.alerts],
      [first.runId, first.clock, first.orders, first.attempts, first.alerts])

    // Another session starts apart from all of it.
    const other = await context()
    await openShift(other)
    const stranger = await api(other)
    const queue = await stranger.read('queue')
    assert.notEqual(queue.runId, first.runId)
    assert.deepEqual([queue.items, queue.pendingOperations, (await stranger.read('alerts')).items], [[], [], []])
    assert.equal((await stranger.get('dispatches', first.orders[0][0])).status, 404)
  }, 300_000)

  /** PAC-103 in C2 at 01:00, an order that the outage leaves in doubt, and the pause, as D1 begins. */
  async function outageAtOne(client) {
    await client.waiting('PAC-103', '01:00', 2)
    const start = await client.read('queue')
    assert.deepEqual([start.simulatedAt, start.items.map((item) => [item.patientId, item.waitSeconds])],
      ['2026-12-16T01:00:00-03:00', [['PAC-103', 0]]])
    assert.deepEqual(await client.control('outage'), { paused: false })
    const operationId = await client.dispatch()
    const order = await client.settled(operationId)
    assert.deepEqual([order.status, order.resolution, order.attempts], ['pending', 'uncertain', 3])
    await eventually(async () => assert.equal((await client.read('queue')).circuitOpen, true), 30_000)
    await client.control('pause')
    return { start, operationId }
  }

  scenario('SCN-011 D1 moves the clock and the wait of PAC-103 exactly 7200 s through an outage, a restart at 01:30 and PAC-902 at 02:00', async () => {
    const client = await session()
    const { start, operationId } = await outageAtOne(client)
    await client.advance(1800)
    await restart('app')
    assert.equal((await client.read('queue')).simulatedAt, '2026-12-16T01:30:00-03:00')
    await client.advance(1800)
    await client.waiting('PAC-902', '02:00', 5)
    await client.advance(3600)
    assert.deepEqual(await client.control('restore'), { paused: true })
    const end = await client.read('queue')
    twoHoursApart(start, end)
    assert.equal(end.simulatedAt, '2026-12-16T03:00:00-03:00')
    assert.deepEqual(end.items.map((item) => item.patientId), ['PAC-103', 'PAC-902'])
    assert.deepEqual([end.paused, end.circuitOpen, end.simulationMode], [true, true, 'normal'])

    // The bed system answers an empty list: the doubt, its alert and the pause stay, and nothing is sent again.
    await client.simulate('success')
    const answer = await client.reconcile()
    assert.deepEqual([answer.status, answer.body.paused, answer.body.probePerformed], [200, true, true])
    const order = await client.read(`dispatches/${operationId}`)
    assert.deepEqual([order.status, order.resolution, order.attempts], ['pending', 'uncertain', 3])
    assert.equal((await client.pendingAlerts()).length, 1)
    const after = await client.read('queue')
    assert.deepEqual([after.paused, after.nextEligibleVisitId], [true, null])
    assert.equal((await client.read('history')).metrics.attempts, 3)
  })

  scenario('the D1 oracle fails on a shift whose clock and wait moved 10800 s, and on a wait that did not follow its clock', async () => {
    const client = await session()
    await client.waiting('PAC-103', '01:00', 2)
    const start = await client.read('queue')
    await client.advance(10800)
    const end = await client.read('queue')
    assert.equal(seconds(end.simulatedAt) - seconds(start.simulatedAt), 10800)
    assert.throws(() => twoHoursApart(start, end), /the clock did not move exactly 7200 s/)
    // The same reading with its clock put 7200 s after the start: the clock holds, the wait of PAC-103 does not.
    const clockOnly = { ...end, simulatedAt: new Date((seconds(start.simulatedAt) + 7200) * 1000).toISOString() }
    assert.throws(() => twoHoursApart(start, clockOnly), /the wait of PAC-103 did not grow exactly 7200 s/)
  })

  scenario('SCN-036 CB1 keeps the protection open through a restart, refuses early probes and lets one of several concurrent probes close it without lifting the pause', async () => {
    const client = await session()
    await client.waiting('PAC-103', '01:00', 2)
    await client.waiting('PAC-104', '01:00', 3)
    await client.control('outage')
    const operationId = await client.dispatch()
    const order = await client.settled(operationId)
    assert.deepEqual([order.status, order.resolution, order.attempts], ['pending', 'uncertain', 3])
    await eventually(async () => assert.equal((await client.read('queue')).circuitOpen, true), 30_000)
    assert.equal((await client.pendingAlerts()).length, 1)

    // Before 30 real seconds every probe is refused, however many arrive at once.
    const early = await Promise.all(Array.from({ length: 4 }, () => client.post('control', { action: 'reconcile' })))
    assert.deepEqual(early.map((answer) => [answer.status, answer.body.code]), Array(4).fill([409, 'probe_not_due']))
    for (const answer of early) assert.ok(answer.body.retryAfterSeconds >= 1 && answer.body.retryAfterSeconds <= 30)

    await restart('assignments', 'app')
    const kept = await client.read('queue')
    assert.equal(kept.circuitOpen, true, 'the protection did not survive the restart')
    const refused = await client.post('dispatches', { expectedRunId: kept.runId, expectedRevision: kept.revision })
    assert.deepEqual([refused.status, refused.body.code], [409, 'circuit_open'])

    await client.control('restore')
    await client.control('pause')
    await client.simulate('success')
    const together = await Promise.all(Array.from({ length: 4 }, () => client.reconcile()))
    const probes = together.filter((answer) => answer.status === 200 && answer.body.probePerformed === true)
    assert.equal(probes.length, 1, `probes: ${JSON.stringify(together.map((answer) => [answer.status, answer.body]))}`)
    for (const answer of together) assert.ok([200, 409].includes(answer.status), `a reconciliation answered ${answer.status}`)
    // Asignaciones reports the closed protection to Urgencia with its own result, which may arrive a moment later.
    await eventually(async () => {
      const closed = await client.read('queue')
      assert.deepEqual([closed.circuitOpen, closed.paused], [false, true])
    }, 30_000)
    const doubt = await client.read(`dispatches/${operationId}`)
    assert.deepEqual([doubt.status, doubt.resolution, doubt.attempts], ['pending', 'uncertain', 3])
    assert.equal((await client.pendingAlerts()).length, 1)

    // Resuming needs the person, and the doubt is never sent a fourth time.
    assert.deepEqual(await client.control('resume'), { paused: false })
    const resumed = await client.read('queue')
    assert.equal(resumed.nextEligibleVisitId, resumed.items.find((item) => item.patientId === 'PAC-104').visitId)
    assert.equal((await client.read(`dispatches/${operationId}`)).attempts, 3)
    assert.equal((await client.read('history')).metrics.attempts, 3)
  }, 300_000)

  scenario('SCN-009 only the proxy is published, and the queue, key, attempts and alerts survive a cut from Asignaciones and a restart of Urgencia without duplicates', async () => {
    const listed = (await compose(stack, 'ps', '--format', '{{.Service}} {{.Ports}}')).trim().split('\n')
    const published = listed.filter((line) => /->/.test(line)).map((line) => line.split(' ')[0])
    assert.deepEqual(published, ['web'])

    const client = await session()
    await client.waiting('PAC-103', '01:00', 2)
    await client.simulate('success')
    await compose(stack, 'stop', 'assignments')
    try {
      const repeated = key()
      const operationId = await client.dispatch(repeated)
      const before = await client.read('queue')
      await restart('app')
      const now = await client.read('queue')
      assert.deepEqual({ ...now, serverTime: null }, { ...before, serverTime: null })
      const again = await client.repeat(repeated)
      assert.deepEqual([again.status, again.body], [202, { operationId }])
    } finally {
      await compose(stack, 'start', 'assignments')
      await compose(stack, 'up', '--detach', '--no-deps', '--no-recreate', '--wait', '--wait-timeout', '120', 'assignments')
    }
    const [pending] = (await client.read('queue')).items
    const order = await client.settled(pending.operationId, (found) => found.status === 'reserved')
    assert.deepEqual([order.attempts, order.reservations], [1, 1])
    const history = await client.read('history')
    const steps = history.transitions.filter((change) => change.operationId === pending.operationId).map((change) => `${change.fromState}>${change.toState}`)
    assert.equal(new Set(steps).size, steps.length, `repeated steps ${steps}`)
    const visits = history.transitions.filter((change) => change.subject === 'visit').map((change) => change.correlationId)
    assert.deepEqual(visits, ['PAC-103-a', 'PAC-103-t'])
    assert.deepEqual([history.metrics.attempts, (await client.pendingAlerts()).length], [1, 0])
  })

  scenario('SCN-005 an order that fails twice reserves one box once, and its repetition after a restart of Asignaciones changes nothing', async () => {
    const client = await session()
    await client.waiting('PAC-103', '01:00', 2)
    await client.simulate('fail_twice')
    const repeated = key()
    const operationId = await client.dispatch(repeated)
    const order = await client.settled(operationId)
    assert.deepEqual([order.status, order.attempts, order.reservations, order.resolution], ['reserved', 3, 1, 'confirmed'])
    await restart('assignments')
    const again = await client.repeat(repeated)
    assert.deepEqual([again.status, again.body], [202, { operationId }])
    assert.deepEqual(await client.read(`dispatches/${operationId}`), order)
    const queue = await client.read('queue')
    assert.deepEqual(queue.items.map((item) => [item.patientId, item.boxStatus, item.box]), [['PAC-103', 'reserved', order.box]])
    const reserved = (await client.read('history')).transitions.filter((change) => change.toState === 'reserved')
    assert.equal(reserved.length, 1)
  })

  scenario('SCN-027 after an outage only an unambiguous reservation is recognised, once; an uncertain absence keeps the order pending with its alert, and no closure can be forged', async () => {
    // A doubt: the outage exhausts the order, and after the restore Camas lists no reservation for it.
    const client = await session()
    await client.waiting('PAC-103', '01:00', 2)
    await client.control('outage')
    const operationId = await client.dispatch()
    const doubt = await client.settled(operationId)
    assert.deepEqual([doubt.status, doubt.resolution, doubt.attempts], ['pending', 'uncertain', 3])
    await client.control('pause')
    await client.control('restore')
    await client.simulate('success')
    const listed = await client.reconcile()
    assert.deepEqual([listed.status, listed.body.paused, listed.body.operationId], [200, true, operationId])
    const kept = await client.read(`dispatches/${operationId}`)
    assert.deepEqual([kept.status, kept.resolution, kept.attempts, kept.box], ['pending', 'uncertain', 3, null])
    assert.equal((await client.pendingAlerts()).length, 1)

    // Nobody can close the key for good, so there is never another order for PAC-103.
    const forged = await client.post('control', { action: 'reauthorize', operationId, closureId: 'fence-1' })
    assert.deepEqual([forged.status, forged.body.code], [409, 'closure_not_proven'])
    const sealed = await client.post('simulation', { mode: 'sealed_absent', operationId })
    assert.deepEqual([sealed.status, sealed.body.code], [409, 'closure_unavailable'])
    // Asignaciones reports the protection that the reconciliation closed with its own result, which may arrive a moment
    // later. Until then Urgencia refuses any order with circuit_open, which would hide whether PAC-103 is eligible.
    await eventually(async () => assert.equal((await client.read('queue')).circuitOpen, false), 30_000)
    await client.control('resume')
    const { runId, revision } = await client.read('queue')
    const another = await client.post('dispatches', { expectedRunId: runId, expectedRevision: revision })
    assert.deepEqual([another.status, another.body.code], [409, 'no_eligible_visit'])
    assert.deepEqual([(await client.read(`dispatches/${operationId}`)).attempts, (await client.pendingAlerts()).length], [3, 1])

    // A reservation whose answer is lost or late is recognised under its key once, also when asked again.
    const other = await session()
    await other.waiting('PAC-103', '01:00', 2)
    await other.simulate('lost_reply')
    const lost = await other.dispatch()
    const order = await other.settled(lost)
    assert.deepEqual([order.status, order.resolution, order.reservations], ['reserved', 'confirmed', 1])
    assert.ok(order.attempts >= 1 && order.attempts <= 3, `${order.attempts} attempts`)
    const again = await other.reconcile()
    assert.equal(again.status, 200)
    assert.deepEqual(await other.read(`dispatches/${lost}`), order)
    const reserved = (await other.read('history')).transitions.filter((change) => change.toState === 'reserved')
    assert.equal(reserved.length, 1)
    assert.deepEqual(await other.pendingAlerts(), [])
    assert.notEqual(order.box, null)
    assert.doesNotMatch(JSON.stringify(await client.read('queue')), new RegExp(lost))
  }, 300_000)

  scenario('replays the official day, and after a reload the noon cut has its 25 positions and the end its 11 alerts', async () => {
    const source = process.env.URGENCY_OFFICIAL_EVENTS
    const examples = process.env.URGENCY_OFFICIAL_EXAMPLES
    assert.ok(source && examples, 'URGENCY_OFFICIAL_EVENTS and URGENCY_OFFICIAL_EXAMPLES name the files of the package')
    const day = JSON.parse(await readFile(examples, 'utf8')).dia_completo
    const own = await context()
    const page = await openShift(own)
    const client = await api(own)
    const report = await importFile(page, await readFile(source, 'utf8'), slow)
    assert.deepEqual(await factsOf(report), { Líneas: '311', Aceptadas: '298', Duplicadas: '9', Rechazadas: '4' })
    const { runId } = await client.read('queue')

    await page.reload()
    await seen(text(page, 'Reproducción de un archivo, solo lectura'))
    assert.equal((await client.read('queue')).runId, runId)
    const evidence = await client.read(`runs/${runId}/evidence`)
    const { noon, final } = evidence.snapshots
    assert.deepEqual(noon.queue.map((item) => [item.patientId, item.category, item.escalated]),
      day.cola_esperada.map((item) => [item.paciente_id, item.categoria_efectiva, item.escalada]))
    assert.equal(noon.queue.length, 25)
    const instant = (wire) => Date.parse(/[+-]\d\d:\d\d$|Z$/.test(wire) ? wire : `${wire}:00-03:00`)
    assert.deepEqual(final.saturationAlerts.map(instant), day.alertas_saturacion_a_lo_largo_del_dia.map(instant))
    assert.equal(final.saturationAlerts.length, 11)
    assert.deepEqual([final.rows, final.accepted, final.duplicates, final.rejected, final.queue.length], [311, 298, 9, 4, 46])
    await goTo(page, 'Cola')
    assert.equal((await rows(page, 'Cola de espera')).length, 46)
  })

  scenario('repeats the startup with ./dev down and up, and the session, the visit and the reservation are still there', async () => {
    const own = await context()
    const client = await api(own)
    await client.open()
    await client.waiting('PAC-103', '01:00', 2)
    await client.simulate('success')
    const operationId = await client.dispatch()
    const order = await client.settled(operationId)
    assert.equal(order.status, 'reserved')
    const before = await client.read('queue')
    const db = await started(stack, 'db')

    await dev(stack, 'down')
    await dev(stack, 'up')
    // Docker chooses the port of the proxy again, and the browser comes back with the cookie it had.
    const [host, port] = (await compose(stack, 'port', 'web', '8080')).trim().split(':')
    assert.equal(host, '127.0.0.1')
    stack.port = Number(port)
    await healthy(stack)
    assert.notEqual(await started(stack, 'db'), db)
    const back = await context()
    await back.addCookies(await own.cookies())
    const returning = await api(back)
    const after = await returning.read('queue')
    assert.deepEqual({ ...after, serverTime: null }, { ...before, serverTime: null })
    assert.deepEqual(await returning.read(`dispatches/${operationId}`), order)
    assert.deepEqual(after.items.map((item) => [item.patientId, item.boxStatus, item.box]), [['PAC-103', 'reserved', order.box]])
  }, 420_000)
})
