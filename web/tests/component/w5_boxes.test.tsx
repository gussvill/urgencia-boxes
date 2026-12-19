import { cleanup, render, screen, waitFor } from '@testing-library/react'
import { describe, expect, it } from 'vitest'
import { App } from '../../src/App'
import { boxShift, dispatchOf, withQueue } from '../support/boxes'
import { announced, column, explanationOf, goTo, openConsole, openTool, rows } from '../support/console'
import { answer, LostAnswer, refusal, type Shift } from '../support/service'
import { shift, waiting } from '../support/shift'

const request = () => screen.getByRole('button', { name: 'Solicitar el siguiente box' })
const sending = 'Enviando. El servicio todavía no confirma la acción.'
const confirmed = 'Reserva confirmada'
const uncertain = 'Incierta: no se sabe si Camas reservó el box. No se infiere ausencia ni una caída general.'
const pendingHolder = 'Pendiente: PAC-103 no tiene un box confirmado'
const indicator = (name: string) => screen.getByText(name).nextElementSibling?.textContent

describe('W5 · the next box, with its attempts and its answer', () => {
  it('sends one request however many times the button is clicked while it is on its way', async () => {
    const { service, user } = await openConsole(boxShift(5, 'free'))
    service.on('startDispatch', () => {
      service.shift = boxShift(6, 'processing')
      return answer(202, { operationId: 'op-1' })
    })
    service.on('readDispatch', () => answer(200, dispatchOf('enProceso')))
    const release = service.hold('startDispatch')
    await goTo(user, 'Solicitudes')
    const button = request()
    expect(indicator('Siguiente visita elegible')).toBe('PAC-103, C2')
    await user.click(button)
    await screen.findByText(sending)
    await user.click(button)
    await user.click(button)
    release()
    await screen.findByText('La solicitud op-1 salió para PAC-103. Su respuesta aparece en la tabla.')
    expect(service.requests('startDispatch')).toHaveLength(1)
    expect(service.requests('startDispatch')[0]?.body).toEqual({ expectedRunId: 'run-1', expectedRevision: 5 })
    expect(document.activeElement).toBe(button)
    await waitFor(() =>
      expect(rows('Solicitudes de box')).toEqual([
        ['op-1', 'PAC-103', '1', 'En curso, sin respuesta definitiva', 'En curso, todavía sin titular', 'Sin aviso'],
      ]))
    expect(announced().filter((text) => text === 'Solicitud op-1 enviada para PAC-103.')).toHaveLength(1)
  })

  it('shows the attempts, the answer and the holder of a reservation, and tells it once', async () => {
    const { service, user } = await openConsole(boxShift(6, 'processing'))
    service.on('readDispatch', () => answer(200, dispatchOf('confirmada')))
    await goTo(user, 'Solicitudes')
    service.shift = boxShift(7, 'reserved')
    await user.click(screen.getByRole('button', { name: 'Actualizar' }))
    await waitFor(() =>
      expect(rows('Solicitudes de box')).toEqual([['op-1', 'PAC-103', '3', confirmed, 'BOX-01, titular PAC-103', 'Sin aviso']]))
    await user.click(screen.getByRole('button', { name: 'Actualizar' }))
    await waitFor(() => expect(service.requests('readQueue').length).toBeGreaterThan(2))
    expect(announced().filter((text) => text === 'PAC-103 tiene el box BOX-01 reservado.')).toHaveLength(1)
  })

  it('keeps a doubt as a pending visit with its alert, and offers no definitive closure', async () => {
    const { service, user } = await openConsole(boxShift(6, 'processing'))
    service.on('readDispatch', () => answer(200, dispatchOf('incierta')))
    await goTo(user, 'Solicitudes')
    service.shift = boxShift(7, 'uncertain')
    await user.click(screen.getByRole('button', { name: 'Actualizar' }))
    const alert = 'Pendiente de box · PAC-103 · 16-12-2026 01:00:20'
    await waitFor(() => expect(rows('Solicitudes de box')).toEqual([['op-1', 'PAC-103', '3', uncertain, pendingHolder, alert]]))
    expect(announced().filter((text) => text === `Alerta: ${alert}.`)).toHaveLength(1)
    expect(announced().filter((text) => text?.includes('tiene el box'))).toEqual([])
    expect(screen.queryByRole('button', { name: /cierre|reautoriz|ausencia/i })).toBeNull()
    expect(screen.queryByRole('option', { name: /ausencia/i })).toBeNull()
    // The visit stays in the queue, without a box, and cannot ask for another one while the doubt lasts.
    await goTo(user, 'Cola')
    expect(column('Cola de espera', 'Box')).toEqual(['Pendiente de box'])
    await goTo(user, 'Solicitudes')
    expect(request().getAttribute('aria-disabled')).toBe('true')
    expect(explanationOf(request())).toBe('Ninguna visita es elegible para pedir un box ahora.')
  })

  it('recognizes once a late and unequivocal confirmation, two hours and a reload later', async () => {
    const { service, user } = await openConsole(boxShift(7, 'uncertain'))
    service.on('readDispatch', () => answer(200, dispatchOf('incierta')))
    service.on('advanceClock', () => {
      const later = boxShift(8, 'uncertain', 'run-1', '03:05:00')
      service.shift = later
      return answer(200, { now: later.queue.simulatedAt, revision: 8 })
    })
    await openTool(user, 'Reloj')
    await user.click(screen.getByRole('button', { name: 'Avanzar 2 horas' }))
    await screen.findByText('El reloj del turno marca 16-12-2026 03:05:00.')
    expect(service.requests('advanceClock')[0]?.body).toEqual({ seconds: 7200 })

    // The page restarts and the doubt is still there. Reading it orders nothing.
    cleanup()
    render(<App />)
    await screen.findByRole('group', { name: 'Plano de la urgencia' })
    await goTo(user, 'Solicitudes')
    await waitFor(() => expect(rows('Solicitudes de box')[0]?.[3]).toBe(uncertain))
    expect(service.requests('startDispatch')).toHaveLength(0)

    // Camas confirms late. The visit gets its box once.
    service.on('readDispatch', () => answer(200, dispatchOf('confirmada')))
    service.shift = boxShift(9, 'reserved', 'run-1', '03:05:00')
    await user.click(screen.getByRole('button', { name: 'Actualizar' }))
    await waitFor(() => expect(rows('Solicitudes de box')[0]?.[3]).toBe(confirmed))
    expect(rows('Solicitudes de box')).toHaveLength(1)
    await user.click(screen.getByRole('button', { name: 'Actualizar' }))
    await waitFor(() => expect(service.requests('readQueue').length).toBeGreaterThan(4))
    expect(announced().filter((text) => text === 'PAC-103 tiene el box BOX-01 reservado.')).toHaveLength(1)
  })

  it('does not infer an absence or an outage from a missing capacity, and the visit may ask again', async () => {
    const { service, user } = await openConsole(boxShift(7, 'no_capacity'))
    service.on('readDispatch', () => answer(200, dispatchOf('sinCapacidad')))
    await goTo(user, 'Solicitudes')
    await waitFor(() =>
      expect(rows('Solicitudes de box')).toEqual([
        ['op-1', 'PAC-103', '1', 'Sin capacidad informada por Camas. No prueba que no exista una reserva anterior.', pendingHolder, 'Sin aviso'],
      ]))
    expect(request().getAttribute('aria-disabled')).toBe('false')
    await goTo(user, 'Recuperación')
    expect(indicator('Caída simulada de Camas')).toBe('No activa')
    expect(indicator('Protección de camas')).toBe('Cerrada')
  })

  it.each<[string, () => Shift, string]>([
    ['a replay', () => shift(3, { mode: 'replay', items: [waiting('PAC-103', 2, '01:00:00', 300, 0)] }), 'La reproducción es de solo lectura. Inicia otro turno para operar.'],
    ['a pause', () => withQueue(boxShift(5, 'free'), { paused: true }), 'Los despachos están en pausa. Reanúdalos en Recuperación antes de pedir otro box.'],
    ['an open circuit', () => withQueue(boxShift(5, 'free'), { circuitOpen: true }), 'La protección de camas está abierta. Concilia en Recuperación antes de pedir otro box.'],
    ['a queue without an eligible visit', () => shift(1), 'Ninguna visita es elegible para pedir un box ahora.'],
  ])('asks for no box in %s and says why', async (_name, build, reason) => {
    const { service, user } = await openConsole(build())
    await goTo(user, 'Solicitudes')
    expect(request().getAttribute('aria-disabled')).toBe('true')
    expect(explanationOf(request())).toBe(reason)
    await user.click(request())
    expect(service.requests('startDispatch')).toHaveLength(0)
  })

  it.each([
    ['fail_twice', 'Falla dos veces y luego responde'],
    ['offline', 'Sin conexión'],
  ] as const)('sets the simulator to %s for the case that needs it', async (mode, label) => {
    const { service, user } = await openConsole(boxShift(5, 'free'))
    service.on('urgenciaSetSimulation', () => {
      service.shift = withQueue(boxShift(6, 'free'), { simulationMode: mode })
      return answer(200, { mode })
    })
    await goTo(user, 'Solicitudes')
    expect(indicator('Modo actual')).toBe('Normal')
    await user.selectOptions(screen.getByRole('combobox', { name: 'Modo del simulador' }), label)
    // Choosing does not send anything: the mode changes when the person applies it.
    expect(service.requests('urgenciaSetSimulation')).toHaveLength(0)
    await user.click(screen.getByRole('button', { name: 'Aplicar el modo' }))
    await waitFor(() => expect(announced()).toContain(`Simulador de camas en «${label}».`))
    expect(service.requests('urgenciaSetSimulation')[0]?.body).toEqual({ mode })
    expect(indicator('Modo actual')).toBe(label)
  })

  it('keeps the chosen mode while the person visits another view', async () => {
    const { service, user } = await openConsole(boxShift(5, 'free'))
    await goTo(user, 'Solicitudes')
    const select = screen.getByRole<HTMLSelectElement>('combobox', { name: 'Modo del simulador' })
    await user.selectOptions(select, 'Respuesta perdida')
    await goTo(user, 'Cola')
    window.dispatchEvent(new Event('resize'))
    await goTo(user, 'Solicitudes')
    expect(select.value).toBe('lost_reply')
    expect(service.requests('urgenciaSetSimulation')).toHaveLength(0)
  })

  it('checks the mode before repeating an application whose answer was lost', async () => {
    const { service, user } = await openConsole(boxShift(5, 'free'))
    service.on('urgenciaSetSimulation', () => {
      service.shift = withQueue(boxShift(6, 'free'), { simulationMode: 'offline' })
      throw new LostAnswer()
    })
    await goTo(user, 'Solicitudes')
    await user.selectOptions(screen.getByRole('combobox', { name: 'Modo del simulador' }), 'Sin conexión')
    await user.click(screen.getByRole('button', { name: 'Aplicar el modo' }))
    await user.click(await screen.findByRole('button', { name: 'Consultar antes de reenviar' }))
    await waitFor(() => expect(announced()).toContain('Simulador de camas en «Sin conexión».'))
    expect(screen.queryByText('No sabemos si el servicio aplicó esta acción.')).toBeNull()
    expect(service.requests('urgenciaSetSimulation')).toHaveLength(1)
  })

  it('tells when the simulator did not change after a lost answer, and repeats it with the same key', async () => {
    const { service, user } = await openConsole(boxShift(5, 'free'))
    service.on('urgenciaSetSimulation', () => { throw new LostAnswer() })
    await goTo(user, 'Solicitudes')
    await user.selectOptions(screen.getByRole('combobox', { name: 'Modo del simulador' }), 'Sin capacidad')
    await user.click(screen.getByRole('button', { name: 'Aplicar el modo' }))
    await user.click(await screen.findByRole('button', { name: 'Consultar antes de reenviar' }))
    await screen.findByText('El simulador sigue en «Normal». Puedes reenviar la acción: conserva su clave y no se aplicará dos veces.')
    service.on('urgenciaSetSimulation', () => {
      service.shift = withQueue(boxShift(6, 'free'), { simulationMode: 'no_capacity' })
      return answer(200, { mode: 'no_capacity' })
    })
    await user.click(screen.getByRole('button', { name: 'Reenviar la misma acción' }))
    await waitFor(() => expect(announced()).toContain('Simulador de camas en «Sin capacidad».'))
    const [first, second] = service.requests('urgenciaSetSimulation')
    expect(second?.key).toBe(first?.key)
  })

  it('checks the queue before repeating a request whose answer was lost, and repeats it with the same key', async () => {
    const { service, user } = await openConsole(boxShift(5, 'free'))
    service.on('startDispatch', () => { throw new LostAnswer() })
    service.on('readDispatch', () => answer(200, dispatchOf('enProceso')))
    await goTo(user, 'Solicitudes')
    await user.click(request())
    await screen.findByText('No sabemos si el servicio aplicó esta acción.')
    expect(request().getAttribute('aria-disabled')).toBe('true')
    await user.click(screen.getByRole('button', { name: 'Consultar antes de reenviar' }))
    await screen.findByText('El turno no tiene una solicitud nueva. Puedes reenviar la acción: conserva su clave y no se aplicará dos veces.')

    service.on('startDispatch', () => {
      service.shift = boxShift(6, 'processing')
      return answer(202, { operationId: 'op-1' })
    })
    await user.click(screen.getByRole('button', { name: 'Reenviar la misma acción' }))
    await screen.findByText('La solicitud op-1 salió para PAC-103. Su respuesta aparece en la tabla.')
    const [first, second] = service.requests('startDispatch')
    expect(second?.key).toBe(first?.key)
    expect(second?.body).toEqual(first?.body)
    expect(screen.queryByText('No sabemos si el servicio aplicó esta acción.')).toBeNull()

    // The transition of the operation is counted once, and its alert has not been announced twice.
    await goTo(user, 'Actividad')
    expect(column('Transiciones', 'Cambio')).toEqual(['Sin solicitud → En curso', 'Esperando triage → En cola', 'Sin visita → Esperando triage'])
    expect(announced().filter((text) => text?.startsWith('Alerta:'))).toEqual([])
  })

  it('finds the request of a lost answer in the queue, and warns that the revision moved', async () => {
    const { service, user } = await openConsole(boxShift(5, 'free'))
    service.on('startDispatch', () => {
      service.shift = boxShift(6, 'processing')
      throw new LostAnswer()
    })
    service.on('readDispatch', () => answer(200, dispatchOf('enProceso')))
    await goTo(user, 'Solicitudes')
    await user.click(request())
    await user.click(await screen.findByRole('button', { name: 'Consultar antes de reenviar' }))
    await screen.findByText(/^El servicio registró op-1 desde tu envío\. Si es la tuya, da la acción por terminada\./)
    await user.click(screen.getByRole('button', { name: 'Dar por terminada' }))
    expect(screen.queryByRole('button', { name: 'Reenviar la misma acción' })).toBeNull()
    expect(service.requests('startDispatch')).toHaveLength(1)
  })

  it('warns that the revision moved when the lost request left no trace', async () => {
    const { service, user } = await openConsole(boxShift(5, 'free'))
    service.on('startDispatch', () => {
      service.shift = boxShift(6, 'free')
      throw new LostAnswer()
    })
    await goTo(user, 'Solicitudes')
    await user.click(request())
    await user.click(await screen.findByRole('button', { name: 'Consultar antes de reenviar' }))
    await screen.findByText(/La revisión pasó de 5 a 6: si la solicitud original no llegó, el servicio la rechazará por desactualizada y no reservará nada\./)
  })
})

describe('I1 to I3 · a page that fell behind', () => {
  it('receives a 409 from an old page, reads the queue as it is now and asks again with the new revision', async () => {
    const { service, user } = await openConsole(boxShift(5, 'free'))
    // Another page moved the shift while this one kept the revision 5.
    service.shift = boxShift(6, 'free')
    service.on('startDispatch', () => refusal(409, 'stale_dispatch'))
    await goTo(user, 'Solicitudes')
    await user.click(request())
    await screen.findByText(
      'La cola cambió desde la revisión que ves, o el turno activo es otro. La solicitud no se aplicó ni reservó nada: revisa la cola y vuelve a pedir el siguiente box.',
    )
    expect(screen.getByText('Código stale_dispatch')).toBeTruthy()
    await waitFor(() => expect(screen.getByText('Revisión').nextElementSibling?.textContent).toBe('6'))
    expect(screen.getByText('El turno no tiene solicitudes de box.')).toBeTruthy()
  })

  it('asks again after the refusal with a new key and the revision that it reads now', async () => {
    const { service, user } = await openConsole(boxShift(5, 'free'))
    service.shift = boxShift(6, 'free')
    service.on('startDispatch', () => refusal(409, 'stale_dispatch'))
    await goTo(user, 'Solicitudes')
    await user.click(request())
    await screen.findByText('Código stale_dispatch')
    service.on('startDispatch', () => {
      service.shift = boxShift(7, 'processing')
      return answer(202, { operationId: 'op-1' })
    })
    service.on('readDispatch', () => answer(200, dispatchOf('enProceso')))
    await user.click(request())
    await screen.findByText('La solicitud op-1 salió para PAC-103. Su respuesta aparece en la tabla.')
    const [first, second] = service.requests('startDispatch')
    expect(first?.body).toEqual({ expectedRunId: 'run-1', expectedRevision: 5 })
    expect(second?.body).toEqual({ expectedRunId: 'run-1', expectedRevision: 6 })
    expect(second?.key).not.toBe(first?.key)
  })

  it.each([
    ['run_paused', 'Los despachos están en pausa y no admiten una solicitud nueva. Nada cambió.'],
    ['circuit_open', 'La protección de camas está abierta y no admite una solicitud nueva. Concilia antes de pedir otro box. Nada cambió.'],
    ['no_eligible_visit', 'No hay una visita elegible para pedir un box. Nada cambió.'],
    ['replay_read_only', 'El turno activo es una reproducción de solo lectura y no admite esta acción. Nada cambió.'],
  ])('explains the refusal %s of the service', async (code, text) => {
    const { service, user } = await openConsole(boxShift(5, 'free'))
    service.on('startDispatch', () => refusal(409, code))
    await goTo(user, 'Solicitudes')
    await user.click(request())
    await screen.findByText(text)
    expect(screen.getByText(`Código ${code}`)).toBeTruthy()
  })
})

describe('W5 · the history agrees with the results', () => {
  it('counts the attempts and the retries of the order and lists each attempt and each change', async () => {
    const { user } = await openConsole(boxShift(7, 'reserved'))
    await goTo(user, 'Actividad')
    expect(indicator('Intentos de reserva')).toBe('3')
    expect(indicator('Reintentos')).toBe('2')
    expect(column('Otras anotaciones', 'Tipo')).toEqual(['Intento de reserva', 'Intento de reserva', 'Intento de reserva'])
    expect(column('Otras anotaciones', 'Causa')).toEqual(['Intento 3', 'Intento 2', 'Intento 1'])
    expect(column('Transiciones', 'Cambio')).toEqual([
      'En curso → Box reservado',
      'Sin solicitud → En curso',
      'Esperando triage → En cola',
      'Sin visita → Esperando triage',
    ])
    expect(column('Transiciones', 'Visita')).toEqual(['Solicitud op-1 de visit-103', 'Solicitud op-1 de visit-103', 'visit-103', 'visit-103'])
  })
})
