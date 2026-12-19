import { act, cleanup, render, screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { describe, expect, it, vi } from 'vitest'
import { App } from '../../src/App'
import { announced, column, facts, fill, goTo, kindOfShift, openConsole, openTool, rows, startShift } from '../support/console'
import { answer } from '../support/service'
import { at, example, imported, shift, snapshots, waiting } from '../support/shift'
import { widthOf } from '../support/width'

describe('W8 · A1 to A3 · the replay of a file after a reload', () => {
  async function openReplay() {
    const opened = await openConsole(shift(311, {
      runId: 'run-7', mode: 'replay', time: '18:37:00',
      items: [waiting('PAC-301', 2, '18:00:00', 2220, 1620)],
      activity: [{ at: at('09:30:00'), kind: 'box_overlap', patientId: 'PAC-120', eventId: 'ev-120', box: 'BOX-02', visitId: 'visit-120' }],
    }))
    const { service, user } = opened
    service.evidence.set('run-7', {
      ...imported('run-7', 311, [
        { line: 12, eventId: 'ev-12', outcome: 'rejected', reason: 'invalid_transition' },
        { line: 13, eventId: 'ev-13', outcome: 'accepted', reason: null },
      ]),
      accepted: 298, duplicates: 9, rejected: 4, snapshots,
    })
    await goTo(user, 'Archivo')
    await user.click(screen.getByRole('button', { name: 'Actualizar' }))
    const report = await screen.findByRole('region', { name: 'Resultado de la reproducción' })
    return { ...opened, report }
  }

  it('shows noon and the end at 18:37 without any request or change', async () => {
    const { service, user, report } = await openReplay()
    expect(kindOfShift()).toBe('Reproducción de un archivo, solo lectura')
    const cut = () => facts(within(report).getByRole('region', { name: /^Corte de las/ }))
    const before = service.received.length

    await user.click(within(report).getByRole('radio', { name: 'Final · 16-12-2026 18:37:00' }))
    expect(cut()).toEqual({ Líneas: '311', Aceptadas: '298', Duplicadas: '9', Rechazadas: '4', 'Identificadores rechazados': 'ev-12, ev-40, ev-41, ev-90' })
    expect(rows('Cola en el corte')).toEqual([['1', 'PAC-301', 'C2'], ['2', 'PAC-302', 'C3 (escalada)']])
    await user.click(within(report).getByRole('radio', { name: 'Mediodía · 16-12-2026 12:00:00' }))
    expect(cut()).toEqual({ Líneas: '161', Aceptadas: '152', Duplicadas: '5', Rechazadas: '4', 'Identificadores rechazados': 'ev-12, ev-40, ev-41, ev-90' })
    expect(rows('Cola en el corte')).toEqual([['1', 'PAC-150', 'C1']])
    expect(within(within(report).getByRole('list', { name: 'Alertas de saturación del corte' })).getAllByRole('listitem').map((item) => item.textContent))
      .toEqual(['16-12-2026 07:14:00', '16-12-2026 08:18:00'])
    expect(service.received).toHaveLength(before)
  })

  it('shows only the lines with incidents first, and all of them on request', async () => {
    const { user } = await openReplay()
    expect(column('Resultado por línea', 'Línea')).toEqual(['12'])
    await user.selectOptions(screen.getByRole('combobox', { name: 'Líneas visibles' }), 'Todas')
    expect(column('Resultado por línea', 'Línea')).toEqual(['12', '13'])
  })

  it('shows the failed checks of the service with what it expected and observed', async () => {
    const { service, user } = await openReplay()
    service.shift = shift(1, { runId: 'run-13', mode: 'replay' })
    service.evidence.set('run-13', {
      ...imported('run-13', 1, [{ line: 1, eventId: 'ev-1', outcome: 'accepted', reason: null }]),
      status: 'failed',
      checks: [{ name: 'rows', passed: false, expected: '2', observed: '1' }],
    })
    await user.click(screen.getByRole('button', { name: 'Actualizar' }))
    await user.click(await screen.findByRole('button', { name: 'Ver el turno activo' }))
    expect(await screen.findByText('La comprobación del servicio falló.')).toBeTruthy()
    expect(screen.getByText('rows: incorrecta, esperaba 2 y observó 1')).toBeTruthy()
  })

  it('presents the overlaps of the file as observations', async () => {
    const { user } = await openReplay()
    await goTo(user, 'Actividad')
    expect(rows('Otras anotaciones')).toEqual([['16-12-2026 09:30:00', 'Box ya ocupado en el archivo (observación)', 'PAC-120', 'ev-120', '']])
  })

  it('blocks events and clock with a reason and offers a live shift', async () => {
    const { service, user } = await openReplay()
    await openTool(user, 'Reloj')
    const advance = screen.getByRole('button', { name: 'Avanzar 1 segundo' })
    expect(advance.getAttribute('aria-disabled')).toBe('true')
    expect(document.getElementById(advance.getAttribute('aria-describedby') ?? '')?.textContent)
      .toBe('La reproducción es de solo lectura. Inicia otro turno para operar.')
    await user.click(advance)
    await openTool(user, 'Registrar')
    await fill(user, 'Paciente', 'PAC-901')
    await user.click(screen.getByRole('button', { name: 'Confirmar llegada' }))
    expect(service.requests('advanceClock')).toHaveLength(0)
    expect(service.requests('recordEvent')).toHaveLength(0)

    service.on('startScenario', () => {
      service.shift = shift(0, { runId: 'run-8' })
      return answer(201, { runId: 'run-8', revision: 0 })
    })
    await startShift(user, 'Turno vacío')
    await waitFor(() => expect(kindOfShift()).toBe('Operación en vivo'))
    await goTo(user, 'Archivo')
    expect(screen.queryByRole('region', { name: 'Resultado de la reproducción' })).toBeNull()
  })

  it('shows at most one page of lines and moves between pages', async () => {
    const { service, user } = await openReplay()
    const lines = Array.from({ length: 250 }, (_, index) => ({ line: index + 1, eventId: `ev-${index + 1}`, outcome: 'accepted' as const, reason: null }))
    service.shift = shift(250, { runId: 'run-12', mode: 'replay' })
    service.evidence.set('run-12', imported('run-12', 250, lines))
    await user.click(screen.getByRole('button', { name: 'Actualizar' }))
    await user.click(await screen.findByRole('button', { name: 'Ver el turno activo' }))
    await screen.findByText('Ninguna línea tuvo incidencias.')
    await user.selectOptions(screen.getByRole('combobox', { name: 'Líneas visibles' }), 'Todas')
    expect(rows('Resultado por línea')).toHaveLength(100)
    await user.click(screen.getByRole('button', { name: 'Líneas siguientes' }))
    await user.click(screen.getByRole('button', { name: 'Líneas siguientes' }))
    expect(column('Resultado por línea', 'Línea')).toHaveLength(50)
    expect(screen.getByText('Líneas 201 a 250 de 250')).toBeTruthy()
    await user.click(screen.getByRole('button', { name: 'Líneas anteriores' }))
    expect(column('Resultado por línea', 'Línea')[0]).toBe('101')
  })
})

describe('A1 and A2 · keyboard and screen reader', () => {
  it('moves between the views with the keyboard and takes the focus to the new view', async () => {
    const { user } = await openConsole(example.atTheLimit)
    const button = screen.getByRole('button', { name: 'Boxes' })
    button.focus()
    await user.keyboard('{Enter}')
    expect(button.getAttribute('aria-current')).toBe('page')
    expect(document.activeElement?.textContent).toBe('Boxes')
    expect(document.activeElement?.tagName).toBe('H2')
    await user.tab()
    expect(document.activeElement).toBe(screen.getByRole('button', { name: 'En uso' }))
    await user.tab({ shift: true })
    expect(document.activeElement).not.toBe(screen.getByRole('button', { name: 'En uso' }))
  })

  it('has one live region, and the clock and the waits stay out of it', async () => {
    const { service, user } = await openConsole(example.atTheLimit)
    expect(announced()).toEqual(['Turno cargado: 4 visitas en espera y 2 alertas.'])
    expect([...document.querySelectorAll('[aria-live], [role="log"], [role="alert"], [role="status"], output')]).toHaveLength(1)
    const { queue, alerts, history } = example.atTheLimit
    const next = { revision: 10, simulatedAt: at('11:00:00') }
    service.shift = { queue: { ...queue, ...next }, alerts: { ...alerts, ...next }, history: { ...history, ...next } }
    await user.click(screen.getByRole('button', { name: 'Actualizar' }))
    await waitFor(() => expect(service.requests('readHistory')).toHaveLength(2))
    expect(announced()).toHaveLength(1)
  })

  it('names each state with words and gives every column a heading', async () => {
    const items = [
      waiting('PAC-1', 1, '10:00:00', 5, 5, { boxStatus: 'reserved', box: 'BOX-07', operationId: 'op-1', eligible: false }),
      waiting('PAC-2', 2, '10:00:00', 5, 0, { boxStatus: 'pending', operationId: 'op-2', eligible: false }),
      waiting('PAC-3', 3, '10:00:00', 5, 0, { boxStatus: 'processing', operationId: 'op-3', eligible: false, blockedReason: 'manual_pause' }),
      waiting('PAC-4', 4, '10:00:00', 5, 0, { boxStatus: 'transport_pending', operationId: 'op-4', eligible: false }),
      waiting('PAC-5', 5, '10:00:00', 5, 0, { boxStatus: 'no_capacity' }),
      waiting('PAC-6', 5, '10:00:00', 5, 0, { boxStatus: 'conflict', eligible: false }),
    ]
    await openConsole(shift(1, { items }))
    expect(column('Cola de espera', 'Box')).toEqual([
      'BOX-07 reservado, aún en espera', 'Pendiente de box', 'Solicitud en curso, detenida por la pausa del turno',
      'Solicitud sin acuse', 'Sin capacidad', 'Conflicto de box',
    ])
    const headings = within(screen.getByRole('table', { name: 'Cola de espera' })).getAllByRole('columnheader')
    expect(headings.every((heading) => heading.textContent && heading.getAttribute('scope') === 'col')).toBe(true)
  })

  it('takes the focus to the detail on a narrow screen and returns it to the row', async () => {
    vi.stubGlobal('matchMedia', widthOf('narrow'))
    const { user } = await openConsole(example.atTheLimit)
    await user.click(screen.getByRole('button', { name: 'PAC-101' }))
    expect(screen.getByRole('region', { name: 'Detalle de PAC-101' }).contains(document.activeElement)).toBe(true)
    await user.click(screen.getByRole('button', { name: 'Cerrar el detalle' }))
    expect(document.activeElement).toBe(screen.getByRole('button', { name: 'PAC-101' }))
  })

  it.each([
    ['its row has the focus', 'wide'],
    ['its detail has the focus, as on a narrow screen', 'narrow'],
  ] as const)('takes the focus to the queue when a visit leaves it and %s', async (_, width) => {
    vi.stubGlobal('matchMedia', widthOf(width))
    const { service, user } = await openConsole(example.atTheLimit)
    await user.click(screen.getByRole('button', { name: 'PAC-103' }))
    service.shift = shift(10, { time: '11:00:00', items: example.atTheLimit.queue.items.slice(1) })
    act(() => { document.dispatchEvent(new Event('visibilitychange')) })
    await waitFor(() => expect(document.activeElement?.textContent).toBe('Cola'))
    expect(screen.getByText('PAC-103 ya no está en la cola.')).toBeTruthy()
  })

  it('opens the whole console without a mouse', async () => {
    const { service } = await openConsole(shift(0))
    cleanup()
    service.shift = undefined
    const user = userEvent.setup()
    render(<App />)
    await screen.findByRole('button', { name: 'Abrir turno' })
    service.on('createSession', () => {
      service.shift = shift(0)
      return answer(201, { runId: 'run-1', revision: 0, csrfToken: service.csrfToken })
    })
    await user.tab()
    await user.keyboard('{Enter}')
    await screen.findByText('La cola está vacía.')
    expect(document.activeElement?.textContent).toBe('Consola de urgencia')
  })
})
