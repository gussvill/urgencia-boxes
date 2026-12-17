import { screen, waitFor, within } from '@testing-library/react'
import { describe, expect, it } from 'vitest'
import { chooseFile, column, facts, fill, goTo, importButton, jsonl, lastResult, openConsole, rows } from '../support/console'
import { answer, LostAnswer } from '../support/service'
import { at, imported, shift, transition, waiting } from '../support/shift'

const uncertain = 'No sabemos si el servicio aplicó esta acción.'

describe('SCN-003 · E2 · the same event twice', () => {
  const cut = {
    time: '10:20:00',
    items: [waiting('PAC-901', 3, '10:20:00', 0, 0, { visitId: 'ev-1' })],
    transitions: [transition(1, 'ev-1', 'llegada', '10:00:00', 'ev-1'), transition(2, 'ev-1', 'triage', '10:20:00', 'ev-2')],
  }

  async function repeatTriage(category: string) {
    const opened = await openConsole(shift(2, cut))
    const { user } = opened
    await goTo(user, 'Eventos')
    await user.selectOptions(screen.getByRole('combobox', { name: 'Tipo de evento' }), 'Triage')
    await fill(user, 'Identificador del evento', 'ev-2')
    await fill(user, 'Paciente', 'PAC-901')
    await user.selectOptions(screen.getByRole('combobox', { name: 'Categoría' }), category)
    await fill(user, 'Fecha y hora del turno', '2026-12-16 10:20:00')
    return opened
  }

  it('reports a duplicate and leaves the queue as it was', async () => {
    const { service, user } = await repeatTriage('C3')
    service.on('recordEvent', () => {
      service.shift = shift(3, { ...cut, activity: [{ at: at('10:20:00'), kind: 'duplicate', patientId: 'PAC-901', eventId: 'ev-2' }] })
      return answer(200, { outcome: 'duplicate', reason: null })
    })
    await user.click(screen.getByRole('button', { name: 'Confirmar triage' }))
    expect(await lastResult().findByText('Duplicado: el turno ya tenía este evento y no cambió.')).toBeTruthy()
    expect(service.requests('recordEvent')[0]?.body).toEqual({
      event_id: 'ev-2', paciente_id: 'PAC-901', tipo: 'triage', fecha_hora: at('10:20:00'), categoria: 3,
    })
    await goTo(user, 'Actividad')
    await waitFor(() => expect(rows('Otras anotaciones')).toEqual([['16-12-2026 10:20:00', 'Duplicado', 'PAC-901', 'ev-2', '']]))
    expect(rows('Transiciones')).toHaveLength(2)
    await goTo(user, 'Cola')
    expect(column('Cola de espera', 'Prioridad')).toEqual(['C3'])
  })

  it('reports the refusal of another content under a used identifier and keeps the original', async () => {
    const { service, user } = await repeatTriage('C1')
    service.on('recordEvent', () => answer(200, { outcome: 'rejected', reason: 'event_id_conflict' }))
    await user.click(screen.getByRole('button', { name: 'Confirmar triage' }))
    expect(await lastResult().findByText('Rechazado: el identificador ya pertenece a otro evento y el original no cambia.')).toBeTruthy()
    expect(lastResult().getByText('event_id_conflict')).toBeTruthy()
    await goTo(user, 'Cola')
    expect(column('Cola de espera', 'Prioridad')).toEqual(['C3'])
  })

  it('repeats the last event under another action key, because it is a new delivery', async () => {
    const { service, user } = await repeatTriage('C3')
    service.on('recordEvent', () => answer(200, { outcome: 'duplicate', reason: null }))
    await user.click(screen.getByRole('button', { name: 'Confirmar triage' }))
    await user.click(await lastResult().findByRole('button', { name: 'Cargar de nuevo este evento' }))
    await user.click(screen.getByRole('button', { name: 'Confirmar triage' }))
    await waitFor(() => expect(service.requests('recordEvent')).toHaveLength(2))
    const [first, second] = service.requests('recordEvent')
    expect(second?.body).toEqual(first?.body)
    expect(second?.key).not.toBe(first?.key)
  })
})

describe('SCN-003 · W8 · the answer of an event is lost', () => {
  const arrival = {
    time: '10:00:00',
    waitingTriage: [{ visitId: 'ev-1', patientId: 'PAC-901', arrivedAt: at('10:00:00') }],
    transitions: [transition(1, 'ev-1', 'llegada', '10:00:00', 'ev-1')],
  }

  async function loseTheAnswer(applied: boolean) {
    const opened = await openConsole(shift(1, arrival))
    const { service, user } = opened
    await goTo(user, 'Eventos')
    await user.selectOptions(screen.getByRole('combobox', { name: 'Tipo de evento' }), 'Triage')
    await fill(user, 'Identificador del evento', 'ev-2')
    await fill(user, 'Paciente', 'PAC-901')
    await user.selectOptions(screen.getByRole('combobox', { name: 'Categoría' }), 'C2')
    const after = shift(2, {
      time: '10:00:00',
      items: [waiting('PAC-901', 2, '10:00:00', 0, 0, { visitId: 'ev-1' })],
      transitions: [...arrival.transitions, transition(2, 'ev-1', 'triage', '10:00:00', 'ev-2')],
    })
    service.on('recordEvent', () => {
      if (applied) service.shift = after
      throw new LostAnswer()
    })
    await user.click(screen.getByRole('button', { name: 'Confirmar triage' }))
    await screen.findByText(uncertain)
    return { ...opened, after }
  }

  it('keeps the draft and the focus, and does not send again before checking', async () => {
    const { service, user } = await loseTheAnswer(false)
    expect(screen.getByRole<HTMLInputElement>('textbox', { name: 'Paciente' }).value).toBe('PAC-901')
    expect(document.activeElement?.textContent).toBe('Confirmar triage')
    expect(screen.queryByRole('button', { name: 'Reenviar la misma acción' })).toBeNull()
    await user.click(screen.getByRole('button', { name: 'Confirmar triage' }))
    expect(service.requests('recordEvent')).toHaveLength(1)
  })

  it('finds the event in the history and does not send it again', async () => {
    const { service, user } = await loseTheAnswer(true)
    await user.click(screen.getByRole('button', { name: 'Consultar antes de reenviar' }))
    expect(await lastResult().findByText('Aceptado: triage de PAC-901.')).toBeTruthy()
    expect(service.requests('recordEvent')).toHaveLength(1)
    expect(screen.queryByText(uncertain)).toBeNull()
    await goTo(user, 'Cola')
    expect(column('Cola de espera', 'Paciente')).toEqual(['PAC-901'])
  })

  it.each([
    ['duplicate', undefined, 'Duplicado: el turno ya tenía este evento y no cambió.'],
    ['rejected', 'time_regression', 'Rechazado: su hora es anterior al último evento aceptado de esa persona.'],
  ])('recognizes in the history that the event was a %s', async (kind, reason, expected) => {
    const { service, user } = await loseTheAnswer(false)
    service.shift = shift(2, { ...arrival, activity: [{ at: at('10:00:00'), kind, patientId: 'PAC-901', eventId: 'ev-2', ...(reason && { reason }) }] })
    await user.click(screen.getByRole('button', { name: 'Consultar antes de reenviar' }))
    expect(await lastResult().findByText(expected)).toBeTruthy()
    expect(service.requests('recordEvent')).toHaveLength(1)
  })

  it('lets the person ask again when the check has no answer either', async () => {
    const { service, user } = await loseTheAnswer(false)
    service.on('readQueue', () => { throw new LostAnswer() })
    await user.click(screen.getByRole('button', { name: 'Consultar antes de reenviar' }))
    await screen.findByText('El servicio no respondió a la consulta. Inténtalo de nuevo.')
    expect(screen.queryByRole('button', { name: 'Reenviar la misma acción' })).toBeNull()
    expect(screen.getByRole('button', { name: 'Consultar antes de reenviar' })).toBeTruthy()
  })

  it('sends the same action again with its key when the history does not show it', async () => {
    const { service, user, after } = await loseTheAnswer(false)
    await user.click(screen.getByRole('button', { name: 'Consultar antes de reenviar' }))
    await screen.findByText('El historial del turno no muestra este envío. Puedes reenviarlo: conserva su clave y no se aplicará dos veces.')
    service.on('recordEvent', () => {
      service.shift = after
      return answer(200, { outcome: 'accepted', reason: null })
    })
    await user.click(screen.getByRole('button', { name: 'Reenviar la misma acción' }))
    expect(await lastResult().findByText('Aceptado: triage de PAC-901.')).toBeTruthy()
    const [first, second] = service.requests('recordEvent')
    expect(second).toEqual(first)
  })
})

describe('SCN-003 · W2 · a file that repeats a triage', () => {
  const file = jsonl(
    { event_id: 'ev-1', paciente_id: 'PAC-901', tipo: 'llegada', fecha_hora: '2026-12-16T10:00' },
    { event_id: 'ev-2', paciente_id: 'PAC-901', tipo: 'alta', fecha_hora: '2026-12-16T10:05' },
    { event_id: 'ev-3', paciente_id: 'PAC-901', tipo: 'triage', fecha_hora: '2026-12-16T10:10', categoria: 3 },
    { event_id: 'ev-3', paciente_id: 'PAC-901', tipo: 'triage', fecha_hora: '2026-12-16T10:10', categoria: 3 },
  )

  it('shows two accepted lines, one refusal, one duplicate and one waiting visit, in the order of the file', async () => {
    const { service, user } = await openConsole(shift(4, { items: [waiting('PAC-700', 2, '09:00:00', 60, 0)] }))
    service.on('importEvents', () => {
      service.shift = shift(4, { runId: 'run-2', mode: 'replay', time: '10:10:00', items: [waiting('PAC-901', 3, '10:10:00', 0, 0)] })
      service.evidence.set('run-2', imported('run-2', 4, [
        { line: 1, eventId: 'ev-1', outcome: 'accepted', reason: null },
        { line: 2, eventId: 'ev-2', outcome: 'rejected', reason: 'invalid_transition' },
        { line: 3, eventId: 'ev-3', outcome: 'accepted', reason: null },
        { line: 4, eventId: 'ev-3', outcome: 'duplicate', reason: null },
      ]))
      return answer(202, { runId: 'run-2' })
    })
    await goTo(user, 'Archivo')
    await chooseFile(user, file)
    await user.click(importButton())

    const report = await screen.findByRole('region', { name: 'Resultado de la reproducción' })
    expect(facts(report)).toEqual({ Líneas: '4', Aceptadas: '2', Duplicadas: '1', Rechazadas: '1' })
    await user.selectOptions(within(report).getByRole('combobox', { name: 'Líneas visibles' }), 'Todas')
    expect(rows('Resultado por línea')).toEqual([
      ['1', 'ev-1', 'Aceptada', ''],
      ['2', 'ev-2', 'Rechazada', 'la visita no está en un estado que admita este evento (invalid_transition)'],
      ['3', 'ev-3', 'Aceptada', ''],
      ['4', 'ev-3', 'Duplicada', ''],
    ])
    expect(new TextDecoder().decode(service.requests('importEvents')[0]?.body as Uint8Array)).toBe(file)

    await goTo(user, 'Cola')
    await waitFor(() => expect(column('Cola de espera', 'Paciente')).toEqual(['PAC-901']))
    expect(column('Cola de espera', 'Box')).toEqual(['Sin box'])
    expect(screen.queryByText('Siguiente elegible')).toBeNull()
  })
})
