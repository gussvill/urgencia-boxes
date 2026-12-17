import { act, cleanup, render, screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { describe, expect, it } from 'vitest'
import { App } from '../../src/App'
import { alerts, announced, column, fill, goTo, kindOfShift, openConsole, startShift } from '../support/console'
import { answer, LostAnswer, Service } from '../support/service'
import { example, shift, waiting } from '../support/shift'

const later = () => act(() => new Promise((resolve) => setTimeout(resolve, 20)))

describe('SCN-032 · only the active run changes the view', () => {
  function openEmptyRun(service: Service) {
    service.on('startScenario', () => {
      service.shift = shift(0, { runId: 'run-2' })
      return answer(201, { runId: 'run-2', revision: 0 })
    })
  }

  it.each(['readQueue', 'readAlerts', 'readHistory'] as const)('drops a late %s of the previous run', async (operation) => {
    const { service, user } = await openConsole(example.atTheLimit)
    openEmptyRun(service)
    const release = service.hold(operation)
    service.shift = example.oneSecondLater
    await user.click(screen.getByRole('button', { name: 'Actualizar' }))
    await waitFor(() => expect(service.requests(operation).length).toBeGreaterThan(1))
    await startShift(user, 'Turno vacío')
    await screen.findByText('La cola está vacía.')

    release()
    await later()
    expect(screen.getByText('La cola está vacía.')).toBeTruthy()
    expect(screen.queryByText('PAC-104')).toBeNull()
    await goTo(user, 'Reloj y alertas')
    expect(screen.getByText('El turno no tiene alertas.')).toBeTruthy()
  })

  it('drops the late answer of an action of the previous run', async () => {
    const { service, user } = await openConsole(example.atTheLimit)
    openEmptyRun(service)
    service.on('advanceClock', () => answer(200, { now: example.oneSecondLater.queue.simulatedAt, revision: 10 }))
    const release = service.hold('advanceClock')
    await goTo(user, 'Reloj y alertas')
    await user.click(screen.getByRole('button', { name: 'Avanzar 1 segundo' }))
    await startShift(user, 'Turno vacío')
    await screen.findByText('La cola está vacía.')
    const before = announced()

    release()
    await later()
    expect(announced()).toEqual(before)
    expect(screen.queryByText(/^El reloj del turno marca/)).toBeNull()
    expect(screen.getByText('Hora del turno').nextElementSibling?.textContent).toBe('16-12-2026 00:00:00')
  })

  it('never goes back to an older revision of the same run', async () => {
    const { service, user } = await openConsole(example.atTheLimit)
    const release = service.hold('readQueue')
    await user.click(screen.getByRole('button', { name: 'Actualizar' }))
    service.on('advanceClock', () => {
      service.shift = example.oneSecondLater
      return answer(200, { now: example.oneSecondLater.queue.simulatedAt, revision: 10 })
    })
    await goTo(user, 'Reloj y alertas')
    await user.click(screen.getByRole('button', { name: 'Avanzar 1 segundo' }))
    release()
    await waitFor(() => expect(alerts()).toHaveLength(3))
    await later()
    await goTo(user, 'Cola')
    expect(column('Cola de espera', 'Paciente')).toEqual(['PAC-103', 'PAC-104', 'PAC-101', 'PAC-102'])
  })

  it('explains that the shift changed elsewhere, blocks the actions and waits for a decision', async () => {
    const { service, user } = await openConsole(example.atTheLimit)
    service.shift = shift(3, { runId: 'run-9', items: [waiting('PAC-555', 1, '00:00:00', 5, 5)] })
    await user.click(screen.getByRole('button', { name: 'Actualizar' }))
    await screen.findByText('El turno activo cambió fuera de esta página.')
    expect(column('Cola de espera', 'Paciente')).toHaveLength(4)
    await goTo(user, 'Reloj y alertas')
    await user.click(screen.getByRole('button', { name: 'Avanzar 1 segundo' }))
    expect(service.requests('advanceClock')).toHaveLength(0)

    await user.click(screen.getByRole('button', { name: 'Ver el turno activo' }))
    await goTo(user, 'Cola')
    await waitFor(() => expect(column('Cola de espera', 'Paciente')).toEqual(['PAC-555']))
    expect(screen.queryByText('El turno activo cambió fuera de esta página.')).toBeNull()
  })

  it('starts another run only after a confirmation, and Escape returns to the control', async () => {
    const { service, user } = await openConsole(example.atTheLimit)
    openEmptyRun(service)
    const trigger = screen.getByRole('button', { name: 'Iniciar otro turno' })
    await user.click(trigger)
    const question = screen.getByRole('group', { name: 'Confirmar otro turno' })
    expect(question.contains(document.activeElement)).toBe(true)
    await user.keyboard('{Escape}')
    expect(screen.queryByRole('group', { name: 'Confirmar otro turno' })).toBeNull()
    expect(document.activeElement).toBe(trigger)
    expect(service.requests('startScenario')).toHaveLength(0)

    await startShift(user, 'Turno vacío')
    await screen.findByText('La cola está vacía.')
    expect(service.requests('startScenario').map((request) => request.body)).toEqual([{ scenario: 'empty' }])
  })

  it('discards the selection and the draft of the previous run', async () => {
    const { service, user } = await openConsole(example.atTheLimit)
    openEmptyRun(service)
    await user.click(screen.getByRole('button', { name: 'PAC-104' }))
    await goTo(user, 'Eventos')
    await fill(user, 'Paciente', 'PAC-104')
    await startShift(user, 'Turno vacío')
    await waitFor(() => expect(screen.getByRole<HTMLInputElement>('textbox', { name: 'Paciente' }).value).toBe(''))
    await goTo(user, 'Cola')
    expect(screen.queryByRole('region', { name: 'Detalle de PAC-104' })).toBeNull()
  })

  it('repeats a start with its key when the answer was lost, and the service returns the same run', async () => {
    const { service, user } = await openConsole(example.atTheLimit)
    service.on('startScenario', () => { throw new LostAnswer() })
    await startShift(user, 'Turno vacío')
    await screen.findByText('No sabemos si el servicio aplicó esta acción.')
    await user.click(screen.getByRole('button', { name: 'Consultar antes de reenviar' }))
    await screen.findByText('El turno activo sigue siendo el mismo. Puedes reenviar la acción: conserva su clave y no se aplicará dos veces.')
    openEmptyRun(service)
    await user.click(screen.getByRole('button', { name: 'Reenviar la misma acción' }))
    await screen.findByText('La cola está vacía.')
    const [first, second] = service.requests('startScenario')
    expect(second).toEqual(first)
  })

  it('recognizes that the lost start may have opened the run that is active now', async () => {
    const { service, user } = await openConsole(example.atTheLimit)
    service.on('startScenario', () => {
      service.shift = shift(0, { runId: 'run-2' })
      throw new LostAnswer()
    })
    await startShift(user, 'Turno vacío')
    await user.click(await screen.findByRole('button', { name: 'Consultar antes de reenviar' }))
    await screen.findByText(/^El turno activo es otro y puede ser el que pidió esta acción\./)
    expect(screen.getByText('El turno activo cambió fuera de esta página.')).toBeTruthy()
    openEmptyRun(service)
    await user.click(screen.getByRole('button', { name: 'Reenviar la misma acción' }))
    await screen.findByText('La cola está vacía.')
    expect(screen.queryByText('El turno activo cambió fuera de esta página.')).toBeNull()
  })

  it('tells the isolated example from the live shift, also after a reload', async () => {
    const { service, user } = await openConsole(shift(0, { runId: 'run-0' }))
    expect(kindOfShift()).toBe('Operación en vivo')
    service.on('startScenario', () => {
      service.shift = example.atElevenOhFive
      return answer(201, { runId: 'run-1', revision: 11 })
    })
    await startShift(user, 'Ejemplo aislado de las 11:05')
    await waitFor(() => expect(kindOfShift()).toBe('Ejemplo aislado de las 11:05'))

    cleanup()
    render(<App />)
    await screen.findByRole('table', { name: 'Cola de espera' })
    expect(kindOfShift()).toBe('Ejemplo aislado de las 11:05')
    expect(service.requests('createSession')).toHaveLength(0)
  })
})

describe('SCN-032 · the session decides what is visible', () => {
  it('hides the shift when the session ends and opens another one only on request', async () => {
    const { service, user } = await openConsole(example.atTheLimit)
    service.shift = undefined
    await user.click(screen.getByRole('button', { name: 'Actualizar' }))
    await screen.findByText('La sesión terminó. Sus turnos ya no están disponibles.')
    expect(screen.queryByText('PAC-104')).toBeNull()
    expect(service.requests('createSession')).toHaveLength(0)

    service.on('createSession', () => {
      service.shift = shift(0, { runId: 'run-5' })
      return answer(201, { runId: 'run-5', revision: 0, csrfToken: service.csrfToken })
    })
    await user.click(screen.getByRole('button', { name: 'Abrir turno' }))
    await screen.findByText('La cola está vacía.')
    expect(service.requests('createSession')).toHaveLength(1)
  })

  it('explains a refused opening and lets the person try again', async () => {
    const service = new Service(undefined)
    const user = userEvent.setup()
    service.on('createSession', () => answer(429, { code: 'session_quota' }, { 'Retry-After': '3' }))
    render(<App />)
    await user.click(await screen.findByRole('button', { name: 'Abrir turno' }))
    await screen.findByText('Se alcanzó el límite de sesiones nuevas. Vuelve a intentarlo en 3 s.')
    service.on('createSession', () => { throw new LostAnswer() })
    await user.click(screen.getByRole('button', { name: 'Abrir turno' }))
    expect(await screen.findByText('El servicio no está disponible. Inténtalo de nuevo.')).toBeTruthy()
  })

  it('shows the active run of the session instead of opening a second session', async () => {
    const service = new Service(undefined)
    const user = userEvent.setup()
    render(<App />)
    const open = await screen.findByRole('button', { name: 'Abrir turno' })
    service.shift = example.atElevenOhFive
    await user.click(open)
    expect(within(await screen.findByRole('table', { name: 'Cola de espera' })).getByText('PAC-103')).toBeTruthy()
    expect(service.requests('createSession')).toHaveLength(0)
  })
})
