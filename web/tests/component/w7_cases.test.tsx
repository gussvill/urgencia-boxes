import { cleanup, render, screen, waitFor, within } from '@testing-library/react'
import { describe, expect, it, vi } from 'vitest'
import { App } from '../../src/App'
import type { Evidence } from '../../src/api/contract'
import { cases, inputOf, type CaseId } from '../../src/state/cases'
import { boxShift, caseOne } from '../support/boxes'
import { announced, explanationOf, facts, goTo, kindOfShift, openConsole, rows } from '../support/console'
import { answer, LostAnswer, refusal, type Service, type Shift } from '../support/service'
import { at, example, shift, waiting } from '../support/shift'

type User = Awaited<ReturnType<typeof openConsole>>['user']
type Run = { shift: Shift; evidence: Evidence }

const titleOf = (id: CaseId) => cases.find((one) => one.id === id)?.title ?? id
const trigger = () => screen.getByRole('button', { name: 'Ejecutar el caso elegido' })
const regionOf = (id: CaseId, number: number) => screen.findByRole('region', { name: `Evidencia de ${id}, ejecución ${number}` })
const listOf = (region: HTMLElement, name: string) =>
  within(within(region).getByRole('list', { name })).getAllByRole('listitem').map((item) => item.textContent)

async function runCase(user: User, id: CaseId) {
  await goTo(user, 'Casos')
  await user.click(screen.getByRole('radio', { name: titleOf(id) }))
  await user.click(trigger())
  await user.click(within(screen.getByRole('group', { name: `Confirmar la ejecución de ${id}` })).getByRole('button', { name: 'Ejecutar y dejar este turno' }))
}

/** The service opens one run for each execution, in the order that the test gives. Another one is over the quota. */
function opens(service: Service, ...runs: Run[]) {
  let next = 0
  service.on('runCase', () => {
    const run = runs[next]
    next += 1
    if (!run) return refusal(429, 'run_quota')
    service.shift = run.shift
    service.evidence.set(run.shift.queue.runId, run.evidence)
    return answer(202, { runId: run.shift.queue.runId })
  })
}

/** CA1 that does not pass: PAC-104 comes first, there is one alert and no transition. */
function failedOne(runId: string, revision: number): Run {
  const built = shift(revision, {
    runId,
    time: '11:05:00',
    items: [
      waiting('PAC-104', 3, '07:00:00', 14700, 7500),
      waiting('PAC-103', 2, '10:20:00', 2700, 2100),
      waiting('PAC-101', 3, '10:00:00', 3900, 300),
      waiting('PAC-102', 4, '10:05:00', 3600, 0),
    ],
    alerts: [{ type: 'overdue', patientId: 'PAC-103', at: at('10:30:01') }],
  })
  return {
    shift: built,
    evidence: {
      runId,
      revision,
      mode: 'live',
      source: 'case',
      caseId: 'CA1',
      status: 'failed',
      checks: [
        { name: 'order', passed: false, expected: 'PAC-103,PAC-104,PAC-101,PAC-102', observed: 'PAC-104,PAC-103,PAC-101,PAC-102' },
        { name: 'categories', passed: true, expected: '2,3,3,4', observed: '2,3,3,4' },
      ],
      queue: built.queue,
      alerts: built.alerts,
      history: built.history,
    },
  }
}

const lostOpening = 'El turno activo es otro y puede ser el que pidió esta acción. Si el envío original llegó, reenviarla con su clave '
  + 'devuelve ese mismo turno. Si no llegó, abre uno nuevo que reemplaza al activo.'

const checkOf: Record<CaseId, string> = { CA1: 'order', CA2: 'patientId', CA3: 'duplicates', CA4: 'rejected', CA5: 'attempts', CA6: 'attempts', R7: 'alerts', jornada: 'rows' }

/** Any case with one failed check, which is enough to see that the console shows the case that ran. */
function plain(id: CaseId, runId: string): Run {
  return {
    shift: shift(2, { runId }),
    evidence: {
      runId,
      revision: 2,
      mode: 'live',
      source: 'case',
      caseId: id,
      status: 'failed',
      checks: [{ name: checkOf[id], passed: false, expected: '1', observed: '2' }],
    },
  }
}

describe('W7 · the cases are run from the console, each one in a shift of its own', () => {
  it('runs CA1 after a confirmation and shows its input, what was expected and what was observed', async () => {
    const one = caseOne('run-11')
    const { service, user } = await openConsole(example.atTheLimit)
    opens(service, one)
    await runCase(user, 'CA1')
    const region = await regionOf('CA1', 1)
    await within(region).findByText('Aprobado')

    expect(service.requests('runCase').map((request) => [request.target, request.body])).toEqual([['CA1', {}]])
    expect(kindOfShift()).toBe('Caso de los criterios, ejecución aislada')
    expect(facts(region)).toEqual({
      Caso: 'CA1',
      Turno: 'run-11',
      Revisión: '11',
      Resultado: 'Aprobado',
      'Visitas en la cola': '4',
      Alertas: '3',
      Transiciones: '9',
      'Intentos de reserva': '0',
      Reintentos: '0',
    })
    expect(within(region).getByText(inputOf('CA1'))).toBeTruthy()
    expect(within(region).getByText('Este es el turno activo.')).toBeTruthy()
    expect(rows('Esperado y observado')).toEqual([
      ['Orden de la cola (order)', 'PAC-103,PAC-104,PAC-101,PAC-102', 'PAC-103,PAC-104,PAC-101,PAC-102', 'Sí'],
      ['Categorías (categories)', '2,3,3,4', '2,3,3,4', 'Sí'],
    ])
    expect(within(region).getByText('Sin diferencias: lo observado coincide con lo esperado.')).toBeTruthy()
    expect(rows('Cola de la ejecución')).toEqual([
      ['1', 'PAC-103', 'C2', 'Sin box'],
      ['2', 'PAC-104', 'C3 (original C4, escalada)', 'Sin box'],
      ['3', 'PAC-101', 'C3', 'Sin box'],
      ['4', 'PAC-102', 'C4', 'Sin box'],
    ])
    expect(listOf(region, 'Alertas de la ejecución')).toEqual([
      'Exceso del objetivo · PAC-104 · 16-12-2026 09:00:01',
      'Exceso del objetivo · PAC-103 · 16-12-2026 10:30:01',
      'Exceso del objetivo · PAC-101 · 16-12-2026 11:00:01',
    ])
    expect(announced()).toContain('CA1 se ejecutó en un turno nuevo. Su evidencia está en este panel.')
    expect(document.activeElement).toBe(trigger())
  })

  it.each(['CA1', 'CA2', 'CA3', 'CA4', 'CA5', 'CA6', 'R7'] as const)('runs %s and shows its own input and its failed check', async (id) => {
    const { service, user } = await openConsole(example.atTheLimit)
    opens(service, plain(id, 'run-60'))
    await runCase(user, id)
    const region = await regionOf(id, 1)
    await within(region).findByText('No aprobado')

    expect(service.requests('runCase').map((request) => request.target)).toEqual([id])
    expect(facts(region)['Caso']).toBe(id)
    expect(within(region).getByText(inputOf(id))).toBeTruthy()
    const names: Record<string, string> = {
      order: 'Orden de la cola',
      patientId: 'Paciente que sube',
      duplicates: 'Duplicados',
      rejected: 'Rechazados',
      attempts: 'Intentos',
      alerts: 'Alertas de saturación',
    }
    const check = checkOf[id]
    expect(within(region).getByText(`${names[check]} (${check}): esperaba 1 y observó 2.`)).toBeTruthy()
    expect(rows('Ejecuciones de esta pestaña')).toEqual([['1', id, 'run-60', 'Ver la ejecución 1']])
  })

  it('repeats a case and reads the previous execution again without mixing visits, counts or results', async () => {
    const first = caseOne('run-11')
    const second = failedOne('run-12', 12)
    const { service, user } = await openConsole(example.atTheLimit)
    opens(service, first, second)
    await runCase(user, 'CA1')
    await within(await regionOf('CA1', 1)).findByText('Aprobado')
    await runCase(user, 'CA1')
    const latest = await regionOf('CA1', 2)
    await within(latest).findByText('No aprobado')

    expect(screen.queryByRole('region', { name: 'Evidencia de CA1, ejecución 1' })).toBeNull()
    expect(facts(latest)).toEqual({
      Caso: 'CA1',
      Turno: 'run-12',
      Revisión: '12',
      Resultado: 'No aprobado',
      'Visitas en la cola': '4',
      Alertas: '1',
      Transiciones: '0',
      'Intentos de reserva': '0',
      Reintentos: '0',
    })
    expect(within(latest).getByText('Orden de la cola (order): esperaba PAC-103,PAC-104,PAC-101,PAC-102 y observó PAC-104,PAC-103,PAC-101,PAC-102.')).toBeTruthy()
    expect(patients('Cola de la ejecución')).toEqual(['PAC-104', 'PAC-103', 'PAC-101', 'PAC-102'])
    expect(rows('Ejecuciones de esta pestaña')).toEqual([
      ['1', 'CA1', 'run-11', 'Ver la ejecución 1'],
      ['2', 'CA1', 'run-12', 'Ver la ejecución 2'],
    ])
    expect(screen.getByRole('button', { name: 'Ver la ejecución 2' }).getAttribute('aria-pressed')).toBe('true')

    await user.click(screen.getByRole('button', { name: 'Ver la ejecución 1' }))
    const earlier = await regionOf('CA1', 1)
    await within(earlier).findByText('Aprobado')
    expect(screen.getByRole('button', { name: 'Ver la ejecución 1' }).getAttribute('aria-pressed')).toBe('true')
    expect(screen.getByRole('button', { name: 'Ver la ejecución 2' }).getAttribute('aria-pressed')).toBe('false')
    expect(within(earlier).getByText('Este turno ya no es el activo. La evidencia es la que el servicio guardó.')).toBeTruthy()
    expect(facts(earlier)).toMatchObject({ Turno: 'run-11', Revisión: '11', Alertas: '3', Transiciones: '9' })
    expect(patients('Cola de la ejecución')).toEqual(['PAC-103', 'PAC-104', 'PAC-101', 'PAC-102'])
    expect(screen.queryByText('PAC-104,PAC-103,PAC-101,PAC-102')).toBeNull()
    expect(service.requests('readEvidence').at(-1)?.runId).toBe('run-11')
  })

  it('compares the executions of this tab', async () => {
    const { service, user } = await openConsole(example.atTheLimit)
    opens(service, caseOne('run-11'), failedOne('run-12', 12))
    await runCase(user, 'CA1')
    await within(await regionOf('CA1', 1)).findByText('Aprobado')
    await runCase(user, 'CA1')
    await within(await regionOf('CA1', 2)).findByText('No aprobado')

    expect(screen.queryByRole('table', { name: 'Comparación de ejecuciones' })).toBeNull()
    await user.click(screen.getByRole('button', { name: 'Comparar ejecuciones' }))
    await screen.findByRole('table', { name: 'Comparación de ejecuciones' })
    expect(rows('Comparación de ejecuciones')).toEqual([
      ['1', 'CA1', 'run-11', 'Aprobado', '2 de 2', 'Ninguna'],
      ['2', 'CA1', 'run-12', 'No aprobado', '1 de 2', 'Orden de la cola (order)'],
    ])
    expect(announced()).toContain('Comparación lista: 2 ejecuciones.')
    expect(service.requests('runCase')).toHaveLength(2)
  })

  it('says when the evidence of an execution cannot be read, and reads it again on request', async () => {
    const { service, user } = await openConsole(example.atTheLimit)
    const one = caseOne('run-11')
    service.on('runCase', () => {
      service.shift = one.shift
      return answer(202, { runId: 'run-11' })
    })
    await runCase(user, 'CA1')
    const region = await regionOf('CA1', 1)
    await within(region).findByText('El servicio no entregó la evidencia de esta ejecución (run_not_found). Vuelve a pedirla.')
    expect(screen.queryByRole('link', { name: 'Exportar la evidencia' })).toBeNull()

    service.evidence.set('run-11', one.evidence)
    await user.click(within(region).getByRole('button', { name: 'Actualizar la evidencia' }))
    await within(region).findByText('Aprobado')
    expect(screen.getByRole('link', { name: 'Exportar la evidencia' })).toBeTruthy()
  })

  it('reads the evidence again while the service has no result, and when the active shift moves', async () => {
    const { service, user } = await openConsole(example.atTheLimit)
    const running = boxShift(3, 'processing', 'run-30')
    opens(service, { shift: running, evidence: { runId: 'run-30', revision: 3, status: 'processing', mode: 'live', source: 'case', caseId: 'CA5' } })
    await runCase(user, 'CA5')
    const region = await regionOf('CA5', 1)
    await within(region).findByText('En proceso')
    expect(within(region).getByText('El servicio todavía no tiene el resultado de este caso.')).toBeTruthy()
    expect(within(region).getByText('Todavía no hay comprobaciones que comparar.')).toBeTruthy()

    service.evidence.set('run-30', {
      runId: 'run-30',
      revision: 4,
      status: 'failed',
      mode: 'live',
      source: 'case',
      caseId: 'CA5',
      checks: [{ name: 'attempts', passed: false, expected: '3', observed: '1' }],
    })
    service.shift = boxShift(4, 'reserved', 'run-30')
    await user.click(screen.getByRole('button', { name: 'Actualizar' }))
    await within(region).findByText('No aprobado')
    expect(within(region).getByText('Intentos (attempts): esperaba 3 y observó 1.')).toBeTruthy()
    expect(within(region).queryByText('El servicio todavía no tiene el resultado de este caso.')).toBeNull()
  })

  it('reads the evidence again on request even when the shift did not move', async () => {
    const { service, user } = await openConsole(example.atTheLimit)
    opens(service, { shift: boxShift(3, 'processing', 'run-30'), evidence: { runId: 'run-30', revision: 3, status: 'processing', mode: 'live', source: 'case', caseId: 'CA6' } })
    await runCase(user, 'CA6')
    const region = await regionOf('CA6', 1)
    await within(region).findByText('En proceso')
    service.evidence.set('run-30', plain('CA6', 'run-30').evidence)
    await user.click(within(region).getByRole('button', { name: 'Actualizar la evidencia' }))
    await within(region).findByText('No aprobado')
  })

  it.each<[string, ('getItem' | 'setItem')[]]>([
    ['refuses to save', ['setItem']],
    ['refuses to read and to save', ['getItem', 'setItem']],
  ])('keeps the executions of the page, with their evidence, when the browser %s', async (_name, blocked) => {
    const refusals = blocked.map((method) =>
      vi.spyOn(Storage.prototype, method).mockImplementation(() => {
        throw new DOMException('The operation is insecure.', 'SecurityError')
      }),
    )
    try {
      const { service, user } = await openConsole(example.atTheLimit)
      opens(service, caseOne('run-11'), plain('CA2', 'run-12'))
      await runCase(user, 'CA1')
      const region = await regionOf('CA1', 1)
      await within(region).findByText('Aprobado')

      expect(screen.queryByText('Todavía no ejecutaste ningún caso en esta pestaña.')).toBeNull()
      expect(rows('Ejecuciones de esta pestaña')).toEqual([['1', 'CA1', 'run-11', 'Ver la ejecución 1']])
      expect(within(region).getByRole('link', { name: 'Exportar la evidencia' })).toBeTruthy()

      await runCase(user, 'CA2')
      await within(await regionOf('CA2', 2)).findByText('No aprobado')
      expect(rows('Ejecuciones de esta pestaña')).toEqual([
        ['1', 'CA1', 'run-11', 'Ver la ejecución 1'],
        ['2', 'CA2', 'run-12', 'Ver la ejecución 2'],
      ])
      await user.click(screen.getByRole('button', { name: 'Ver la ejecución 1' }))
      await within(await regionOf('CA1', 1)).findByText('Aprobado')
      await user.click(screen.getByRole('button', { name: 'Comparar ejecuciones' }))
      await screen.findByRole('table', { name: 'Comparación de ejecuciones' })
      expect(rows('Comparación de ejecuciones').map((cells) => [cells[1], cells[3]])).toEqual([['CA1', 'Aprobado'], ['CA2', 'No aprobado']])
    } finally {
      refusals.forEach((refusal) => refusal.mockRestore())
    }
  })

  it('shows a blocked case as blocked, with its reason, and never as passed', async () => {
    const { service, user } = await openConsole(example.atTheLimit)
    const reason = 'Falta el archivo de jornada.'
    opens(service, {
      shift: shift(0, { runId: 'run-20', mode: 'replay' }),
      evidence: { runId: 'run-20', revision: 0, status: 'blocked', mode: 'replay', source: 'case', caseId: 'jornada', reason },
    })
    await runCase(user, 'jornada')
    const region = await regionOf('jornada', 1)
    await within(region).findByText('Bloqueado')

    expect(facts(region)).toEqual({ Caso: 'jornada', Turno: 'run-20', Revisión: '0', Resultado: 'Bloqueado', Motivo: reason })
    expect(within(region).getAllByText(reason)).toHaveLength(2)
    expect(within(region).queryByText('Aprobado')).toBeNull()
    expect(within(region).queryByText(/Sin diferencias/)).toBeNull()
    // The day is a case that this tab started, and no file was imported: it is not told as the replay of a file.
    expect(kindOfShift()).toBe('Caso de los criterios, ejecución aislada')
  })

  it('starts a case from a replay, which only reads', async () => {
    const { service, user } = await openConsole(shift(3, { mode: 'replay' }))
    opens(service, plain('CA2', 'run-50'))
    await goTo(user, 'Casos')
    expect(trigger().getAttribute('aria-disabled')).toBe('false')
    await runCase(user, 'CA2')
    await regionOf('CA2', 1)
    expect(service.requests('runCase').map((request) => request.target)).toEqual(['CA2'])
  })

  it('exports the evidence of the execution on screen, with its input and no credential', async () => {
    const first = caseOne('run-11')
    const { service, user } = await openConsole(example.atTheLimit)
    opens(service, first, failedOne('run-12', 12))
    await runCase(user, 'CA1')
    await within(await regionOf('CA1', 1)).findByText('Aprobado')
    await runCase(user, 'CA1')
    await within(await regionOf('CA1', 2)).findByText('No aprobado')
    await user.click(screen.getByRole('button', { name: 'Ver la ejecución 1' }))
    await within(await regionOf('CA1', 1)).findByText('Aprobado')

    const link = screen.getByRole('link', { name: 'Exportar la evidencia' })
    expect(link.getAttribute('download')).toBe('evidencia-CA1-ejecucion-1.json')
    const prefix = 'data:application/json;charset=utf-8,'
    const href = link.getAttribute('href') ?? ''
    expect(href.startsWith(prefix)).toBe(true)
    const text = decodeURIComponent(href.slice(prefix.length))
    const exported: unknown = JSON.parse(text)
    expect(exported).toEqual({ caseId: 'CA1', execution: 1, input: inputOf('CA1'), evidence: first.evidence })
    expect(text.toLowerCase()).not.toContain('csrf')
    expect(text.toLowerCase()).not.toContain('cookie')
  })

  it('remembers the executions of the tab after the page restarts', async () => {
    const { service, user } = await openConsole(example.atTheLimit)
    opens(service, caseOne('run-11'), failedOne('run-12', 12))
    await runCase(user, 'CA1')
    await within(await regionOf('CA1', 1)).findByText('Aprobado')
    await runCase(user, 'CA1')
    await within(await regionOf('CA1', 2)).findByText('No aprobado')

    cleanup()
    render(<App />)
    await screen.findByRole('group', { name: 'Plano de la urgencia' })
    await goTo(user, 'Casos')
    expect(rows('Ejecuciones de esta pestaña')).toHaveLength(2)
    const latest = await regionOf('CA1', 2)
    await within(latest).findByText('No aprobado')
    await user.click(screen.getByRole('button', { name: 'Ver la ejecución 1' }))
    await within(await regionOf('CA1', 1)).findByText('Aprobado')
  })

  it('tells that no case ran yet in this tab', async () => {
    const { user } = await openConsole(example.atTheLimit)
    await goTo(user, 'Casos')
    expect(screen.getByText('Todavía no ejecutaste ningún caso en esta pestaña.')).toBeTruthy()
    expect(screen.queryByRole('table', { name: 'Ejecuciones de esta pestaña' })).toBeNull()
    expect(screen.queryByRole('button', { name: 'Comparar ejecuciones' })).toBeNull()
  })
})

describe('W7 · a case that is not applied, or whose answer was lost, leaves no wrong trace', () => {
  it('says that the quota stops the case and registers no execution', async () => {
    const { service, user } = await openConsole(example.atTheLimit)
    opens(service)
    await runCase(user, 'CA3')
    await screen.findByText('Se alcanzó el límite de turnos de la sesión. La acción no se aplicó.')
    expect(screen.getByText('Código run_quota')).toBeTruthy()
    expect(screen.getByText('Todavía no ejecutaste ningún caso en esta pestaña.')).toBeTruthy()
    expect(kindOfShift()).not.toBe('Caso de los criterios, ejecución aislada')
    expect(service.requests('runCase')).toHaveLength(1)
  })

  it('checks the active shift before repeating a case whose answer was lost, and the repetition keeps its key', async () => {
    const { service, user } = await openConsole(example.atTheLimit)
    service.on('runCase', () => { throw new LostAnswer() })
    await runCase(user, 'CA1')
    await screen.findByText('No sabemos si el servicio aplicó esta acción.')
    await user.click(screen.getByRole('button', { name: 'Consultar antes de reenviar' }))
    await screen.findByText('El turno activo sigue siendo el mismo. Puedes reenviar la acción: conserva su clave y no se aplicará dos veces.')
    expect(screen.queryByRole('region', { name: /^Evidencia de/ })).toBeNull()

    opens(service, caseOne('run-11'))
    await user.click(screen.getByRole('button', { name: 'Reenviar la misma acción' }))
    await within(await regionOf('CA1', 1)).findByText('Aprobado')
    const [lost, again] = service.requests('runCase')
    expect(again?.key).toBe(lost?.key)
    expect(rows('Ejecuciones de esta pestaña')).toHaveLength(1)
  })

  it('treats the 503 of a case whose order was not placed as an action to repeat with its key, and does not call it refused', async () => {
    const { service, user } = await openConsole(example.atTheLimit)
    const one = plain('CA5', 'run-30')
    // The service opens the run of the case first, so that run is the active one when the order is not placed.
    service.on('runCase', () => {
      service.shift = one.shift
      return refusal(503, 'assignments_unavailable')
    })
    await runCase(user, 'CA5')
    await screen.findByText('No sabemos si el servicio aplicó esta acción.')
    expect(screen.queryByText(/El servicio rechazó la acción/)).toBeNull()
    await user.click(screen.getByRole('button', { name: 'Consultar antes de reenviar' }))
    await screen.findByText(lostOpening)
    expect(screen.getByText('El turno activo cambió fuera de esta página.')).toBeTruthy()
    // The run that the case opened is the one that its repetition returns, so nothing stops the repetition.
    expect(screen.getByRole('button', { name: 'Reenviar la misma acción' }).getAttribute('aria-disabled')).toBe('false')
    // Leaving for the active run would forget the action, so that one stays stopped until the person decides.
    expect(screen.getByRole('button', { name: 'Ver el turno activo' }).getAttribute('aria-disabled')).toBe('true')
    expect(trigger().getAttribute('aria-disabled')).toBe('true')

    opens(service, one)
    await user.click(screen.getByRole('button', { name: 'Reenviar la misma acción' }))
    await within(await regionOf('CA5', 1)).findByText('No aprobado')
    const [first, again] = service.requests('runCase')
    expect(again?.key).toBe(first?.key)
    expect(rows('Ejecuciones de esta pestaña')).toEqual([['1', 'CA5', 'run-30', 'Ver la ejecución 1']])
    expect(kindOfShift()).toBe('Caso de los criterios, ejecución aislada')
    expect(screen.queryByText('El turno activo cambió fuera de esta página.')).toBeNull()
    expect(screen.queryByText('No sabemos si el servicio aplicó esta acción.')).toBeNull()
  })

  it('repeats with its key a case that the service opened and whose answer was lost, once the person sees that the active shift is another', async () => {
    const { service, user } = await openConsole(example.atTheLimit)
    const one = plain('CA2', 'run-31')
    service.on('runCase', () => {
      service.shift = one.shift
      throw new LostAnswer()
    })
    await runCase(user, 'CA2')
    await user.click(await screen.findByRole('button', { name: 'Consultar antes de reenviar' }))
    await screen.findByText(lostOpening)
    expect(screen.getByRole('button', { name: 'Reenviar la misma acción' }).getAttribute('aria-disabled')).toBe('false')

    opens(service, one)
    await user.click(screen.getByRole('button', { name: 'Reenviar la misma acción' }))
    await within(await regionOf('CA2', 1)).findByText('No aprobado')
    const [lost, again] = service.requests('runCase')
    expect(again?.key).toBe(lost?.key)
    expect(rows('Ejecuciones de esta pestaña')).toEqual([['1', 'CA2', 'run-31', 'Ver la ejecución 1']])
  })

  it('stops a second case while the first one has no known result', async () => {
    const { service, user } = await openConsole(example.atTheLimit)
    service.on('runCase', () => { throw new LostAnswer() })
    await runCase(user, 'CA1')
    await screen.findByText('No sabemos si el servicio aplicó esta acción.')
    expect(trigger().getAttribute('aria-disabled')).toBe('true')
    await user.click(trigger())
    expect(screen.queryByRole('group', { name: /^Confirmar la ejecución/ })).toBeNull()
    expect(service.requests('runCase')).toHaveLength(1)
  })
})

describe('A1 to A3 · the cases work with the keyboard and keep their choice', () => {
  it('describes each case, keeps the choice when the window changes and returns the focus after leaving the question', async () => {
    const { service, user } = await openConsole(example.atTheLimit)
    opens(service, plain('CA5', 'run-70'))
    await goTo(user, 'Casos')
    const radios = within(screen.getByRole('group', { name: 'Caso' })).getAllByRole('radio')
    expect(radios.map((radio) => explanationOf(radio))).toEqual(cases.map((one) => one.input))

    const choice = screen.getByRole('radio', { name: titleOf('CA5') })
    choice.focus()
    await user.keyboard(' ')
    expect((choice as HTMLInputElement).checked).toBe(true)
    window.dispatchEvent(new Event('resize'))
    expect((screen.getByRole('radio', { name: titleOf('CA5') }) as HTMLInputElement).checked).toBe(true)

    trigger().focus()
    await user.keyboard('{Enter}')
    const question = screen.getByRole('group', { name: 'Confirmar la ejecución de CA5' })
    expect(question.contains(document.activeElement)).toBe(true)
    await user.keyboard('{Escape}')
    expect(screen.queryByRole('group', { name: 'Confirmar la ejecución de CA5' })).toBeNull()
    expect(document.activeElement).toBe(trigger())
    expect(service.requests('runCase')).toHaveLength(0)
    expect((screen.getByRole('radio', { name: titleOf('CA5') }) as HTMLInputElement).checked).toBe(true)

    await user.keyboard('{Enter}')
    await user.keyboard('{Enter}')
    await within(await regionOf('CA5', 1)).findByText('No aprobado')
    expect(service.requests('runCase').map((request) => request.target)).toEqual(['CA5'])
    await waitFor(() => expect(document.activeElement).toBe(trigger()))
  })
})

/** The patients of one table of the queue of the execution on screen, in its order. */
function patients(table: string): string[] {
  return rows(table).map((cells) => cells[1] ?? '')
}
