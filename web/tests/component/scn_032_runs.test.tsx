import { act, cleanup, render, screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { describe, expect, it } from 'vitest'
import { App } from '../../src/App'
import { alerts, announced, changeElsewhere, column, explanationOf, fill, goTo, importButton, kindOfShift, openConsole, openTool, startShift } from '../support/console'
import { answer, LostAnswer, refusal, Service } from '../support/service'
import { example, shift, waiting } from '../support/shift'

const later = () => act(() => new Promise((resolve) => setTimeout(resolve, 20)))
const lostStart = 'El turno activo es otro y puede ser el que pidió esta acción. Si el envío original llegó, reenviarla con su clave '
  + 'devuelve ese mismo turno. Si no llegó, abre uno nuevo que reemplaza al activo.'
const timeOfShift = () => screen.getByText('Hora simulada del turno').nextElementSibling?.textContent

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
    await openTool(user, 'Reloj')
    expect(screen.getByText('El turno no tiene alertas.')).toBeTruthy()
  })

  it('never goes back to an older revision of the same run', async () => {
    const { service, user } = await openConsole(example.atTheLimit)
    const release = service.hold('readQueue')
    await user.click(screen.getByRole('button', { name: 'Actualizar' }))
    service.on('advanceClock', () => {
      service.shift = example.oneSecondLater
      return answer(200, { now: example.oneSecondLater.queue.simulatedAt, revision: 10 })
    })
    await openTool(user, 'Reloj')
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
    await openTool(user, 'Reloj')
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
    await goTo(user, 'Otro turno')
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
    await openTool(user, 'Registrar')
    await fill(user, 'Paciente', 'PAC-104')
    await startShift(user, 'Turno vacío')
    expect(screen.queryByRole('textbox', { name: 'Paciente' })).toBeNull()
    await openTool(user, 'Registrar')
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
    await screen.findByText(lostStart)
    expect(screen.getByText('El turno activo cambió fuera de esta página.')).toBeTruthy()
    openEmptyRun(service)
    await user.click(screen.getByRole('button', { name: 'Reenviar la misma acción' }))
    await screen.findByText('La cola está vacía.')
    expect(screen.queryByText('El turno activo cambió fuera de esta página.')).toBeNull()
  })

  it('says that a resent start opens a new shift when the first one never arrived, and that one replaces the active', async () => {
    const { service, user } = await openConsole(example.atTheLimit)
    service.on('startScenario', () => { throw new LostAnswer() })
    await startShift(user, 'Turno vacío')
    const check = await screen.findByRole('button', { name: 'Consultar antes de reenviar' })
    service.shift = shift(3, { runId: 'run-9', time: '08:00:00' })
    await user.click(check)
    await screen.findByText(lostStart)
    expect(timeOfShift()).toBe('16-12-2026 11:00:00')

    openEmptyRun(service)
    await user.click(screen.getByRole('button', { name: 'Reenviar la misma acción' }))
    await waitFor(() => expect(timeOfShift()).toBe('16-12-2026 00:00:00'))
    expect(kindOfShift()).toBe('Operación en vivo')
    expect(screen.queryByText('El turno activo cambió fuera de esta página.')).toBeNull()
    const [first, second] = service.requests('startScenario')
    expect(second).toEqual(first)
  })

  it('shows the active shift only after the person ends a lost start', async () => {
    const { service, user } = await openConsole(example.atTheLimit)
    service.on('startScenario', () => {
      service.shift = shift(0, { runId: 'run-2' })
      throw new LostAnswer()
    })
    await startShift(user, 'Turno vacío')
    await user.click(await screen.findByRole('button', { name: 'Consultar antes de reenviar' }))
    const show = await screen.findByRole('button', { name: 'Ver el turno activo' })
    expect(show.getAttribute('aria-disabled')).toBe('true')
    await user.click(show)
    await later()
    expect(screen.queryByText('La cola está vacía.')).toBeNull()

    await user.click(await screen.findByRole('button', { name: 'Dar por terminada' }))
    await waitFor(() => expect(show.getAttribute('aria-disabled')).toBe('false'))
    await user.click(show)
    await screen.findByText('La cola está vacía.')
    expect(screen.queryByText('No sabemos si el servicio aplicó esta acción.')).toBeNull()
    expect(screen.getByRole('button', { name: 'Iniciar otro turno' }).getAttribute('aria-disabled')).toBe('false')
  })

  it('does not take for its own a shift that another page opened after the one it asked for', async () => {
    const { service, user } = await openConsole(example.atTheLimit)
    service.on('startScenario', () => {
      service.shift = shift(5, { runId: 'run-9' })
      return answer(201, { runId: 'run-2', revision: 0 })
    })
    await startShift(user, 'Ejemplo aislado de las 11:05')
    await screen.findByText('El turno activo cambió fuera de esta página.')
    expect(column('Cola de espera', 'Paciente')).toHaveLength(4)
    await user.click(screen.getByRole('button', { name: 'Ver el turno activo' }))
    await screen.findByText('La cola está vacía.')
    expect(kindOfShift()).toBe('No informado por el servicio')
  })

  it('stops the clock and the import while another shift is being opened', async () => {
    const { service, user } = await openConsole(example.atTheLimit)
    openEmptyRun(service)
    const release = service.hold('startScenario')
    await startShift(user, 'Turno vacío')
    await waitFor(() => expect(service.requests('startScenario')).toHaveLength(1))
    await openTool(user, 'Reloj')
    const advance = screen.getByRole('button', { name: 'Avanzar 1 segundo' })
    expect(advance.getAttribute('aria-disabled')).toBe('true')
    expect(explanationOf(advance)).toBe('Se está abriendo otro turno.')
    await user.click(advance)
    await goTo(user, 'Archivo')
    expect(importButton().getAttribute('aria-disabled')).toBe('true')
    expect(explanationOf(importButton())).toBe('Se está abriendo otro turno.')
    expect(service.requests('advanceClock')).toHaveLength(0)

    release()
    await screen.findByText('La cola está vacía.')
    await openTool(user, 'Reloj')
    await waitFor(() => expect(screen.getByRole('button', { name: 'Avanzar 1 segundo' }).getAttribute('aria-disabled')).toBe('false'))
  })

  it('tells the isolated example from the live shift, also after a reload', async () => {
    const { service, user } = await openConsole(shift(0, { runId: 'run-0' }))
    expect(kindOfShift()).toBe('No informado por el servicio')
    service.on('startScenario', () => {
      service.shift = example.atElevenOhFive
      return answer(201, { runId: 'run-1', revision: 11 })
    })
    await startShift(user, 'Ejemplo aislado de las 11:05')
    await waitFor(() => expect(kindOfShift()).toBe('Ejemplo aislado de las 11:05'))

    cleanup()
    render(<App />)
    await screen.findByRole('group', { name: 'Plano de la urgencia' })
    expect(kindOfShift()).toBe('Ejemplo aislado de las 11:05')
    expect(service.requests('createSession')).toHaveLength(0)
  })
})

describe('SCN-032 · an action belongs to the run where it started', () => {
  const unresolved = 'Hay una acción sin resultado conocido. Espera su respuesta o resuélvela antes de seguir.'
  const pending = 'Hay una acción sin resultado conocido y puede haberse aplicado al turno activo. '
    + 'Espera su respuesta o resuélvela en su formulario antes de verlo.'
  const elsewhere = 'El turno activo ya es otro. Reenviar la acción desde aquí la aplicaría en un turno que no ves.'

  type Opened = Awaited<ReturnType<typeof openConsole>>
  const actions = {
    recordEvent: {
      prepare: async ({ user }: Opened) => {
        await openTool(user, 'Registrar')
        await fill(user, 'Paciente', 'PAC-901')
      },
      button: 'Confirmar llegada',
      accepted: { outcome: 'accepted', reason: null },
    },
    advanceClock: {
      prepare: ({ user }: Opened) => openTool(user, 'Reloj'),
      button: 'Avanzar 1 segundo',
      accepted: { now: example.oneSecondLater.queue.simulatedAt, revision: 10 },
    },
  }
  const names = ['recordEvent', 'advanceClock'] as const

  it.each(names)('opens no other shift while %s has no known result', async (name) => {
    const opened = await openConsole(example.atTheLimit)
    const { service, user } = opened
    const { prepare, button, accepted } = actions[name]
    service.on(name, () => answer(200, accepted))
    const release = service.hold(name)
    await prepare(opened)
    await user.click(screen.getByRole('button', { name: button }))
    await goTo(user, 'Otro turno')
    const start = screen.getByRole('button', { name: 'Iniciar otro turno' })
    await waitFor(() => expect(start.getAttribute('aria-disabled')).toBe('true'))
    expect(explanationOf(start)).toBe(unresolved)
    await user.click(start)
    expect(screen.queryByRole('group', { name: 'Confirmar otro turno' })).toBeNull()
    await goTo(user, 'Archivo')
    expect(importButton().getAttribute('aria-disabled')).toBe('true')
    expect(explanationOf(importButton())).toBe(unresolved)

    release()
    await waitFor(() => expect(start.getAttribute('aria-disabled')).toBe('false'))
    expect(importButton().getAttribute('aria-disabled')).toBe('false')
  })

  it.each(names)('stops another form while %s has no known result', async (name) => {
    const opened = await openConsole(example.atTheLimit)
    const { service, user } = opened
    const other = name === 'recordEvent' ? 'advanceClock' : 'recordEvent'
    service.on(name, () => { throw new LostAnswer() })
    await actions[name].prepare(opened)
    await user.click(screen.getByRole('button', { name: actions[name].button }))
    await screen.findByText('No sabemos si el servicio aplicó esta acción.')
    await actions[other].prepare(opened)
    const stopped = screen.getByRole('button', { name: actions[other].button })
    expect(stopped.getAttribute('aria-disabled')).toBe('true')
    expect(explanationOf(stopped)).toBe(unresolved)
    await user.click(stopped)
    expect(service.requests(other)).toHaveLength(0)
  })

  it.each([
    ['recordEvent', 'recordEvent'], ['recordEvent', 'readQueue'], ['advanceClock', 'advanceClock'], ['advanceClock', 'readQueue'],
  ] as const)('keeps the shift of %s until its result is known, although another page opened one and %s was late', async (name, late) => {
    const opened = await openConsole(example.atTheLimit)
    const { service, user } = opened
    const { prepare, button, accepted } = actions[name]
    service.on(name, () => answer(200, accepted))
    await prepare(opened)
    const readings = service.requests('readQueue').length
    const release = service.hold(late)
    await user.click(screen.getByRole('button', { name: button }))
    await waitFor(() => expect(service.requests(name)).toHaveLength(1))
    if (late === 'readQueue') await waitFor(() => expect(service.requests('readQueue').length).toBeGreaterThan(readings))
    await changeElsewhere(user, service, shift(3, { runId: 'run-9' }))
    const show = screen.getByRole('button', { name: 'Ver el turno activo' })
    expect(show.getAttribute('aria-disabled')).toBe('true')
    expect(explanationOf(show)).toBe(pending)
    await user.click(show)
    await later()
    expect(screen.queryByText('La cola está vacía.')).toBeNull()
    const before = announced().length

    release()
    await screen.findByText('No sabemos si el servicio aplicó esta acción.')
    expect(screen.queryByText(/^El reloj del turno marca|^Aceptado/)).toBeNull()
    await user.click(screen.getByRole('button', { name: 'Consultar antes de reenviar' }))
    await screen.findByText(elsewhere)
    await user.click(screen.getByRole('button', { name: 'Dar por terminada' }))
    await waitFor(() => expect(show.getAttribute('aria-disabled')).toBe('false'))
    await user.click(show)
    await screen.findByText('La cola está vacía.')
    expect(announced().slice(before).filter((text) => /^(Aceptado|Reloj avanzado)/.test(text ?? ''))).toEqual([])
    expect(timeOfShift()).toBe('16-12-2026 00:00:00')
  })

  it.each(names)('claims no result of %s for the visible shift when the active one changed on the way', async (name) => {
    const opened = await openConsole(example.atTheLimit)
    const { service, user } = opened
    service.on(name, () => {
      service.shift = shift(3, { runId: 'run-9' })
      return answer(200, actions[name].accepted)
    })
    await actions[name].prepare(opened)
    await user.click(screen.getByRole('button', { name: actions[name].button }))
    await screen.findByText('No sabemos si el servicio aplicó esta acción.')
    expect(screen.queryByText(/^El reloj del turno marca|^Aceptado/)).toBeNull()
    expect(screen.getByRole('button', { name: 'Ver el turno activo' })).toBeTruthy()
  })

  it.each(names)('does not resend %s after a lost answer when the active shift is another one', async (name) => {
    const opened = await openConsole(example.atTheLimit)
    const { service, user } = opened
    service.on(name, () => { throw new LostAnswer() })
    await actions[name].prepare(opened)
    await user.click(screen.getByRole('button', { name: actions[name].button }))
    const check = await screen.findByRole('button', { name: 'Consultar antes de reenviar' })
    service.shift = shift(3, { runId: 'run-9' })
    await user.click(check)
    await screen.findByText(elsewhere)
    const resend = screen.getByRole('button', { name: 'Reenviar la misma acción' })
    expect(resend.getAttribute('aria-disabled')).toBe('true')
    await user.click(resend)
    expect(service.requests(name)).toHaveLength(1)
  })

  it.each(names)('stops the resend of %s when the shift changes after the check', async (name) => {
    const opened = await openConsole(example.atTheLimit)
    const { service, user } = opened
    service.on(name, () => { throw new LostAnswer() })
    await actions[name].prepare(opened)
    await user.click(screen.getByRole('button', { name: actions[name].button }))
    await user.click(await screen.findByRole('button', { name: 'Consultar antes de reenviar' }))
    const resend = await screen.findByRole('button', { name: 'Reenviar la misma acción' })
    expect(resend.getAttribute('aria-disabled')).toBe('false')
    await changeElsewhere(user, service, shift(3, { runId: 'run-9' }))
    expect(resend.getAttribute('aria-disabled')).toBe('true')
    expect(explanationOf(resend)).toBe('El turno activo es otro. Decide si quieres verlo antes de seguir.')
    await user.click(resend)
    expect(service.requests(name)).toHaveLength(1)
  })

  it.each(names)('explains that %s reached a replay that another page opened', async (name) => {
    const opened = await openConsole(example.atTheLimit)
    const { service, user } = opened
    service.on(name, () => {
      service.shift = shift(2, { runId: 'run-9', mode: 'replay' })
      return refusal(409, 'replay_read_only')
    })
    await actions[name].prepare(opened)
    await user.click(screen.getByRole('button', { name: actions[name].button }))
    await screen.findByText('El turno activo es una reproducción de solo lectura y no admite esta acción. Nada cambió.')
    expect(await screen.findByRole('button', { name: 'Ver el turno activo' })).toBeTruthy()
    expect(screen.queryByText(/con esta clave/)).toBeNull()
  })
})

describe('SCN-032 · the session decides what is visible', () => {
  it('hides the shift when the session ends and opens another one only on request', async () => {
    const { service, user } = await openConsole(example.atTheLimit)
    service.shift = undefined
    await user.click(screen.getByRole('button', { name: 'Actualizar' }))
    await screen.findByText('La sesión terminó. Abre el turno en este navegador para recuperar tu trabajo hasta 12 horas después de la última actividad.')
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
    const home = await screen.findByRole('link', { name: 'Urgencia Boxes' })
    expect(home.getAttribute('aria-current')).toBe('page')
    expect(screen.getByLabelText('Objetivos por categoría')).toBeTruthy()
    expect(within(screen.getByRole('region', { name: /^Cola de espera/ })).getByText('PAC-103')).toBeTruthy()
    await user.click(screen.getByRole('button', { name: 'Cola' }))
    expect(within(await screen.findByRole('group', { name: 'Plano de la urgencia' })).getByRole('button', { name: /^PAC-103, / })).toBeTruthy()
    expect(service.requests('createSession')).toHaveLength(0)
  })
})
