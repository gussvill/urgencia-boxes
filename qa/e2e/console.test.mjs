/**
 * The console in a real browser over the whole product: proxy, services and database. Nothing is simulated; only the
 * network between the page and the proxy is delayed or cut where a case says so. Every patient is fictitious.
 */

import assert from 'node:assert/strict'
import { createHash } from 'node:crypto'
import { after, before, describe, it } from 'node:test'
import { address, createProduct, launchBrowser } from './product.mjs'
import {
  advanceUntil, alerts, boxes, button, chooseCategory, chooseFile, confirm, covered, draft, evidenceOf, eventually, factOf, factsOf,
  goTo, importFile, keyboard, lastResult, openShift, openTool, parts, read, record, routeFirst, rows, runCase, seen, sidewaysScroll,
  startShift, tabTo, text, tools, touch, visit, watch,
} from './screen.mjs'

const uncertain = 'No sabemos si el servicio aplicó esta acción.'
const jsonl = (...events) => events.map((event) => `${JSON.stringify(event)}\n`).join('')
const line = (event_id, paciente_id, tipo, time, more = {}) => ({ event_id, paciente_id, tipo, fecha_hora: `2026-12-16T${time}`, ...more })

const repeatedTriage = jsonl(
  line('ev-1', 'PAC-901', 'llegada', '10:00'),
  line('ev-2', 'PAC-901', 'alta', '10:05'),
  line('ev-3', 'PAC-901', 'triage', '10:10', { categoria: 3 }),
  line('ev-3', 'PAC-901', 'triage', '10:10', { categoria: 3 }),
)

const limits = { bytes: 2 * 1024 * 1024, lines: 5000 }

/** Complete visits, one per minute, with spaces at the end of the lines until the file has exactly the size asked for. */
function fileOf({ bytes, lines }) {
  const events = Array.from({ length: lines }, (_, index) => {
    const visitNumber = Math.floor(index / 4)
    const time = `${String(Math.floor(visitNumber / 60)).padStart(2, '0')}:${String(visitNumber % 60).padStart(2, '0')}`
    const [type, more] = [['llegada'], ['triage', { categoria: 3 }], ['inicio_atencion', { box: 'BOX-1' }], ['alta']][index % 4]
    return JSON.stringify(line(`ev-${index + 1}`, `PAC-${10_000 + visitNumber}`, type, time, more))
  })
  const width = Math.floor(bytes / lines) - 1
  const body = events.map((event) => event.padEnd(width)).join('\n')
  return `${body.padEnd(bytes - 1)}\n`
}

describe('Console over the running product', () => {
  const product = createProduct()
  let browser

  before(async () => {
    browser = await launchBrowser()
    await product.start()
  }, { timeout: 300_000 })

  after(async () => {
    try {
      await browser?.close()
    } finally {
      await product.stop()
    }
  }, { timeout: 120_000 })

  /** One anonymous session per case. The browser is far from Santiago, because its zone must not matter. */
  function journey(name, body, options = {}) {
    it(name, { timeout: 120_000 }, async () => {
      const context = await browser.newContext({ baseURL: address, locale: 'es-CL', timezoneId: 'Pacific/Auckland', ...options })
      try {
        const faults = await watch(context)
        await body(context)
        assert.deepEqual(faults, [])
      } finally {
        await context.close()
      }
    })
  }

  async function currentRun(context) {
    return (await read(context, 'queue')).runId
  }

  const overdue = ['PAC-104 · 09:00:01', 'PAC-103 · 10:30:01', 'PAC-101 · 11:00:01']
  /** The isolated example at 11:05, as the criteria of the challenge give it. */
  const elevenOhFive = {
    time: '11:05:00',
    screen: [
      ['1', 'PAC-103', 'C2', 'Sigue', 'Sin box', '45 min', '+35 min'],
      ['2', 'PAC-104', 'C3 desde C4', '', 'Sin box', '4 h 5 min', '+2 h 5 min'],
      ['3', 'PAC-101', 'C3', '', 'Sin box', '1 h 5 min', '+5 min'],
      ['4', 'PAC-102', 'C4', '', 'Sin box', '1 h', 'quedan 1 h'],
    ],
    service: [['PAC-103', 2, 2700, 2100], ['PAC-104', 3, 14700, 7500], ['PAC-101', 3, 3900, 300], ['PAC-102', 4, 3600, 0]],
    alerts: overdue,
  }

  /** The screen, the queue and the alerts of the service at one cut, all against the values the test writes down. */
  async function compareCut(context, page, cut, go = goTo) {
    await go(page, 'Alertas')
    await eventually(async () => assert.deepEqual(await alerts(page), cut.alerts.map((alert) => `Exceso del objetivo · ${alert}`)))
    const { items } = await read(context, 'alerts')
    assert.equal(items.length, cut.alerts.length)
    const queue = await read(context, 'queue')
    assert.deepEqual(queue.items.map((item) => [item.patientId, item.category, item.waitSeconds, item.excessSeconds]), cut.service)
    await go(page, 'Cola')
    await eventually(async () => assert.deepEqual(await rows(page, 'Cola de espera'), cut.screen))
  }

  /** The parts of the projections that an event without effect must leave as they were. */
  async function projections(context) {
    const [queue, history] = [await read(context, 'queue'), await read(context, 'history')]
    const { items, waitingTriage, inCare } = queue
    return { items, waitingTriage, inCare, transitions: history.transitions }
  }

  journey('SCN-001 SCN-002 orders the four visits and raises one of them a second after twice its target', async (context) => {
    const page = await openShift(context)
    for (const event of [
      { type: 'Llegada', patient: 'PAC-104', time: '06:50:00' },
      { type: 'Triage', patient: 'PAC-104', time: '07:00:00', category: 'C4' },
      { type: 'Llegada', patient: 'PAC-101', time: '09:50:00' },
      { type: 'Llegada', patient: 'PAC-102', time: '09:55:00' },
      { type: 'Triage', patient: 'PAC-101', time: '10:00:00', category: 'C3' },
      { type: 'Triage', patient: 'PAC-102', time: '10:05:00', category: 'C4' },
      { type: 'Llegada', patient: 'PAC-103', time: '10:10:00' },
      { type: 'Triage', patient: 'PAC-103', time: '10:20:00', category: 'C2' },
    ]) await record(page, event)

    const cuts = [
      {
        time: '11:00:00',
        screen: [
          ['1', 'PAC-103', 'C2', 'Sigue', 'Sin box', '40 min', '+30 min'],
          ['2', 'PAC-101', 'C3', '', 'Sin box', '1 h', 'vence ahora'],
          ['3', 'PAC-104', 'C4', '', 'Sin box', '4 h', '+2 h'],
          ['4', 'PAC-102', 'C4', '', 'Sin box', '55 min', 'quedan 1 h 5 min'],
        ],
        service: [['PAC-103', 2, 2400, 1800], ['PAC-101', 3, 3600, 0], ['PAC-104', 4, 14400, 7200], ['PAC-102', 4, 3300, 0]],
        alerts: overdue.slice(0, 2),
      },
      {
        time: '11:00:01',
        screen: [
          ['1', 'PAC-103', 'C2', 'Sigue', 'Sin box', '40 min 1 s', '+30 min 1 s'],
          ['2', 'PAC-104', 'C3 desde C4', '', 'Sin box', '4 h 1 s', '+2 h 1 s'],
          ['3', 'PAC-101', 'C3', '', 'Sin box', '1 h 1 s', '+1 s'],
          ['4', 'PAC-102', 'C4', '', 'Sin box', '55 min 1 s', 'quedan 1 h 4 min 59 s'],
        ],
        service: [['PAC-103', 2, 2401, 1801], ['PAC-104', 3, 14401, 7201], ['PAC-101', 3, 3601, 1], ['PAC-102', 4, 3301, 0]],
        alerts: overdue,
      },
      elevenOhFive,
    ]
    for (const cut of cuts) {
      await advanceUntil(page, cut.time)
      await compareCut(context, page, cut)
    }
    await button(page, 'PAC-104').click()
    await seen(text(page, 'escalada de C4 a C3: espera 245 min > 2 x 120 min'))
  })

  journey('SCN-003 applies a repeated event once and refuses its identifier with another content', async (context) => {
    const page = await openShift(context)
    const triage = { type: 'Triage', patient: 'PAC-901', category: 'C3', time: '10:20:00', id: 'ev-2' }
    await record(page, { type: 'Llegada', patient: 'PAC-901', time: '10:00:00', id: 'ev-1' })
    await record(page, triage)
    const before = await projections(context)
    assert.equal(before.transitions.length, 2)

    await record(page, triage, 'Duplicado: el turno ya tenía este evento y no cambió.')
    assert.deepEqual(await projections(context), before)

    await record(page, { ...triage, category: 'C1' }, 'Rechazado: el identificador ya pertenece a otro evento y el original no cambia.')
    await seen(text(lastResult(page), 'event_id_conflict'))
    assert.deepEqual(await projections(context), before)

    await goTo(page, 'Cola')
    assert.deepEqual((await rows(page, 'Cola de espera')).map((row) => row.slice(0, 3)), [['1', 'PAC-901', 'C3']])
    await goTo(page, 'Actividad')
    await eventually(async () => {
      const notes = await rows(page, 'Otras anotaciones')
      assert.deepEqual(notes.filter(([, kind]) => ['Duplicado', 'Rechazado'].includes(kind)).map(([, kind, , id]) => [kind, id]), [
        ['Rechazado', 'ev-2'], ['Duplicado', 'ev-2'],
      ])
    })
  })

  journey('SCN-004 refuses a discharge before the triage and changes nothing else', async (context) => {
    const page = await openShift(context)
    await record(page, { type: 'Llegada', patient: 'PAC-902', time: '10:30:00' })
    const before = await projections(context)
    await record(
      page,
      { type: 'Alta', patient: 'PAC-902', time: '10:35:00', id: 'ev-early' },
      'Rechazado: la visita no está en un estado que admita este evento.',
    )
    assert.deepEqual(await projections(context), before)
    await goTo(page, 'Cola')
    await seen(button(page, 'Preparar triage de PAC-902'))
    await goTo(page, 'Actividad')
    await eventually(async () => {
      const refused = (await rows(page, 'Otras anotaciones')).filter(([, kind]) => kind === 'Rechazado')
      assert.deepEqual(refused.map(([, , patient, id]) => [patient, id]), [['PAC-902', 'ev-early']])
    })
  })

  journey('completes a visit with a discharge and another one with a hospitalization', async (context) => {
    const page = await openShift(context)
    for (const [patient, box] of [['PAC-911', 'BOX-1'], ['PAC-912', 'BOX-2']]) {
      await record(page, { type: 'Llegada', patient, time: '08:00:00' })
      await goTo(page, 'Cola')
      await button(page, `Preparar triage de ${patient}`).click()
      await chooseCategory(page, 'C2')
      await confirm(page)
      await seen(text(lastResult(page), `Aceptado: triage de ${patient}.`))
      await record(page, { type: 'Inicio de atención', patient, box })
    }
    await goTo(page, 'Cola')
    await seen(text(page, 'La cola está vacía.'))
    await goTo(page, 'En uso')
    await eventually(async () => assert.deepEqual(await boxes(page, 'En atención'), [['BOX-1', 'PAC-911 C2'], ['BOX-2', 'PAC-912 C2']]))

    await button(page, 'Preparar alta de PAC-911').click()
    await confirm(page)
    await seen(text(lastResult(page), 'Aceptado: alta de PAC-911.'))
    await goTo(page, 'En uso')
    await button(page, 'Preparar hospitalización de PAC-912').click()
    await confirm(page)
    await seen(text(lastResult(page), 'Aceptado: hospitalización de PAC-912.'))

    await goTo(page, 'En uso')
    await seen(text(page, 'No hay atenciones en curso.'))
    await goTo(page, 'Actividad')
    await eventually(async () => assert.deepEqual((await rows(page, 'Transiciones')).slice(0, 2).map((row) => row[3]), [
      'En atención → Hospitalización', 'En atención → Alta',
    ]))
  })

  const saturations = async (page) => (await alerts(page)).filter((alert) => alert.startsWith('Saturación'))

  journey('SCN-007 shows the saturation of the fifth visit in C3 and its repetition one hour later', async (context) => {
    const page = await openShift(context)
    for (const minute of [1, 2, 3, 4, 5]) {
      const visitor = { patient: `PAC-20${minute}`, time: `10:5${minute}:00` }
      await record(page, { type: 'Llegada', ...visitor })
      await record(page, { type: 'Triage', ...visitor, category: 'C3' })
    }
    const first = 'Saturación · 10:55'
    await goTo(page, 'Alertas')
    await eventually(async () => assert.deepEqual(await saturations(page), [first]))
    await advanceUntil(page, '11:54:59')
    await goTo(page, 'Alertas')
    assert.deepEqual(await saturations(page), [first])
    await openTool(page, 'Reloj')
    await button(page, 'Avanzar 1 segundo').click()
    await goTo(page, 'Alertas')
    await eventually(async () => assert.deepEqual(await saturations(page), [first, 'Saturación · 11:55']))
  })

  journey('SCN-007 shows the saturation that a raise to C3 completes', async (context) => {
    const page = await openShift(context)
    await record(page, { type: 'Llegada', patient: 'PAC-104', time: '07:00:00' })
    await record(page, { type: 'Triage', patient: 'PAC-104', time: '07:00:00', category: 'C4' })
    for (const patient of ['PAC-201', 'PAC-202', 'PAC-203', 'PAC-204']) {
      await record(page, { type: 'Llegada', patient, time: '10:50:00' })
      await record(page, { type: 'Triage', patient, time: '10:50:00', category: 'C3' })
    }
    await goTo(page, 'Alertas')
    await advanceUntil(page, '11:00:00')
    await goTo(page, 'Alertas')
    assert.deepEqual(await saturations(page), [])
    await openTool(page, 'Reloj')
    await button(page, 'Avanzar 1 segundo').click()
    await goTo(page, 'Alertas')
    await eventually(async () => assert.deepEqual(await saturations(page), ['Saturación · 11:00:01']))
  })

  journey('SCN-001 SCN-002 starts the isolated example of 11:05 as the service loads it, and calls its first visit', async (context) => {
    const page = await openShift(context)
    await startShift(page, 'Ejemplo aislado de las 11:05')
    await seen(text(page, 'Ejemplo aislado de las 11:05'))
    await compareCut(context, page, elevenOhFive)
    await button(page, 'PAC-104').click()
    await seen(text(page, 'escalada de C4 a C3: espera 245 min > 2 x 120 min'))

    await button(page, 'PAC-103').click()
    await button(page, 'Preparar inicio de atención').click()
    assert.equal(await page.getByLabel('Paciente', { exact: true }).inputValue(), 'PAC-103')
    await page.getByLabel('Box', { exact: true }).fill('BOX-3')
    await confirm(page)
    await seen(text(lastResult(page), 'Aceptado: inicio de atención de PAC-103.'))
    await goTo(page, 'Cola')
    await eventually(async () => assert.deepEqual((await rows(page, 'Cola de espera')).map((row) => [row[1], row[3]]), [
      ['PAC-104', 'Sigue'], ['PAC-101', ''], ['PAC-102', ''],
    ]))
    await goTo(page, 'En uso')
    assert.deepEqual(await boxes(page, 'En atención'), [['BOX-3', 'PAC-103 C2']])
  })

  journey('SCN-007 starts the saturation example with its alert of 10:55, and shows the next one an hour later', async (context) => {
    const page = await openShift(context)
    await startShift(page, 'Ejemplo de saturación')
    await seen(text(page, 'Ejemplo de saturación'))
    await goTo(page, 'Cola')
    await eventually(async () => assert.deepEqual((await rows(page, 'Cola de espera')).map((row) => [row[1], row[2], row[5]]), [
      ['PAC-201', 'C3', '25 min'], ['PAC-202', 'C3', '20 min'], ['PAC-203', 'C3', '15 min'], ['PAC-204', 'C3', '10 min'], ['PAC-205', 'C3', '0 min'],
    ]))
    const first = 'Saturación · 10:55'
    await goTo(page, 'Alertas')
    await eventually(async () => assert.deepEqual(await saturations(page), [first]))
    await advanceUntil(page, '11:54:59')
    await goTo(page, 'Alertas')
    assert.deepEqual(await saturations(page), [first])
    await openTool(page, 'Reloj')
    await button(page, 'Avanzar 1 segundo').click()
    await goTo(page, 'Alertas')
    await eventually(async () => assert.deepEqual(await saturations(page), [first, 'Saturación · 11:55']))
    const { items } = await read(context, 'alerts')
    assert.deepEqual(items.filter((alert) => alert.type === 'saturation').map((alert) => alert.at), [
      '2026-12-16T10:55:00-03:00', '2026-12-16T11:55:00-03:00',
    ])
  })

  journey('SCN-003 imports a file with its repeated triage, and shows the same replay after a reload', async (context) => {
    const page = await openShift(context)
    const expected = { Líneas: '4', Aceptadas: '2', Duplicadas: '1', Rechazadas: '1' }
    const report = await importFile(page, repeatedTriage)
    assert.deepEqual(await factsOf(report), expected)
    await report.getByLabel('Líneas visibles', { exact: true }).selectOption({ label: 'Todas' })
    assert.deepEqual((await rows(page, 'Resultado por línea')).map((row) => row.slice(0, 3)), [
      ['1', 'ev-1', 'Aceptada'], ['2', 'ev-2', 'Rechazada'], ['3', 'ev-3', 'Aceptada'], ['4', 'ev-3', 'Duplicada'],
    ])
    await seen(text(report, createHash('sha256').update(repeatedTriage).digest('hex')))
    const queue = await read(context, 'queue')
    assert.deepEqual([queue.mode, queue.items.map((item) => item.patientId), queue.inCare, queue.pendingOperations, queue.nextEligibleVisitId], [
      'replay', ['PAC-901'], [], [], null,
    ])

    await page.reload()
    await seen(text(page, 'Reproducción de un archivo, solo lectura'))
    await goTo(page, 'Cola')
    assert.deepEqual((await rows(page, 'Cola de espera')).map((row) => row.slice(0, 3)), [['1', 'PAC-901', 'C3']])
    await goTo(page, 'Archivo')
    assert.deepEqual(await factsOf(page.getByRole('region', { name: 'Resultado de la reproducción' })), expected)
    await openTool(page, 'Registrar')
    await seen(text(page.getByRole('region', { name: tools.Registrar, exact: true }), 'La reproducción es de solo lectura. Inicia otro turno para operar.'))
    assert.equal(await currentRun(context), queue.runId)
  })

  journey('keeps the visible shift when a file cannot be imported, and imports it once corrected', async (context) => {
    const page = await openShift(context)
    await record(page, { type: 'Llegada', patient: 'PAC-903', time: '09:00:00' })
    const run = await currentRun(context)
    const imports = []
    page.on('request', (request) => { if (request.url().endsWith('/imports')) imports.push(request) })

    await chooseFile(page, `${jsonl(line('ev-1', 'PAC-904', 'llegada', '10:00'))}{"event_id":\n`)
    await seen(text(page, 'Línea 2: no es un objeto JSON completo.'))
    assert.equal(imports.length, 0)

    await chooseFile(page, jsonl(line('ev-1', 'PAC-904', 'llegada', '10:00'), line('ev-2', 'PAC-904', 'traslado', '10:05')))
    await button(page, 'Importar y dejar este turno').click()
    await seen(text(page, 'No se aplicó ninguna línea. El turno visible sigue igual.'))
    await seen(text(page, 'Línea 2, campo tipo: no es uno de los cinco tipos de evento.'))
    assert.equal(imports.length, 1)
    const kept = await read(context, 'queue')
    assert.deepEqual([kept.runId, kept.mode, kept.waitingTriage.map((person) => person.patientId)], [run, 'live', ['PAC-903']])

    await importFile(page, jsonl(line('ev-1', 'PAC-904', 'llegada', '10:00')))
    assert.notEqual(await currentRun(context), run)
  })

  journey('imports a file with exactly the bytes and the lines of the limits, and stops a longer one', async (context) => {
    const page = await openShift(context)
    const imports = []
    page.on('request', (request) => { if (request.url().endsWith('/imports')) imports.push(request) })
    await chooseFile(page, fileOf({ ...limits, lines: limits.lines + 1 }))
    await seen(text(page, 'El archivo tiene 5001 líneas y el límite es 5000.'))
    await chooseFile(page, fileOf({ ...limits, bytes: limits.bytes + 1 }))
    await seen(text(page, 'El archivo mide 2097153 bytes y el límite es 2097152.'))
    assert.equal(imports.length, 0)

    const file = fileOf(limits)
    assert.equal(Buffer.byteLength(file), limits.bytes)
    const report = await importFile(page, file, 60_000)
    assert.deepEqual(await factsOf(report), { Líneas: '5000', Aceptadas: '5000', Duplicadas: '0', Rechazadas: '0' })
    assert.equal(imports.length, 1)
  })

  journey('SCN-032 drops a reading of the previous shift that arrives when the new one is visible', async (context) => {
    const page = await openShift(context)
    await record(page, { type: 'Llegada', patient: 'PAC-905', time: '09:00:00' })
    await goTo(page, 'Cola')
    await seen(button(page, 'Preparar triage de PAC-905'))

    // The next reading leaves while this shift is the active one, and its answer reaches the page much later. The route
    // stays after it, because the page asks for the alerts and the history as soon as that answer arrives.
    let release
    const held = new Promise((resolve) => { release = resolve })
    let late
    await routeFirst(page, '**/api/v1/queue', async (route) => {
      const answer = await route.fetch()
      late = answer.json()
      await held
      await route.fulfill({ response: answer })
    })
    await eventually(() => assert.ok(late, 'no reading is under way'))

    const other = await visit(context)
    await seen(text(other, 'No informado por el servicio'))
    await startShift(other, 'Turno vacío')
    await seen(text(other, 'Operación en vivo'))
    const active = await currentRun(context)
    const previous = await late
    assert.notEqual(previous.runId, active)
    assert.deepEqual(previous.waitingTriage.map((person) => person.patientId), ['PAC-905'])

    // Another reading finds the new shift, and the page acts on none until the person decides to see it.
    await button(page, 'Actualizar').click()
    await seen(text(page, 'El turno activo cambió fuera de esta página.'))
    await openTool(page, 'Registrar')
    assert.equal(await button(page, 'Confirmar llegada').getAttribute('aria-disabled'), 'true')
    await button(page, 'Ver el turno activo').click()
    await goTo(page, 'Cola')
    await seen(text(page, 'Nadie espera triage.'))
    await page.evaluate(() => {
      const shown = () => [...document.querySelectorAll('main > header, main > .content')].some((part) => part.textContent.includes('PAC-905'))
      window.previousShiftShown = shown()
      new MutationObserver(() => { if (shown()) window.previousShiftShown = true })
        .observe(document.body, { subtree: true, childList: true, characterData: true })
    })

    // The late reading is newer than the visible revision, so the page reads its alerts and its history before it drops it.
    const lateParts = Promise.all([page.waitForResponse('**/api/v1/alerts'), page.waitForResponse('**/api/v1/history')])
    release()
    await lateParts
    for (let reading = 0; reading < 2; reading += 1) await page.waitForResponse('**/api/v1/queue')
    assert.equal(await page.evaluate(() => window.previousShiftShown), false)
    await seen(text(page, 'Nadie espera triage.'))
    assert.equal(await text(page, 'El turno activo cambió fuera de esta página.').count(), 0)
    const queue = await read(context, 'queue')
    assert.deepEqual([queue.runId, queue.revision, queue.waitingTriage], [active, 0, []])
  })

  journey('SCN-032 does not resend an event to the shift that another page started', async (context) => {
    const page = await openShift(context)
    await routeFirst(page, '**/api/v1/events', (route) => route.abort())
    await draft(page, { type: 'Llegada', patient: 'PAC-906', time: '09:00:00' })
    await confirm(page)
    await seen(text(page, uncertain))
    await goTo(page, 'Otro turno')
    assert.equal(await button(page, 'Iniciar otro turno').getAttribute('aria-disabled'), 'true')

    const other = await visit(context)
    await startShift(other, 'Turno vacío')
    await seen(text(other, 'Operación en vivo'))
    await openTool(page, 'Registrar')
    await button(page, 'Consultar antes de reenviar').click()
    await seen(text(page, 'El turno activo ya es otro. Reenviar la acción desde aquí la aplicaría en un turno que no ves.'))
    const resend = button(page, 'Reenviar la misma acción')
    assert.equal(await resend.getAttribute('aria-disabled'), 'true')
    await resend.click({ force: true })
    const queue = await read(context, 'queue')
    assert.deepEqual([queue.revision, queue.waitingTriage], [0, []])
  })

  journey('explains that an event reached a replay that another page opened', async (context) => {
    const page = await openShift(context)
    await draft(page, { type: 'Llegada', patient: 'PAC-907', time: '11:00:00' })
    let release
    const held = new Promise((resolve) => { release = resolve })
    await page.route('**/api/v1/queue', async (route) => {
      await held
      await route.continue()
    })
    const other = await visit(context)
    await seen(other.getByRole('heading', { name: 'Cola', exact: true }))
    await importFile(other, repeatedTriage)
    const before = await projections(context)

    const answer = page.waitForResponse('**/api/v1/events')
    await confirm(page)
    assert.equal((await answer).status(), 409)
    release()
    await seen(text(page, 'El turno activo es una reproducción de solo lectura y no admite esta acción. Nada cambió.'))
    assert.deepEqual(await projections(context), before)
  })

  /** Every delivery of an event from the page: its key and its content. */
  function deliveriesOf(page) {
    const deliveries = []
    page.on('request', (request) => {
      if (request.url().endsWith('/events')) deliveries.push([request.headers()['idempotency-key'], request.postData()])
    })
    return deliveries
  }

  journey('SCN-003 finds in the history an event whose answer was lost, without sending it again', async (context) => {
    const page = await openShift(context)
    const deliveries = deliveriesOf(page)
    await routeFirst(page, '**/api/v1/events', async (route) => {
      await route.fetch({ headers: { ...route.request().headers(), origin: address } })
      await route.abort()
    })
    await draft(page, { type: 'Llegada', patient: 'PAC-908', time: '09:00:00' })
    await confirm(page)
    await seen(text(page, uncertain))
    await button(page, 'Consultar antes de reenviar').click()
    await seen(text(lastResult(page), 'Aceptado: llegada de PAC-908.'))
    assert.equal(deliveries.length, 1)
    assert.equal((await projections(context)).transitions.length, 1)
  })

  journey('SCN-003 resends an event that never arrived with the same key, and it applies once', async (context) => {
    const page = await openShift(context)
    const deliveries = deliveriesOf(page)
    await routeFirst(page, '**/api/v1/events', (route) => route.abort())
    await draft(page, { type: 'Llegada', patient: 'PAC-909', time: '09:00:00' })
    await confirm(page)
    await seen(text(page, uncertain))
    await button(page, 'Consultar antes de reenviar').click()
    await seen(text(page, 'El historial del turno no muestra este envío. Puedes reenviarlo: conserva su clave y no se aplicará dos veces.'))
    await button(page, 'Reenviar la misma acción').click()
    await seen(text(lastResult(page), 'Aceptado: llegada de PAC-909.'))
    assert.equal(deliveries.length, 2)
    assert.deepEqual(deliveries[1], deliveries[0])
    assert.equal((await projections(context)).transitions.length, 1)
  })

  const titles = {
    CA1: 'CA1 · Orden de la cola',
    CA2: 'CA2 · Escalada por espera',
    CA3: 'CA3 · Evento repetido',
    CA4: 'CA4 · Alta antes del triage',
    CA5: 'CA5 · Camas con fallos transitorios',
    CA6: 'CA6 · Camas sin conexión',
    R7: 'R7 · Saturación',
    jornada: 'Jornada completa',
  }
  const slow = 90_000

  /** The three indicators of the recovery, as the person reads them. */
  const indicators = async (page) => [
    await factOf(page, 'Caída simulada de Camas').textContent(),
    await factOf(page, 'Pausa de despachos').textContent(),
    await factOf(page, 'Protección de camas').textContent(),
  ]

  /** The state of the recovery that the service reports for the three indicators. */
  async function controls(context) {
    const { simulationMode, paused, circuitOpen } = await read(context, 'queue')
    return [simulationMode, paused, circuitOpen]
  }

  /** The alerts that the service keeps for the active shift. */
  const alertsOf = async (context) => (await read(context, 'alerts')).items

  /** The box requests of the shift, as their table shows them. */
  const requestsOf = (page) => rows(page, 'Solicitudes de box')

  journey('W7 runs the cases from the console, reads their evidence and keeps every execution apart', async (context) => {
    const page = await openShift(context)
    const runs = []
    const startedRun = (await read(context, 'queue')).runId
    for (const [index, id] of ['CA1', 'CA2', 'CA3', 'CA4', 'R7'].entries()) {
      await runCase(page, titles[id])
      const region = evidenceOf(page, id, index + 1)
      await seen(text(region, 'Aprobado'))
      runs.push(await currentRun(context))
      assert.equal((await factsOf(region)).Turno, runs[index])
      const evidence = await read(context, `runs/${runs[index]}/evidence`)
      assert.deepEqual([evidence.status, evidence.caseId, evidence.source, evidence.mode], ['passed', id, 'case', 'live'])
      assert.deepEqual((await rows(page, 'Esperado y observado')).map((cells) => cells.slice(1)),
        evidence.checks.map(({ expected, observed }) => [expected, observed, 'Sí']))
      if (id === 'CA1') {
        assert.deepEqual(await rows(page, 'Cola de la ejecución'), [
          ['1', 'PAC-103', 'C2', 'Sin box'], ['2', 'PAC-104', 'C3 (original C4, escalada)', 'Sin box'], ['3', 'PAC-101', 'C3', 'Sin box'], ['4', 'PAC-102', 'C4', 'Sin box'],
        ])
      }
    }
    assert.equal(new Set(runs).size, 5)

    // The day cannot be run here: the case is blocked with its reason, and a block never passes.
    await runCase(page, titles.jornada)
    const day = evidenceOf(page, 'jornada', 6)
    await seen(text(day, 'Bloqueado'))
    const blocked = await factsOf(day)
    assert.deepEqual([blocked.Resultado, blocked.Motivo], ['Bloqueado', 'Falta el archivo de jornada.'])
    const dayRun = await currentRun(context)
    assert.equal((await read(context, `runs/${dayRun}/evidence`)).status, 'blocked')

    // Repeating a case is another run, and the earlier one is still there with its own evidence.
    await runCase(page, titles.CA1)
    const again = evidenceOf(page, 'CA1', 7)
    await seen(text(again, 'Aprobado'))
    const repeated = await currentRun(context)
    assert.equal(new Set([...runs, dayRun, repeated]).size, 7)
    await button(page, 'Ver la ejecución 1').click()
    const first = evidenceOf(page, 'CA1', 1)
    await seen(text(first, 'Aprobado'))
    assert.equal((await factsOf(first)).Turno, runs[0])
    assert.equal((await rows(page, 'Ejecuciones de esta pestaña')).length, 7)

    await button(page, 'Comparar ejecuciones').click()
    await eventually(async () => assert.deepEqual((await rows(page, 'Comparación de ejecuciones')).map((cells) => [cells[2], cells[3]]), [
      ...runs.map((run) => [run, 'Aprobado']), [dayRun, 'Bloqueado'], [repeated, 'Aprobado'],
    ]))

    // The export is the evidence of the execution that is on screen, with its case and its input.
    const link = page.getByRole('link', { name: 'Exportar la evidencia', exact: true })
    assert.equal(await link.getAttribute('download'), 'evidencia-CA1-ejecucion-1.json')
    const href = await link.getAttribute('href')
    const prefix = 'data:application/json;charset=utf-8,'
    assert.ok(href.startsWith(prefix))
    const exported = JSON.parse(decodeURIComponent(href.slice(prefix.length)))
    assert.deepEqual([exported.caseId, exported.execution, exported.evidence.runId, exported.evidence.status], ['CA1', 1, runs[0], 'passed'])
    assert.doesNotMatch(JSON.stringify(exported), /csrf|cookie/i)
  })

  journey('W5 W7 runs CA5 from the console and the history matches its three attempts', async (context) => {
    const page = await openShift(context)
    await runCase(page, titles.CA5)
    await seen(text(evidenceOf(page, 'CA5', 1), 'Aprobado'), slow)
    const run = await currentRun(context)
    const evidence = await read(context, `runs/${run}/evidence`)
    assert.deepEqual([evidence.status, evidence.caseId], ['passed', 'CA5'])
    assert.deepEqual((await rows(page, 'Esperado y observado')).map((cells) => cells.slice(1)),
      evidence.checks.map(({ expected, observed }) => [expected, observed, 'Sí']))

    await goTo(page, 'Solicitudes')
    await eventually(async () => {
      const [only, ...others] = await requestsOf(page)
      assert.deepEqual([others.length, only?.slice(1, 4)], [0, ['PAC-103', '3', 'Reserva confirmada']])
      assert.match(only[4], /^BOX-[A-Za-z0-9-]+, titular PAC-103$/)
      assert.equal(only[5], 'Sin aviso')
    }, slow)
    assert.equal(await factOf(page, 'Modo actual').textContent(), 'Falla dos veces y luego responde')

    const { metrics } = await read(context, 'history')
    assert.deepEqual([metrics.attempts, metrics.retries], [3, 2])
    await goTo(page, 'Actividad')
    assert.deepEqual([await factOf(page, 'Intentos de reserva').textContent(), await factOf(page, 'Reintentos').textContent()], ['3', '2'])
    assert.deepEqual((await alertsOf(context)).filter((alert) => alert.type === 'pending_box'), [])
  })

  journey('W5 W7 runs CA6 from another session, and the doubt stays pending with its alert and no closure', async (context) => {
    const page = await openShift(context)
    await runCase(page, titles.CA6)
    await seen(text(evidenceOf(page, 'CA6', 1), 'Aprobado'), slow)
    const run = await currentRun(context)
    const evidence = await read(context, `runs/${run}/evidence`)
    assert.deepEqual([evidence.status, evidence.caseId], ['passed', 'CA6'])

    await goTo(page, 'Solicitudes')
    await eventually(async () => {
      const [only, ...others] = await requestsOf(page)
      assert.deepEqual([others.length, only?.slice(1, 5)], [
        0,
        ['PAC-103', '3', 'Incierta: no se sabe si Camas reservó el box. No se infiere ausencia ni una caída general.', 'Pendiente: PAC-103 no tiene un box confirmado'],
      ])
      assert.match(only[5], /^Pendiente de box · PAC-103 · /)
    }, slow)
    assert.equal(await factOf(page, 'Modo actual').textContent(), 'Sin conexión')
    assert.equal(await page.getByRole('button', { name: /cierre|reautoriz|ausencia/i }).count(), 0)

    const { metrics } = await read(context, 'history')
    assert.deepEqual([metrics.attempts, metrics.retries], [3, 2])
    assert.equal((await alertsOf(context)).filter((alert) => alert.type === 'pending_box').length, 1)
    await goTo(page, 'Alertas')
    await eventually(async () => assert.equal((await alerts(page)).filter((alert) => alert.startsWith('Pendiente de box')).length, 1))
  })

  journey('W5 asks for the next box once, however many times the button is pressed', async (context) => {
    const page = await openShift(context)
    await record(page, { type: 'Llegada', patient: 'PAC-103', time: '00:50:00' })
    await record(page, { type: 'Triage', patient: 'PAC-103', time: '01:00:00', category: 'C2' })
    await goTo(page, 'Solicitudes')
    // The normal mode of the simulator draws its failures, so the number of attempts is fixed by choosing the mode of the success.
    await page.getByLabel('Modo del simulador', { exact: true }).selectOption({ label: 'Éxito' })
    await button(page, 'Aplicar el modo').click()
    await eventually(async () => assert.equal(await factOf(page, 'Modo actual').textContent(), 'Éxito'))
    const sent = []
    page.on('request', (request) => {
      if (request.method() === 'POST' && request.url().endsWith('/api/v1/dispatches')) sent.push(request.headers()['idempotency-key'])
    })
    const ask = button(page, 'Solicitar el siguiente box')
    await ask.click()
    await ask.click({ force: true })
    await ask.click({ force: true })
    await eventually(async () => {
      const [only, ...others] = await requestsOf(page)
      assert.deepEqual([others.length, only?.slice(1, 4)], [0, ['PAC-103', '1', 'Reserva confirmada']])
    }, slow)
    assert.equal(sent.length, 1)
    const queue = await read(context, 'queue')
    assert.deepEqual([queue.items.length, queue.items[0].boxStatus, queue.pendingOperations], [1, 'reserved', []])
  })

  journey('W4 W5 finds a visit with the keyboard and asks from the queue for the box of the one to call now', async (context) => {
    const page = await openShift(context)
    await startShift(page, 'Ejemplo aislado de las 11:05')
    await seen(page.getByRole('region', { name: 'Llamar ahora PAC-103', exact: true }))
    await goTo(page, 'Solicitudes')
    await page.getByLabel('Modo del simulador', { exact: true }).selectOption({ label: 'Éxito' })
    await button(page, 'Aplicar el modo').click()
    await eventually(async () => assert.equal(await factOf(page, 'Modo actual').textContent(), 'Éxito'))

    await goTo(page, 'Cola')
    await goTo(page, 'Actividad')
    await page.keyboard.press('Control+K')
    await page.keyboard.type('pac-102')
    await eventually(async () => assert.deepEqual((await rows(page, 'Cola de espera')).map((row) => row.slice(0, 2)), [['4', 'PAC-102']]))
    await page.keyboard.press('Control+A')
    await page.keyboard.press('Backspace')
    await eventually(async () => assert.equal((await rows(page, 'Cola de espera')).length, 4))

    const sent = []
    page.on('request', (request) => {
      if (request.method() === 'POST' && request.url().endsWith('/api/v1/dispatches')) sent.push(request.url())
    })
    await button(page, 'Solicitar box para PAC-103').dblclick()
    // The block moves to the next visit only because the service announces another one.
    await seen(page.getByRole('region', { name: 'Llamar ahora PAC-104', exact: true }), slow)
    await eventually(async () => {
      const { items, nextEligibleVisitId } = await read(context, 'queue')
      const reserved = items.filter(({ boxStatus }) => boxStatus === 'reserved').map(({ patientId }) => patientId)
      const next = items.find(({ visitId }) => visitId === nextEligibleVisitId)
      assert.deepEqual([reserved, next?.patientId], [['PAC-103'], 'PAC-104'])
    }, slow)
    assert.equal(sent.length, 1)
  })

  journey('W4 W5 shows first the plan of the floor, with each person in a room, the next one and the box that is reserved', async (context) => {
    const page = await openShift(context)
    await startShift(page, 'Ejemplo aislado de las 11:05')
    const plan = page.getByRole('group', { name: 'Plano de la urgencia', exact: true })
    await seen(plan)
    const people = (room) => plan.getByRole('region', { name: room }).getByRole('button')
    const isIn = async (room, names) => {
      for (const name of names) await seen(button(plan.getByRole('region', { name: room }), name))
      assert.equal(await people(room).count(), names.length)
    }
    await isIn(/^C2 /, ['PAC-103, C2, +35 min, sigue'])
    await isIn(/^C3 /, ['PAC-104, C3, +2 h 5 min', 'PAC-101, C3, +5 min'])
    await isIn(/^C4 /, ['PAC-102, C4, quedan 1 h'])
    await isIn(/^Boxes en uso /, [])
    await button(plan, 'PAC-104, C3, +2 h 5 min').click()
    await seen(page.getByRole('region', { name: 'Detalle de PAC-104', exact: true }))
    await button(page, 'Cerrar el detalle').click()

    await record(page, { type: 'Llegada', patient: 'PAC-900', time: '11:05:00' })
    await goTo(page, 'Cola', 'Plano')
    await button(plan, 'Preparar triage de PAC-900, espera hace 0 min').click()
    await eventually(async () => assert.equal(await page.getByLabel('Tipo de evento', { exact: true }).locator('option:checked').textContent(), 'Triage'))

    await goTo(page, 'Solicitudes')
    await page.getByLabel('Modo del simulador', { exact: true }).selectOption({ label: 'Éxito' })
    await button(page, 'Aplicar el modo').click()
    await eventually(async () => assert.equal(await factOf(page, 'Modo actual').textContent(), 'Éxito'))
    await goTo(page, 'Cola', 'Plano')
    await button(page, 'Solicitar box para PAC-103').click()
    // The person keeps the chair until the care starts, and the box shows for whom it is.
    await seen(plan.getByRole('region', { name: 'Boxes en uso 1', exact: true }).getByRole('button', { name: /^BOX-\S+ reservado para PAC-103$/ }), slow)
    await seen(people(/^C2 /).and(page.getByRole('button', { name: /^PAC-103, C2, \+35 min, BOX-\S+ reservado, aún en espera$/ })))
    await seen(button(plan, 'PAC-104, C3, +2 h 5 min, sigue'))
  })

  journey('W6 goes through the outage, the pause, two hours, the restore and the explicit resume', async (context) => {
    const page = await openShift(context)
    await record(page, { type: 'Llegada', patient: 'PAC-103', time: '01:00:00' })
    await record(page, { type: 'Triage', patient: 'PAC-103', time: '01:00:00', category: 'C2' })
    await goTo(page, 'Recuperación')
    const states = (expected) => eventually(async () => assert.deepEqual(await indicators(page), expected))
    await states(['No activa', 'No activa', 'Cerrada'])

    await button(page, 'Activar la caída').click()
    await seen(text(page, 'Caída simulada activa. La pausa no está activa.'))
    await states(['Activa', 'No activa', 'Cerrada'])
    assert.deepEqual(await controls(context), ['offline', false, false])

    await button(page, 'Pausar despachos').click()
    await seen(text(page, 'Despachos en pausa. La caída y la protección no cambiaron.'))
    await states(['Activa', 'Activa', 'Cerrada'])
    assert.deepEqual(await controls(context), ['offline', true, false])

    // Two hours later the alerts and the clock have moved, and the events still arrive.
    await goTo(page, 'Alertas')
    await openTool(page, 'Reloj')
    await button(page, 'Avanzar 2 horas').click()
    await seen(text(page, 'El reloj del turno marca 16-12-2026 03:00:00.'))
    await goTo(page, 'Alertas')
    await eventually(async () => assert.deepEqual(await alerts(page), ['Exceso del objetivo · PAC-103 · 01:10:01']))
    await record(page, { type: 'Llegada', patient: 'PAC-902', time: '03:00:00' })

    await goTo(page, 'Recuperación')
    await button(page, 'Restaurar el servicio').click()
    await seen(text(page, 'Servicio restablecido. La protección no se cierra por restaurar. La pausa sigue activa.'))
    await states(['No activa', 'Activa', 'Cerrada'])
    assert.deepEqual(await controls(context), ['normal', true, false])

    const reconciled = page.waitForResponse((answer) => answer.url().endsWith('/api/v1/control') && answer.request().postData().includes('reconcile'))
    await button(page, 'Conciliar').click()
    assert.equal((await reconciled).status(), 200)
    await states(['No activa', 'Activa', 'Cerrada'])
    assert.deepEqual((await read(context, 'queue')).pendingOperations, [])

    // Resuming is explicit: it asks first, Escape gives the focus back, and no order goes out because of it.
    await button(page, 'Reanudar despachos').click()
    await seen(page.getByRole('group', { name: 'Confirmar la reanudación', exact: true }))
    await page.keyboard.press('Escape')
    assert.equal(await page.evaluate(() => document.activeElement?.textContent), 'Reanudar despachos')
    assert.equal((await read(context, 'queue')).paused, true)
    await button(page, 'Reanudar despachos').click()
    await button(page, 'Reanudar los despachos').click()
    await seen(text(page, 'Despachos reanudados para las visitas elegibles. Las dudas siguen bloqueadas y nada se duplica.'))
    await states(['No activa', 'No activa', 'Cerrada'])
    assert.deepEqual(await controls(context), ['normal', false, false])
    assert.deepEqual((await read(context, 'queue')).pendingOperations, [])
    await goTo(page, 'Solicitudes')
    await seen(text(page, 'El turno no tiene solicitudes de box.'))
  })

  journey('W6 does not announce a restoration while the simulator keeps Camas offline', async (context) => {
    const page = await openShift(context)
    await goTo(page, 'Solicitudes')
    await page.getByLabel('Modo del simulador', { exact: true }).selectOption({ label: 'Sin conexión' })
    await button(page, 'Aplicar el modo').click()
    await eventually(async () => assert.equal(await factOf(page, 'Modo actual').textContent(), 'Sin conexión'))

    // The outage comes from the mode of the simulator, so there is nothing to restore.
    await goTo(page, 'Recuperación')
    await eventually(async () => assert.deepEqual(await indicators(page), ['Activa', 'No activa', 'Cerrada']))
    await button(page, 'Restaurar el servicio').click()
    await seen(text(page, 'Camas sigue sin conexión. Esa caída viene del modo del simulador y restaurar el servicio no la termina: cambia el modo en Boxes, en «Solicitudes». La pausa no está activa.'))
    assert.equal(await page.getByText(/Servicio restablecido/).count(), 0)
    assert.deepEqual(await indicators(page), ['Activa', 'No activa', 'Cerrada'])
    assert.deepEqual(await controls(context), ['offline', false, false])
  })

  journey('keeps the draft, the focus and the caret while the shift moves under the form', async (context) => {
    const page = await openShift(context)
    await openTool(page, 'Registrar')
    const patient = page.getByLabel('Paciente', { exact: true })
    await patient.click()
    await page.keyboard.type('PAC-99')
    await page.keyboard.press('ArrowLeft')
    const field = await patient.evaluate((input) => [input === document.activeElement, input.value, input.selectionStart])
    assert.deepEqual(field, [true, 'PAC-99', 5])

    const other = await visit(context)
    await record(other, { type: 'Llegada', patient: 'PAC-910', time: '09:00:00' })
    await page.bringToFront()
    await eventually(async () => assert.equal((await factsOf(page.locator('main > header')))['Hora simulada del turno'], '16-12-2026 09:00:00'))
    assert.deepEqual(await patient.evaluate((input) => [input === document.activeElement, input.value, input.selectionStart]), field)
    await page.keyboard.type('1')
    assert.equal(await patient.inputValue(), 'PAC-919')
  })

  journey('opens a shift, registers an event and moves the clock with the keyboard only', async (context) => {
    const page = await visit(context)
    await seen(button(page, 'Abrir turno'))
    await tabTo(page, 'button', 'Abrir turno')
    await page.keyboard.press('Enter')
    await seen(page.getByRole('heading', { name: 'Cola', exact: true }))

    await tabTo(page, 'button', 'Escenarios', 'Shift+Tab')
    await page.keyboard.press('Enter')
    await tabTo(page, 'button', 'Otro turno')
    await page.keyboard.press('Enter')
    await tabTo(page, 'button', 'Iniciar otro turno')
    await page.keyboard.press('Enter')
    await seen(page.getByRole('group', { name: 'Confirmar otro turno' }))
    await page.keyboard.press('Escape')
    await tabTo(page, 'button', 'Iniciar otro turno')

    await tabTo(page, 'button', 'Registrar', 'Shift+Tab')
    await page.keyboard.press('Enter')
    await tabTo(page, 'textbox', 'Paciente')
    await page.keyboard.type('PAC-920')
    await tabTo(page, 'button', 'Confirmar llegada')
    await page.keyboard.press('Enter')
    await seen(text(lastResult(page), 'Aceptado: llegada de PAC-920.'))

    // Escape closes the form and the focus goes back to the control that opened it, with the other tool next to it.
    await page.keyboard.press('Escape')
    await tabTo(page, 'button', 'Registrar')
    await tabTo(page, 'button', 'Reloj')
    await page.keyboard.press('Enter')
    await tabTo(page, 'button', 'Avanzar 1 segundo')
    await page.keyboard.press('Enter')
    await seen(text(page, 'El reloj del turno marca 16-12-2026 00:00:01.'))
  })

  /** An instant of the service as the console writes it, in the zone of Santiago, which in December is three hours behind UTC. */
  const wallOf = (instant) => {
    const [date, time] = new Date(Date.parse(instant) - 3 * 3_600_000).toISOString().slice(0, 19).split('T')
    return `${date.split('-').reverse().join('-')} ${time}`
  }

  /** The head of the shift as the console shows it, against the queue that the service answers. */
  const agreeOnHead = (context, page, kind) => eventually(async () => {
    const queue = await read(context, 'queue')
    const status = page.getByRole('group', { name: 'Estado del turno' })
    assert.deepEqual({ ...await factsOf(status), ...await factsOf(status, 1) }, {
      'Hora simulada del turno': wallOf(queue.simulatedAt), 'Tipo de turno': kind, Revisión: String(queue.revision),
    })
  })

  /**
   * The three indicators of the recovery, against the state that the service reports and, when the test has one, the
   * state that it expects.
   */
  async function agreeOnRecovery(context, page, expected) {
    const [mode, paused, open] = await controls(context)
    if (expected) assert.deepEqual([mode, paused, open], expected)
    await eventually(async () => assert.deepEqual(await indicators(page), [
      mode === 'offline' ? 'Activa' : 'No activa', paused ? 'Activa' : 'No activa', open ? 'Abierta' : 'Cerrada',
    ]))
  }

  const waitingLine = elevenOhFive.screen.map(([position, patient, category, , box]) =>
    [position, patient, category.replace(/^C3 desde C4$/, 'C3 (original C4, escalada)'), box])

  /** What each case of the criteria must observe, as the criteria give it and not as the service reads it. */
  const criteria = {
    CA1: { checks: { order: 'PAC-103,PAC-104,PAC-101,PAC-102', categories: '2,3,3,4' }, visits: 4, orders: [0, 0], queue: waitingLine },
    CA2: {
      checks: {
        patientId: 'PAC-104', category: '3', originalCategory: '4', waitSeconds: '14700', escalations: '1',
        reason: 'escalada de C4 a C3: espera 245 min > 2 x 120 min',
      },
      visits: 4,
      orders: [0, 0],
      queue: waitingLine,
    },
    CA3: { checks: { duplicates: '1', visits: '1', transitions: '2', overdueAlerts: '1' }, visits: 1, orders: [0, 0] },
    CA4: { checks: { rejected: '1', waitingTriage: '1', transitions: '1' }, visits: 0, orders: [0, 0] },
    CA5: {
      checks: { attempts: '3', retries: '2', distinctKeys: '1', reservations: '1', pendingAlerts: '0', status: 'reserved' },
      visits: 1,
      orders: [3, 2],
    },
    CA6: {
      checks: {
        attempts: '3', retries: '2', distinctKeys: '1', reservations: '0', pendingAlerts: '1', status: 'pending', resolution: 'uncertain',
        visible: 'true',
      },
      visits: 1,
      orders: [3, 2],
    },
  }

  /** The evidence of a case on the screen, against the evidence that the service keeps and the values of the criteria. */
  async function agreeOnCase(context, page, id, number) {
    const wanted = criteria[id]
    const region = evidenceOf(page, id, number)
    await seen(text(region, 'Aprobado'), slow)
    const run = await currentRun(context)
    const checks = Object.entries(wanted.checks)
    await eventually(async () => {
      const evidence = await read(context, `runs/${run}/evidence`)
      assert.deepEqual([evidence.status, evidence.caseId, evidence.source, evidence.mode], ['passed', id, 'case', 'live'])
      assert.deepEqual(evidence.checks.map(({ name, expected, observed, passed }) => [name, expected, observed, passed]),
        checks.map(([name, value]) => [name, value, value, true]))
      const { metrics } = evidence.history
      assert.deepEqual([evidence.queue.items.length, metrics.attempts, metrics.retries], [wanted.visits, ...wanted.orders])

      const shown = await rows(page, 'Esperado y observado')
      assert.deepEqual(shown.map(([name, expected, observed, matches]) => [name.match(/\((\w+)\)$/)?.[1], expected, observed, matches]),
        checks.map(([name, value]) => [name, value, value, 'Sí']))
      assert.deepEqual(shown.map((cells) => cells.slice(1)), evidence.checks.map(({ expected, observed }) => [expected, observed, 'Sí']))
      const facts = await factsOf(region)
      assert.deepEqual([facts.Caso, facts.Turno, facts.Revisión, facts.Resultado], [id, run, String(evidence.revision), 'Aprobado'])
      assert.deepEqual(await factsOf(region, 1), {
        'Visitas en la cola': String(wanted.visits),
        Alertas: String(evidence.alerts.items.length),
        Transiciones: String(evidence.history.transitions.length),
        'Intentos de reserva': String(wanted.orders[0]),
        Reintentos: String(wanted.orders[1]),
      })
    })
    await seen(text(region, 'Sin diferencias: lo observado coincide con lo esperado.'))
    if (wanted.queue) assert.deepEqual(await rows(page, 'Cola de la ejecución'), wanted.queue)
    return run
  }

  /** What each case leaves in the parts that a person reads next, read with the same hands. */
  const afterCase = {
    async CA1(context, page, device) {
      await compareCut(context, page, elevenOhFive, (here, view) => device.goTo(here, view))
      assert.equal((await factsOf(page.locator('main > header')))['Hora simulada del turno'], `16-12-2026 ${elevenOhFive.time}`)
      await device.goTo(page, 'Actividad')
      const { metrics } = await read(context, 'history')
      assert.deepEqual([metrics.overdueVisits, metrics.excessSeconds], [3, 9_900])
      assert.deepEqual(
        [await factOf(page, 'Visitas que superaron su objetivo').textContent(), await factOf(page, 'Exceso acumulado').textContent()],
        ['3', '2 h 45 min'],
      )
    },
    async CA2(context, page, device) {
      await compareCut(context, page, elevenOhFive, (here, view) => device.goTo(here, view))
      await device.press(page, 'button', 'PAC-104')
      await seen(text(page, 'escalada de C4 a C3: espera 245 min > 2 x 120 min'))
    },
    async CA3(context, page, device) {
      await device.goTo(page, 'Cola')
      const { items } = await read(context, 'queue')
      assert.deepEqual(items.map((item) => item.patientId), ['PAC-101'])
      await eventually(async () => assert.deepEqual((await rows(page, 'Cola de espera')).map((row) => row[1]), ['PAC-101']))
      await device.goTo(page, 'Actividad')
      await eventually(async () => {
        const kinds = (await rows(page, 'Otras anotaciones')).map(([, kind]) => kind)
        assert.equal(kinds.filter((kind) => kind === 'Duplicado').length, 1)
      })
    },
    async CA4(context, page, device) {
      await device.goTo(page, 'Cola')
      const queue = await read(context, 'queue')
      assert.deepEqual([queue.items, queue.waitingTriage.map((person) => person.patientId)], [[], ['PAC-104']])
      await seen(button(page, 'Preparar triage de PAC-104'))
      assert.deepEqual(await rows(page, 'Cola de espera'), [])
      await device.goTo(page, 'Actividad')
      await eventually(async () => {
        const refused = (await rows(page, 'Otras anotaciones')).filter(([, kind]) => kind === 'Rechazado')
        assert.deepEqual(refused.map(([, , patient]) => patient), ['PAC-104'])
      })
    },
    async CA5(context, page, device) {
      await device.goTo(page, 'Solicitudes')
      await eventually(async () => {
        const [only, ...others] = await requestsOf(page)
        assert.deepEqual([others.length, only?.slice(1, 4)], [0, ['PAC-103', '3', 'Reserva confirmada']])
        assert.match(only[4], /^BOX-[A-Za-z0-9-]+, titular PAC-103$/)
        assert.equal(only[5], 'Sin aviso')
      }, slow)
      assert.equal(await factOf(page, 'Modo actual').textContent(), 'Falla dos veces y luego responde')
      const queue = await read(context, 'queue')
      assert.deepEqual([queue.simulationMode, queue.items.length, queue.items[0].boxStatus], ['fail_twice', 1, 'reserved'])
      assert.deepEqual((await alertsOf(context)).filter((alert) => alert.type === 'pending_box'), [])
      await device.goTo(page, 'Actividad')
      assert.deepEqual([await factOf(page, 'Intentos de reserva').textContent(), await factOf(page, 'Reintentos').textContent()], ['3', '2'])
    },
    async CA6(context, page, device) {
      await device.goTo(page, 'Solicitudes')
      await eventually(async () => {
        const [only, ...others] = await requestsOf(page)
        assert.deepEqual([others.length, only?.slice(1, 5)], [
          0,
          ['PAC-103', '3', 'Incierta: no se sabe si Camas reservó el box. No se infiere ausencia ni una caída general.', 'Pendiente: PAC-103 no tiene un box confirmado'],
        ])
        assert.match(only[5], /^Pendiente de box · PAC-103 · /)
      }, slow)
      assert.equal(await factOf(page, 'Modo actual').textContent(), 'Sin conexión')
      assert.equal(await page.getByRole('button', { name: /cierre|reautoriz|ausencia/i }).count(), 0)
      assert.equal((await alertsOf(context)).filter((alert) => alert.type === 'pending_box').length, 1)
      await device.goTo(page, 'Alertas')
      await eventually(async () => assert.equal((await alerts(page)).filter((alert) => alert.startsWith('Pendiente de box')).length, 1))
      await device.goTo(page, 'Recuperación')
      await agreeOnRecovery(context, page)
      assert.equal((await controls(context))[0], 'offline')
    },
  }

  /**
   * SCN-010. An evaluator opens a shift, registers events, moves the clock, causes the failures of Camas, recovers and
   * runs the six cases of the criteria with the hands that a device gives. After each action the screen says what the
   * service says and what the criteria expect.
   */
  async function operate(context, device) {
    await device.watch(context)
    const page = await visit(context)
    await device.open(page)
    await agreeOnHead(context, page, 'Operación en vivo')
    await seen(text(page, 'La cola está vacía.'))
    const opened = await read(context, 'queue')
    assert.deepEqual([opened.mode, opened.items, opened.waitingTriage, opened.inCare, opened.pendingOperations], ['live', [], [], [], []])
    assert.deepEqual(await controls(context), ['normal', false, false])

    // The arrival of a patient, and her triage a moment later, with the fields of the form written one by one.
    await device.openTool(page, 'Registrar')
    await device.write(page, 'Paciente', 'PAC-103')
    await device.write(page, 'Fecha y hora del turno', '2026-12-16 01:00:00')
    await device.press(page, 'button', 'Confirmar llegada')
    await seen(text(lastResult(page), 'Aceptado: llegada de PAC-103.'))
    const arrived = await read(context, 'queue')
    assert.deepEqual(arrived.waitingTriage.map((person) => person.patientId), ['PAC-103'])
    assert.equal((await read(context, 'history')).transitions.length, 1)
    await device.goTo(page, 'Cola')
    await seen(button(page, 'Preparar triage de PAC-103'))
    await agreeOnHead(context, page, 'Operación en vivo')
    assert.equal((await factsOf(page.locator('main > header')))['Hora simulada del turno'], '16-12-2026 01:00:00')

    await device.openTool(page, 'Registrar')
    await device.choose(page, 'Tipo de evento', 'Triage')
    await device.write(page, 'Paciente', 'PAC-103')
    await device.pick(page, 'C2 Muy urgente')
    await device.write(page, 'Fecha y hora del turno', '2026-12-16 01:00:00')
    await device.press(page, 'button', 'Confirmar triage')
    await seen(text(lastResult(page), 'Aceptado: triage de PAC-103.'))
    const triaged = await read(context, 'queue')
    const [queued] = triaged.items
    assert.deepEqual(
      [triaged.items.length, triaged.waitingTriage.length, queued.patientId, queued.category, queued.targetSeconds, queued.waitSeconds, queued.excessSeconds],
      [1, 0, 'PAC-103', 2, 600, 0, 0],
    )
    assert.equal((await read(context, 'history')).transitions.length, 2)
    await device.goTo(page, 'Cola')
    await eventually(async () => assert.deepEqual(await rows(page, 'Cola de espera'), [
      ['1', 'PAC-103', 'C2', 'Sigue', 'Sin box', '0 min', 'quedan 10 min'],
    ]))
    assert.equal(triaged.nextEligibleVisitId, queued.visitId)

    // The clock moves by seconds, by a step and until an hour. A visit is over its target one second after it, not before.
    await device.openTool(page, 'Reloj')
    const clockIs = async (time) => {
      await seen(text(page, `El reloj del turno marca 16-12-2026 ${time}.`))
      assert.equal(wallOf((await read(context, 'queue')).simulatedAt), `16-12-2026 ${time}`)
    }
    await device.write(page, 'Segundos', '300')
    await device.press(page, 'button', 'Avanzar segundos')
    await clockIs('01:05:00')
    await device.press(page, 'button', 'Avanzar 5 minutos')
    await clockIs('01:10:00')
    await device.goTo(page, 'Alertas')
    await seen(text(page, 'El turno no tiene alertas.'))
    assert.deepEqual(await alertsOf(context), [])
    await device.openTool(page, 'Reloj')
    await device.press(page, 'button', 'Avanzar 1 segundo')
    await clockIs('01:10:01')
    await device.goTo(page, 'Alertas')
    await eventually(async () => assert.deepEqual(await alerts(page), ['Exceso del objetivo · PAC-103 · 01:10:01']))
    await device.openTool(page, 'Reloj')
    await device.write(page, 'Avanzar hasta', '2026-12-16 03:00:00')
    await device.press(page, 'button', 'Avanzar hasta esa hora')
    await clockIs('03:00:00')
    await device.goTo(page, 'Alertas')
    await eventually(async () => assert.deepEqual(await alerts(page), ['Exceso del objetivo · PAC-103 · 01:10:01']))
    assert.deepEqual((await alertsOf(context)).map((alert) => [alert.type, alert.patientId, wallOf(alert.at)]), [
      ['overdue', 'PAC-103', '16-12-2026 01:10:01'],
    ])
    await device.goTo(page, 'Cola')
    await eventually(async () => assert.deepEqual(await rows(page, 'Cola de espera'), [
      ['1', 'PAC-103', 'C2', 'Sigue', 'Sin box', '2 h', '+1 h 50 min'],
    ]))
    assert.deepEqual((await read(context, 'queue')).items.map((item) => [item.waitSeconds, item.excessSeconds]), [[7200, 6600]])
    await agreeOnHead(context, page, 'Operación en vivo')

    // The outage, the pause, the restoration, the reconciliation and the explicit resumption.
    await device.goTo(page, 'Recuperación')
    await agreeOnRecovery(context, page, ['normal', false, false])
    await device.press(page, 'button', 'Activar la caída')
    await seen(text(page, 'Caída simulada activa. La pausa no está activa.'))
    await agreeOnRecovery(context, page, ['offline', false, false])
    await device.press(page, 'button', 'Pausar despachos')
    await seen(text(page, 'Despachos en pausa. La caída y la protección no cambiaron.'))
    await agreeOnRecovery(context, page, ['offline', true, false])
    await device.press(page, 'button', 'Restaurar el servicio')
    await seen(text(page, 'Servicio restablecido. La protección no se cierra por restaurar. La pausa sigue activa.'))
    await agreeOnRecovery(context, page, ['normal', true, false])
    const reconciled = page.waitForResponse((answer) => answer.url().endsWith('/api/v1/control') && answer.request().postData().includes('reconcile'))
    await device.press(page, 'button', 'Conciliar')
    assert.equal((await reconciled).status(), 200)
    await agreeOnRecovery(context, page, ['normal', true, false])
    assert.deepEqual((await read(context, 'queue')).pendingOperations, [])

    await device.press(page, 'button', 'Reanudar despachos')
    await seen(page.getByRole('group', { name: 'Confirmar la reanudación', exact: true }))
    await device.leave(page)
    assert.equal(await page.evaluate(() => document.activeElement?.textContent), 'Reanudar despachos')
    assert.equal((await read(context, 'queue')).paused, true)
    await device.press(page, 'button', 'Reanudar despachos')
    await device.press(page, 'button', 'Reanudar los despachos')
    await seen(text(page, 'Despachos reanudados para las visitas elegibles. Las dudas siguen bloqueadas y nada se duplica.'))
    await agreeOnRecovery(context, page, ['normal', false, false])
    assert.deepEqual((await read(context, 'queue')).pendingOperations, [])

    // The simulator of Camas is the other way to fail, and restoring the service does not end it.
    await device.goTo(page, 'Solicitudes')
    await device.choose(page, 'Modo del simulador', 'Sin conexión')
    await device.press(page, 'button', 'Aplicar el modo')
    await eventually(async () => assert.equal(await factOf(page, 'Modo actual').textContent(), 'Sin conexión'))
    await device.goTo(page, 'Recuperación')
    await agreeOnRecovery(context, page, ['offline', false, false])
    await device.press(page, 'button', 'Restaurar el servicio')
    const stays = 'Camas sigue sin conexión. Esa caída viene del modo del simulador y restaurar el servicio no la termina: cambia el modo en Boxes, en «Solicitudes». La pausa no está activa.'
    await seen(text(page, stays))
    await agreeOnRecovery(context, page, ['offline', false, false])
    assert.deepEqual(await page.locator('.places p.result:visible').allTextContents(), [stays])
    await device.goTo(page, 'Solicitudes')
    await device.choose(page, 'Modo del simulador', 'Normal')
    await device.press(page, 'button', 'Aplicar el modo')
    await eventually(async () => assert.equal(await factOf(page, 'Modo actual').textContent(), 'Normal'))
    await device.goTo(page, 'Recuperación')
    await agreeOnRecovery(context, page, ['normal', false, false])

    // The six cases, each one in a shift of its own, and then the executions of this tab side by side.
    const runs = []
    const startedRun = (await read(context, 'queue')).runId
    for (const [index, id] of ['CA1', 'CA2', 'CA3', 'CA4', 'CA5', 'CA6'].entries()) {
      await device.goTo(page, 'Casos')
      await device.pick(page, titles[id])
      await device.press(page, 'button', 'Ejecutar el caso elegido')
      if (index === 0) {
        // The first time the person thinks it over: leaving the question runs nothing and gives the focus back.
        await seen(page.getByRole('group', { name: 'Confirmar la ejecución de CA1', exact: true }))
        await device.leave(page)
        assert.equal(await page.evaluate(() => document.activeElement?.textContent), 'Ejecutar el caso elegido')
        assert.equal((await read(context, 'queue')).runId, startedRun)
        await device.press(page, 'button', 'Ejecutar el caso elegido')
      }
      await device.press(page, 'button', 'Ejecutar y dejar este turno')
      runs.push(await agreeOnCase(context, page, id, index + 1))
      await agreeOnHead(context, page, 'Caso de los criterios, ejecución aislada')
      await afterCase[id](context, page, device)
    }
    assert.equal(new Set(runs).size, 6)

    await device.goTo(page, 'Casos')
    assert.deepEqual((await rows(page, 'Ejecuciones de esta pestaña')).map(([number, id, run]) => [number, id, run]),
      runs.map((run, index) => [String(index + 1), `CA${index + 1}`, run]))
    await device.press(page, 'button', 'Ver la ejecución 1')
    const first = evidenceOf(page, 'CA1', 1)
    await seen(text(first, 'Aprobado'))
    assert.equal((await factsOf(first)).Turno, runs[0])
    await device.press(page, 'button', 'Comparar ejecuciones')
    const evidences = await Promise.all(runs.map((run) => read(context, `runs/${run}/evidence`)))
    await eventually(async () => assert.deepEqual(await rows(page, 'Comparación de ejecuciones'), evidences.map((evidence, index) => {
      const total = Object.keys(criteria[evidence.caseId].checks).length
      return [String(index + 1), evidence.caseId, runs[index], 'Aprobado', `${total} de ${total}`, 'Ninguna']
    })))
    assert.deepEqual(evidences.map((evidence) => evidence.checks.filter(({ passed }) => passed).length),
      evidences.map((evidence) => evidence.checks.length))
    await device.find(page, 'link', 'Exportar la evidencia')
    assert.equal(await page.getByRole('link', { name: 'Exportar la evidencia', exact: true }).getAttribute('download'), 'evidencia-CA1-ejecucion-1.json')
    await device.verify(page)
  }

  journey('SCN-010 an evaluator with the keyboard only operates events, the clock, failures, recovery and the six cases',
    (context) => operate(context, keyboard))

  journey('SCN-010 an evaluator with a finger on a screen of 320 pixels operates the same with taps',
    (context) => operate(context, touch), { viewport: { width: 320, height: 640 }, hasTouch: true })

  for (const [name, options] of [
    ['a width of 320 pixels', { viewport: { width: 320, height: 640 } }],
    ['a zoom of 200 %', { viewport: { width: 640, height: 400 }, deviceScaleFactor: 2 }],
  ]) {
    journey(`covers no control and needs no sideways scroll with ${name}`, async (context) => {
      const page = await openShift(context)
      const inCare = { patient: 'PAC-931', time: '08:00:00' }
      await record(page, { type: 'Llegada', ...inCare })
      await record(page, { type: 'Triage', ...inCare, category: 'C4' })
      await record(page, { type: 'Inicio de atención', ...inCare, box: 'BOX-1' })
      await record(page, { type: 'Llegada', patient: 'PAC-932', time: '08:00:00' })
      await record(page, { type: 'Triage', patient: 'PAC-932', time: '08:00:00', category: 'C5' })
      await goTo(page, 'Cola')
      await button(page, 'PAC-932').click()
      await seen(page.getByRole('region', { name: 'Detalle de PAC-932' }))
      const isClear = async (what) => assert.deepEqual([await sidewaysScroll(page), await covered(page)], [0, []], what)
      await isClear('the detail of a visit')
      for (const layout of ['Plano', 'Lista', 'Horizonte']) {
        await goTo(page, 'Cola', layout)
        await isClear(layout)
      }
      for (const part of parts) {
        await goTo(page, part)
        await isClear(part)
      }
      for (const tool of Object.keys(tools)) {
        await openTool(page, tool)
        await isClear(tool)
      }
    }, options)
  }
})
