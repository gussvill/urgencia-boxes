import { act, fireEvent, render, screen, waitFor } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { describe, expect, it, vi } from 'vitest'
import { App } from '../../src/App'
import { announced, chooseFile, column, fill, goTo, importChosen, jsonl, lastResult, openConsole, openTool, startShift } from '../support/console'
import { answer, csrfMark, LostAnswer, refusal, Service } from '../support/service'
import { example, shift } from '../support/shift'

const renewed = 'La autorización de esta página venció. La acción no se aplicó: confírmala de nuevo y se enviará con una autorización nueva.'
const noMoreShifts = 'Se alcanzó el límite de turnos de la sesión. La acción no se aplicó.'

describe('W8 · slow answers and lost connection', () => {
  it('keeps the data, the draft and the focus while the service is away, and says since which revision', async () => {
    const { service, user } = await openConsole(example.atTheLimit)
    await openTool(user, 'Registrar')
    await fill(user, 'Paciente', 'PAC-9')
    const field = screen.getByRole('textbox', { name: 'Paciente' })
    service.on('readQueue', () => { throw new LostAnswer() })
    act(() => { document.dispatchEvent(new Event('visibilitychange')) })
    await screen.findByText('Sin conexión con el servicio. Los datos son de la revisión 9.')
    expect(document.activeElement).toBe(field)
    await user.keyboard('01')
    expect((field as HTMLInputElement).value).toBe('PAC-901')
    expect(announced().filter((text) => text?.startsWith('Sin conexión'))).toHaveLength(1)

    service.on('readQueue', () => answer(200, example.oneSecondLater.queue))
    act(() => { document.dispatchEvent(new Event('visibilitychange')) })
    await waitFor(() => expect(announced()).toContain('Conexión restablecida.'))
    expect(document.activeElement).toBe(field)
    await goTo(user, 'Cola')
    expect(column('Cola de espera', 'Espera')[0]).toBe('40 min 1 s')
  })

  it('reads every two seconds while the page is visible and waits longer after each failure', async () => {
    vi.useFakeTimers()
    const service = new Service(example.atTheLimit)
    render(<App />)
    const pass = (milliseconds: number) => act(async () => {
      await vi.advanceTimersByTimeAsync(milliseconds)
      // The answers that those timers asked for arrive without more time passing.
      for (let turn = 0; turn < 10; turn += 1) await vi.advanceTimersByTimeAsync(0)
    })
    await pass(0)
    const reads = () => service.requests('readQueue').length
    expect(reads()).toBe(1)
    await pass(2000)
    expect(reads()).toBe(2)
    // The details are read once per revision.
    expect(service.requests('readAlerts')).toHaveLength(1)

    service.on('readQueue', () => refusal(503, 'storage_unavailable'))
    await pass(2000)
    expect(reads()).toBe(3)
    await pass(3999)
    expect(reads()).toBe(3)
    await pass(1)
    expect(reads()).toBe(4)
    await pass(8000)
    expect(reads()).toBe(5)

    const visibility = vi.spyOn(document, 'visibilityState', 'get').mockReturnValue('hidden')
    await pass(120_000)
    expect(reads()).toBe(5)
    visibility.mockRestore()
  })

  it('does not call a refused reading a lost connection', async () => {
    const { service, user } = await openConsole(example.atTheLimit)
    service.on('readQueue', () => answer(429, { code: 'write_quota' }, { 'Retry-After': '20' }))
    await user.click(screen.getByRole('button', { name: 'Actualizar' }))
    expect(await screen.findByText('El servicio no entregó la última lectura (write_quota). Los datos son de la revisión 9.')).toBeTruthy()
  })

  it('shows that an action is waiting and ignores a second click', async () => {
    const { service, user } = await openConsole(example.atTheLimit)
    service.on('advanceClock', () => {
      service.shift = example.oneSecondLater
      return answer(200, { now: example.oneSecondLater.queue.simulatedAt, revision: 10 })
    })
    const release = service.hold('advanceClock')
    await openTool(user, 'Reloj')
    const button = screen.getByRole('button', { name: 'Avanzar 1 segundo' })
    await user.click(button)
    await screen.findByText('Enviando. El servicio todavía no confirma la acción.')
    await user.click(button)
    release()
    await screen.findByText('El reloj del turno marca 16-12-2026 11:00:01.')
    expect(service.requests('advanceClock')).toHaveLength(1)
    expect(document.activeElement).toBe(button)
  })

  it('announces once that a slow answer is still on its way, and nothing when the answer is quick', async () => {
    const slow = 'La acción sigue en camino. El servicio todavía no la confirma.'
    vi.useFakeTimers()
    const service = new Service(example.atTheLimit)
    service.on('advanceClock', () => answer(200, { now: example.atTheLimit.queue.simulatedAt, revision: 9 }))
    render(<App />)
    const pass = (milliseconds: number) => act(async () => {
      await vi.advanceTimersByTimeAsync(milliseconds)
      for (let turn = 0; turn < 10; turn += 1) await vi.advanceTimersByTimeAsync(0)
    })
    const advance = () => fireEvent.click(screen.getByRole('button', { name: 'Avanzar 1 segundo', hidden: true }))
    await pass(0)
    advance()
    await pass(5000)
    expect(announced()).not.toContain(slow)

    const release = service.hold('advanceClock')
    advance()
    await pass(1999)
    expect(announced()).not.toContain(slow)
    await pass(10_000)
    expect(announced().filter((text) => text === slow)).toHaveLength(1)
    release()
    await pass(0)
    expect(announced().filter((text) => text === slow)).toHaveLength(1)
  })

  it('checks the clock before repeating an advance whose answer was lost', async () => {
    const { service, user } = await openConsole(example.atTheLimit)
    service.on('advanceClock', () => {
      service.shift = example.oneSecondLater
      throw new LostAnswer()
    })
    await openTool(user, 'Reloj')
    await user.click(screen.getByRole('button', { name: 'Avanzar 1 segundo' }))
    await user.click(await screen.findByRole('button', { name: 'Consultar antes de reenviar' }))
    expect(await screen.findByText(/^El reloj marcaba 16-12-2026 11:00:00 y ahora marca 16-12-2026 11:00:01\./)).toBeTruthy()
    await user.click(screen.getByRole('button', { name: 'Dar por terminada' }))
    expect(screen.queryByRole('button', { name: 'Reenviar la misma acción' })).toBeNull()
    expect(service.requests('advanceClock')).toHaveLength(1)
  })

  it('renews the token of the page after a refusal and lets the person confirm again', async () => {
    const { service, user } = await openConsole(shift(0))
    service.csrfToken = csrfMark.renewed
    service.on('recordEvent', ({ csrfToken }) =>
      csrfToken === csrfMark.renewed ? answer(200, { outcome: 'accepted', reason: null }) : refusal(403, 'csrf_rejected'))
    await openTool(user, 'Registrar')
    await fill(user, 'Paciente', 'PAC-901')
    await user.click(screen.getByRole('button', { name: 'Confirmar llegada' }))
    await screen.findByText(renewed)
    await user.click(screen.getByRole('button', { name: 'Confirmar llegada' }))
    expect(await lastResult().findByText('Aceptado: llegada de PAC-901.')).toBeTruthy()
  })

  it.each([
    ['write_quota', '12', 'Se alcanzó el límite de acciones de la sesión. Vuelve a intentarlo en 12 s.'],
    ['run_quota', undefined, noMoreShifts],
  ])('explains the limit %s', async (code, seconds, expected) => {
    const { service, user } = await openConsole(shift(0))
    service.on('recordEvent', () => answer(429, { code }, seconds ? { 'Retry-After': seconds } : {}))
    await openTool(user, 'Registrar')
    await fill(user, 'Paciente', 'PAC-901')
    await user.click(screen.getByRole('button', { name: 'Confirmar llegada' }))
    expect(await screen.findByText(expected)).toBeTruthy()
  })

  it('explains the limit of shifts when another shift cannot start, and keeps the visible one', async () => {
    const { service, user } = await openConsole(example.atTheLimit)
    service.on('startScenario', () => answer(429, { code: 'run_quota' }))
    await startShift(user, 'Ejemplo de saturación')
    expect(await screen.findByText(noMoreShifts)).toBeTruthy()
    expect(screen.getByText('Código run_quota')).toBeTruthy()
    await goTo(user, 'Cola')
    expect(column('Cola de espera', 'Paciente')).toHaveLength(4)
    expect(service.requests('startScenario')).toHaveLength(1)
  })

  it('explains the limit of shifts when a file cannot open one, and keeps the visible shift', async () => {
    const { service, user } = await openConsole(example.atTheLimit)
    service.on('importEvents', () => answer(429, { code: 'run_quota' }))
    await goTo(user, 'Archivo')
    await chooseFile(user, jsonl({ event_id: 'ev-1', paciente_id: 'PAC-901', tipo: 'llegada', fecha_hora: '2026-12-16T10:00' }))
    await importChosen(user)
    expect(await screen.findByText(noMoreShifts)).toBeTruthy()
    expect(screen.getByText('No se aplicó ninguna línea. El turno visible sigue igual.')).toBeTruthy()
    expect(service.requests('importEvents')).toHaveLength(1)
    await goTo(user, 'Cola')
    expect(column('Cola de espera', 'Paciente')).toHaveLength(4)
  })

  it('opens the shift when the person confirms again after a refused token, with no need to reload', async () => {
    const service = new Service(undefined)
    const user = userEvent.setup()
    service.on('createSession', () => refusal(403, 'csrf_rejected'))
    render(<App />)
    await user.click(await screen.findByRole('button', { name: 'Abrir turno' }))
    expect(await screen.findByText(renewed)).toBeTruthy()
    expect(screen.queryByText(/recarga la página/)).toBeNull()

    service.on('createSession', () => {
      service.shift = shift(0, { runId: 'run-5' })
      return answer(201, { runId: 'run-5', revision: 0, csrfToken: service.csrfToken })
    })
    await user.click(screen.getByRole('button', { name: 'Abrir turno' }))
    expect(await screen.findByText('La cola está vacía.')).toBeTruthy()
    expect(service.requests('createSession')).toHaveLength(2)
  })

  it('offers to retry when the service does not answer at the start', async () => {
    const service = new Service(example.atTheLimit)
    service.on('getBootstrap', () => refusal(502, 'service_unavailable'))
    const user = userEvent.setup()
    render(<App />)
    await screen.findByText('El servicio no está disponible.')
    service.on('getBootstrap', () => answer(200, { csrfToken: 'csrf', runId: 'run-1', revision: 9 }))
    await user.click(screen.getByRole('button', { name: 'Reintentar' }))
    expect(await screen.findByRole('group', { name: 'Plano de la urgencia' })).toBeTruthy()
  })
})
