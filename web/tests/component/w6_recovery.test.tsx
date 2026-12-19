import { screen, within } from '@testing-library/react'
import { describe, expect, it } from 'vitest'
import type { Alert, Queue } from '../../src/api/contract'
import { boxShift, withQueue } from '../support/boxes'
import { alerts, announced, explanationOf, fill, goTo, lastResult, openConsole, openTool, rows } from '../support/console'
import { answer, LostAnswer, type Shift } from '../support/service'
import { at, shift } from '../support/shift'

const indicator = (name: string) => screen.getByText(name).nextElementSibling?.textContent
const press = (name: string) => screen.getByRole('button', { name })
const states = () => [indicator('Caída simulada de Camas'), indicator('Pausa de despachos'), indicator('Protección de camas')]
const resumed = 'Despachos reanudados para las visitas elegibles. Las dudas siguen bloqueadas y nada se duplica.'
const confirmation = 'Confirmar la reanudación'

/** PAC-103 waiting in C2 with no order, in one revision and with other values in its queue. */
const moved = (revision: number, change: Partial<Queue>, time = '01:05:00'): Shift => withQueue(boxShift(revision, 'free', 'run-1', time), change)

describe('W6 · the outage, the pause and the recovery are three different things', () => {
  it.each<[string, Partial<Queue>, string[]]>([
    ['an outage', { simulationMode: 'offline' }, ['Activa', 'No activa', 'Cerrada']],
    ['a pause', { paused: true }, ['No activa', 'Activa', 'Cerrada']],
    ['an open protection', { circuitOpen: true }, ['No activa', 'No activa', 'Abierta']],
    ['the three at once', { simulationMode: 'offline', paused: true, circuitOpen: true }, ['Activa', 'Activa', 'Abierta']],
  ])('shows %s without mixing it with the others', async (_name, change, expected) => {
    const { user } = await openConsole(moved(5, change))
    await goTo(user, 'Recuperación')
    expect(states()).toEqual(expected)
  })

  it('goes through the outage, the pause, the recovery and the explicit resume, with the clock and the events running', async () => {
    const { service, user } = await openConsole(moved(5, {}))
    // The service keeps its own state. Every step of the test moves it before the service answers.
    const course = { revision: 5, time: '01:05:00', queue: {} as Partial<Queue>, alerts: [] as Alert[], arrivals: [] as Queue['waitingTriage'] }
    const publish = (change: Partial<Queue> = {}) => {
      course.revision += 1
      course.queue = { ...course.queue, ...change }
      const next = moved(course.revision, { ...course.queue, waitingTriage: course.arrivals }, course.time)
      service.shift = { ...next, alerts: { ...next.alerts, items: course.alerts } }
    }
    const control = (change: Partial<Queue>, reply: object) =>
      service.on('controlDispatch', () => {
        publish(change)
        return answer(200, reply)
      })
    await goTo(user, 'Recuperación')
    expect(screen.getByText('No hay nada que recuperar.')).toBeTruthy()

    control({ simulationMode: 'offline' }, { paused: false })
    await user.click(press('Activar la caída'))
    await screen.findByText('Caída simulada activa. La pausa no está activa.')
    expect(service.requests('controlDispatch')[0]?.body).toEqual({ action: 'outage' })
    expect(states()).toEqual(['Activa', 'No activa', 'Cerrada'])

    control({ paused: true }, { paused: true })
    await user.click(press('Pausar despachos'))
    await screen.findByText('Despachos en pausa. La caída y la protección no cambiaron.')
    expect(states()).toEqual(['Activa', 'Activa', 'Cerrada'])

    // Two hours pass. The clock and the alerts go on, although the orders are stopped.
    service.on('advanceClock', () => {
      course.time = '03:05:00'
      course.alerts = [{ type: 'overdue', patientId: 'PAC-103', at: at('01:10:01') }]
      publish()
      return answer(200, { now: at('03:05:00'), revision: course.revision })
    })
    await openTool(user, 'Reloj')
    await user.click(press('Avanzar 2 horas'))
    await screen.findByText('El reloj del turno marca 16-12-2026 03:05:00.')
    expect(service.requests('advanceClock')[0]?.body).toEqual({ seconds: 7200 })
    expect(alerts()).toEqual(['Exceso del objetivo · PAC-103 · 01:10:01'])
    expect(announced().filter((text) => text === 'Alerta: Exceso del objetivo · PAC-103 · 16-12-2026 01:10:01.')).toHaveLength(1)

    // The events keep arriving while the outage lasts.
    service.on('recordEvent', () => {
      course.arrivals = [{ visitId: 'visit-902', patientId: 'PAC-902', arrivedAt: at('03:05:00') }]
      publish()
      return answer(200, { outcome: 'accepted', reason: null })
    })
    await openTool(user, 'Registrar')
    await fill(user, 'Paciente', 'PAC-902')
    await user.click(press('Confirmar llegada'))
    expect(await lastResult().findByText('Aceptado: llegada de PAC-902.')).toBeTruthy()
    await goTo(user, 'Cola')
    expect(screen.getByText('Llegada 03:05')).toBeTruthy()

    // The protection opens by itself. Restoring the service does not close it, and closing it does not lift the pause.
    await goTo(user, 'Recuperación')
    publish({ circuitOpen: true })
    await user.click(press('Actualizar'))
    await screen.findByText('La protección sigue abierta. Concilia para probar a Camas: la pausa no cambia por ello.')
    control({ simulationMode: 'normal' }, { paused: true })
    await user.click(press('Restaurar el servicio'))
    await screen.findByText('Servicio restablecido. La protección no se cierra por restaurar. La pausa sigue activa.')
    expect(states()).toEqual(['No activa', 'Activa', 'Abierta'])

    control({ circuitOpen: false }, { paused: true, probePerformed: true, operationId: 'op-9' })
    await user.click(press('Conciliar'))
    await screen.findByText(
      'Camas respondió a la sonda y la protección puede cerrarse. La pausa sigue activa. La reanudación sigue siendo explícita.',
    )
    expect(states()).toEqual(['No activa', 'Activa', 'Cerrada'])
    expect(screen.getByText('La protección está cerrada. La pausa sigue activa: reanuda de forma explícita.')).toBeTruthy()

    // The resume asks first, and no order goes out because of it.
    const trigger = press('Reanudar despachos')
    await user.click(trigger)
    const question = screen.getByRole('group', { name: confirmation })
    expect(within(question).getByText(/^Reanudar levanta la pausa para las visitas elegibles, en el orden de la cola\./)).toBeTruthy()
    expect(document.activeElement).toBe(within(question).getByRole('button', { name: 'Reanudar los despachos' }))
    await user.keyboard('{Escape}')
    expect(screen.queryByRole('group', { name: confirmation })).toBeNull()
    expect(document.activeElement).toBe(trigger)
    expect(service.requests('controlDispatch')).toHaveLength(4)

    control({ paused: false }, { paused: false })
    await user.click(trigger)
    await user.click(press('Reanudar los despachos'))
    await screen.findByText(resumed)
    expect(service.requests('controlDispatch')[4]?.body).toEqual({ action: 'resume' })
    expect(states()).toEqual(['No activa', 'No activa', 'Cerrada'])
    expect(document.activeElement).toBe(trigger)
    expect(service.requests('startDispatch')).toHaveLength(0)
    expect(announced()).toContain(`Recuperación: ${resumed}`)
    expect(new Set(service.requests('controlDispatch').map((request) => request.key)).size).toBe(5)
  })

  it('tells when the probe is not due yet and when it failed, and every probe has its own key', async () => {
    const { service, user } = await openConsole(moved(5, { circuitOpen: true }))
    service.on('controlDispatch', () => answer(409, { code: 'probe_not_due', retryAfterSeconds: 17 }))
    await goTo(user, 'Recuperación')
    await user.click(press('Conciliar'))
    await screen.findByText('La sonda de camas todavía no está habilitada y no se consultó nada. Espera 17 s reales y concilia de nuevo.')
    expect(screen.getByText('Código probe_not_due')).toBeTruthy()

    service.on('controlDispatch', () => answer(503, { code: 'probe_failed', probePerformed: true, operationId: 'op-9' }))
    await user.click(press('Conciliar'))
    await screen.findByText('La sonda de camas falló. La protección sigue abierta: espera 30 s reales y concilia con una acción nueva.')
    expect(screen.queryByText('No sabemos si el servicio aplicó esta acción.')).toBeNull()
    expect(screen.queryByText('Código probe_not_due')).toBeNull()
    expect(states()).toEqual(['No activa', 'No activa', 'Abierta'])

    service.on('controlDispatch', () => {
      service.shift = moved(6, { circuitOpen: false })
      return answer(200, { paused: false, probePerformed: true, operationId: 'op-10' })
    })
    await user.click(press('Conciliar'))
    await screen.findByText('Camas respondió a la sonda y la protección puede cerrarse. La pausa no está activa. La reanudación sigue siendo explícita.')
    expect(states()).toEqual(['No activa', 'No activa', 'Cerrada'])
    expect(new Set(service.requests('controlDispatch').map((request) => request.key)).size).toBe(3)
  })

  it('lists the requests that are held with the reason of each one', async () => {
    const held = boxShift(7, 'processing')
    held.queue.paused = true
    held.queue.pendingOperations = [
      { operationId: 'op-1', visitId: 'visit-103', patientId: 'PAC-103', attempts: 1, resolution: 'processing', status: 'processing', blockedReason: 'manual_pause', resultVersion: 1 },
    ]
    const { user } = await openConsole(held)
    await goTo(user, 'Recuperación')
    expect(indicator('Solicitudes con retención o duda')).toBe('1')
    expect(rows('Solicitudes retenidas o inciertas')).toEqual([
      ['op-1', 'PAC-103', '1', 'En curso, sin respuesta definitiva', 'Retenida: detenida por la pausa del turno'],
    ])
    expect(screen.getByText('La protección está cerrada. La pausa sigue activa y las solicitudes con duda siguen bloqueadas: reanuda de forma explícita.')).toBeTruthy()
  })

  it('lists the requests in doubt with their alert, and says that a doubt remains when nothing is paused', async () => {
    const { user } = await openConsole(boxShift(7, 'uncertain'))
    await goTo(user, 'Recuperación')
    expect(screen.getByText('Hay solicitudes retenidas o con duda. Concilia: nada se reasigna mientras persista la duda.')).toBeTruthy()
    expect(rows('Solicitudes retenidas o inciertas')).toEqual([
      ['op-1', 'PAC-103', '3', 'Incierta: no se sabe si Camas reservó el box. No se infiere ausencia ni una caída general.', 'Pendiente de box · PAC-103 · 16-12-2026 01:00:20'],
    ])
  })

  it('stops the controls in a replay and says why', async () => {
    const { service, user } = await openConsole(shift(3, { mode: 'replay' }))
    await goTo(user, 'Recuperación')
    const pause = press('Pausar despachos')
    expect(pause.getAttribute('aria-disabled')).toBe('true')
    expect(explanationOf(pause)).toBe('La reproducción es de solo lectura. Inicia otro turno para operar.')
    await user.click(pause)
    await user.click(press('Reanudar despachos'))
    expect(screen.queryByRole('group', { name: confirmation })).toBeNull()
    expect(service.requests('controlDispatch')).toHaveLength(0)
  })

  it('checks the state before repeating a control whose answer was lost, and a change is not repeated', async () => {
    const { service, user } = await openConsole(moved(5, {}))
    service.on('controlDispatch', () => {
      service.shift = moved(6, { paused: true })
      throw new LostAnswer()
    })
    await goTo(user, 'Recuperación')
    await user.click(press('Pausar despachos'))
    await user.click(await screen.findByRole('button', { name: 'Consultar antes de reenviar' }))
    await screen.findByText('Pausa activa, protección cerrada, caída simulada no activa. Algo cambió desde tu envío. Si fue tu acción, dala por terminada.')
    await user.click(press('Dar por terminada'))
    expect(service.requests('controlDispatch')).toHaveLength(1)
    expect(states()).toEqual(['No activa', 'Activa', 'Cerrada'])
  })

  it('repeats a lost reconciliation with its own key when nothing changed', async () => {
    const { service, user } = await openConsole(moved(5, { circuitOpen: true }))
    service.on('controlDispatch', () => { throw new LostAnswer() })
    await goTo(user, 'Recuperación')
    await user.click(press('Conciliar'))
    await user.click(await screen.findByRole('button', { name: 'Consultar antes de reenviar' }))
    await screen.findByText(
      'Pausa no activa, protección abierta, caída simulada no activa. Nada cambió desde tu envío. Puedes reenviar la acción: conserva su clave y no se aplicará dos veces.',
    )
    service.on('controlDispatch', () => {
      service.shift = moved(6, { circuitOpen: false })
      return answer(200, { paused: false, probePerformed: true, operationId: 'op-9' })
    })
    await user.click(press('Reenviar la misma acción'))
    await screen.findByText('Camas respondió a la sonda y la protección puede cerrarse. La pausa no está activa. La reanudación sigue siendo explícita.')
    const [first, second] = service.requests('controlDispatch')
    expect(second?.key).toBe(first?.key)
  })

  it('applies a reconciliation that did not probe without saying that the protection closed', async () => {
    const { service, user } = await openConsole(moved(5, {}))
    service.on('controlDispatch', () => answer(200, { paused: false }))
    await goTo(user, 'Recuperación')
    await user.click(press('Conciliar'))
    await screen.findByText('Conciliación hecha sin sonda. La pausa no está activa.')
    expect(service.requests('controlDispatch')[0]?.body).toEqual({ action: 'reconcile' })
  })

  it('does not tell a restoration when the simulator keeps Camas offline, and sends the person to the requests', async () => {
    // The outage comes from the mode of the simulator, as in CA6: the service has nothing to restore and changes nothing.
    const { service, user } = await openConsole(moved(5, { simulationMode: 'offline' }))
    service.on('controlDispatch', () => answer(200, { paused: false }))
    await goTo(user, 'Recuperación')
    expect(screen.getByText('Termina la caída que activó «Activar la caída». No cambia el modo «Sin conexión» del simulador, que se elige en Boxes, en «Solicitudes». No cierra la protección ni reanuda.')).toBeTruthy()

    await user.click(press('Restaurar el servicio'))
    const told =
      'Camas sigue sin conexión. Esa caída viene del modo del simulador y restaurar el servicio no la termina: cambia el modo en Boxes, en «Solicitudes». La pausa no está activa.'
    await screen.findByText(told)

    expect(service.requests('controlDispatch')[0]?.body).toEqual({ action: 'restore' })
    expect(states()).toEqual(['Activa', 'No activa', 'Cerrada'])
    expect(screen.queryByText(/Servicio restablecido/)).toBeNull()
    expect(announced()).toContain(`Recuperación: ${told}`)
    expect(announced().filter((text) => /restablecid/i.test(text))).toEqual([])
  })

  it('does not tell the state of Camas after a restoration that the page could not read back', async () => {
    const { service, user } = await openConsole(moved(5, { simulationMode: 'offline' }))
    service.on('controlDispatch', () => {
      service.on('readQueue', () => { throw new LostAnswer() })
      return answer(200, { paused: false })
    })
    await goTo(user, 'Recuperación')
    await user.click(press('Restaurar el servicio'))
    await screen.findByText(
      'El servicio respondió, pero la consola no pudo leer el estado de Camas después de restaurar. Revisa la caída simulada cuando vuelva la conexión. La pausa no está activa.',
    )
    expect(screen.queryByText(/Servicio restablecido|Camas sigue sin conexión/)).toBeNull()
  })

  it('does not tell a restoration when there was no outage to end', async () => {
    const { service, user } = await openConsole(moved(5, {}))
    service.on('controlDispatch', () => answer(200, { paused: false }))
    await goTo(user, 'Recuperación')
    await user.click(press('Restaurar el servicio'))
    await screen.findByText('No había una caída simulada que terminar. Camas no cambió. La pausa no está activa.')
    expect(screen.queryByText(/Servicio restablecido/)).toBeNull()
    expect(states()).toEqual(['No activa', 'No activa', 'Cerrada'])
  })
})

describe('A1 to A3 · the recovery works with the keyboard and keeps the draft', () => {
  it('opens, leaves and accepts the confirmation with the keyboard, and the focus returns to its control', async () => {
    const { service, user } = await openConsole(moved(5, { paused: true }))
    service.on('controlDispatch', () => {
      service.shift = moved(6, { paused: false })
      return answer(200, { paused: false })
    })
    await goTo(user, 'Recuperación')
    const trigger = press('Reanudar despachos')
    trigger.focus()
    await user.keyboard('{Enter}')
    const accept = within(screen.getByRole('group', { name: confirmation })).getByRole('button', { name: 'Reanudar los despachos' })
    expect(document.activeElement).toBe(accept)
    await user.tab()
    expect(document.activeElement).toBe(press('Cancelar'))
    await user.keyboard('{Enter}')
    expect(screen.queryByRole('group', { name: confirmation })).toBeNull()
    expect(document.activeElement).toBe(trigger)
    expect(service.requests('controlDispatch')).toHaveLength(0)

    await user.keyboard('{Enter}')
    await user.keyboard('{Enter}')
    await screen.findByText(resumed)
    expect(document.activeElement).toBe(trigger)
    expect(announced().filter((text) => text === `Recuperación: ${resumed}`)).toHaveLength(1)
  })

  it('keeps the draft of another form while the shift moves under the recovery', async () => {
    const { service, user } = await openConsole(moved(5, {}))
    await openTool(user, 'Registrar')
    await fill(user, 'Paciente', 'PAC-902')
    await goTo(user, 'Recuperación')
    service.shift = moved(6, { paused: true })
    await user.click(press('Actualizar'))
    await screen.findByText('La protección está cerrada. La pausa sigue activa: reanuda de forma explícita.')
    await openTool(user, 'Registrar')
    expect((screen.getByRole('textbox', { name: 'Paciente' }) as HTMLInputElement).value).toBe('PAC-902')
  })
})
