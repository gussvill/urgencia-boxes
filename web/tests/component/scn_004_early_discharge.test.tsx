import { screen, waitFor, within } from '@testing-library/react'
import { describe, expect, it } from 'vitest'
import { announced, fill, goTo, lastResult, openConsole, openTool, rows } from '../support/console'
import { answer } from '../support/service'
import { at, shift, transition } from '../support/shift'

describe('SCN-004 · a discharge before the triage', () => {
  const cut = {
    time: '10:00:00',
    waitingTriage: [{ visitId: 'ev-1', patientId: 'PAC-901', arrivedAt: at('10:00:00') }],
    transitions: [transition(1, 'ev-1', 'llegada', '10:00:00', 'ev-1')],
  }

  it('reports the refusal with its cause and keeps the visit waiting for triage', async () => {
    const { service, user } = await openConsole(shift(1, cut))
    service.on('recordEvent', () => {
      service.shift = shift(2, {
        ...cut,
        activity: [{ at: at('10:05:00'), kind: 'rejected', patientId: 'PAC-901', eventId: 'ev-9', reason: 'invalid_transition' }],
      })
      return answer(200, { outcome: 'rejected', reason: 'invalid_transition' })
    })
    await openTool(user, 'Registrar')
    await user.selectOptions(screen.getByRole('combobox', { name: 'Tipo de evento' }), 'Alta')
    await fill(user, 'Identificador del evento', 'ev-9')
    await fill(user, 'Paciente', 'PAC-901')
    await fill(user, 'Fecha y hora del turno', '2026-12-16 10:05:00')
    await user.click(screen.getByRole('button', { name: 'Confirmar alta' }))

    const message = 'Rechazado: la visita no está en un estado que admita este evento.'
    expect(await lastResult().findByText(message)).toBeTruthy()
    expect(lastResult().getByText('invalid_transition')).toBeTruthy()
    expect(announced().filter((text) => text === message)).toHaveLength(1)

    await goTo(user, 'Actividad')
    await waitFor(() => expect(rows('Otras anotaciones')).toEqual([
      ['16-12-2026 10:05:00', 'Rechazado', 'PAC-901', 'ev-9', 'la visita no está en un estado que admita este evento (invalid_transition)'],
    ]))
    expect(rows('Transiciones')).toEqual([['1', '16-12-2026 10:00:00', 'ev-1', 'Sin visita → Esperando triage', 'llegada', 'ev-1']])
    await goTo(user, 'Cola')
    expect(within(screen.getByRole('list', { name: 'Esperando triage' })).getByText('PAC-901')).toBeTruthy()
  })

  it('shows the code of the service for a cause that the console does not know', async () => {
    const { service, user } = await openConsole(shift(1, cut))
    service.on('recordEvent', () => answer(200, { outcome: 'rejected', reason: 'another_cause' }))
    await openTool(user, 'Registrar')
    await user.selectOptions(screen.getByRole('combobox', { name: 'Tipo de evento' }), 'Hospitalización')
    await fill(user, 'Paciente', 'PAC-901')
    await user.click(screen.getByRole('button', { name: 'Confirmar hospitalización' }))
    expect(await lastResult().findByText('Rechazado: el servicio informa la causa con su código.')).toBeTruthy()
    expect(lastResult().getByText('another_cause')).toBeTruthy()
  })
})
