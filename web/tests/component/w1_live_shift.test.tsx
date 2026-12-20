import { render, screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { describe, expect, it } from 'vitest'
import { App } from '../../src/App'
import type { HistoryTransition, InCare } from '../../src/api/contract'
import { announced, column, explanationOf, facts, fill, goTo, lastResult, openConsole, openTool, pickCategory, seeQueueAs } from '../support/console'
import { answer, csrfMark, refusal, Service, type Shift } from '../support/service'
import { at, shift, transition, waiting } from '../support/shift'

interface SentEvent {
  event_id: string
  tipo: 'llegada' | 'triage' | 'inicio_atencion' | 'alta' | 'hospitalizacion'
}

describe('W1 · from an empty queue to the end of the care', () => {
  const inCare: InCare = {
    visitId: 'visit-1', patientId: 'PAC-901', originalCategory: 2, category: 2, triageAt: at('00:05:00'), startedAt: at('00:20:00'),
    targetSeconds: 600, waitSeconds: 900, excessSeconds: 300, box: 'BOX-01', conflict: false,
    escalated: false, escalatedAt: null, escalationReason: null,
  }

  it.each([
    ['alta', 'Alta'],
    ['hospitalizacion', 'Hospitalización'],
  ] as const)('completes arrival, triage, care and %s', async (closing, label) => {
    const service = new Service(undefined)
    const user = userEvent.setup()
    render(<App />)
    const open = await screen.findByRole('button', { name: 'Abrir turno' })
    // Reading the page opens nothing.
    expect(service.received.map((call) => call.operation)).toEqual(['getBootstrap'])
    service.on('createSession', () => {
      service.shift = shift(0)
      return answer(201, { runId: 'run-1', revision: 0, csrfToken: service.csrfToken })
    })
    await user.click(open)
    await screen.findByText('La cola está vacía.')
    expect(service.requests('createSession')[0]).toMatchObject({ body: {}, csrfToken: csrfMark.opening })

    const transitions: HistoryTransition[] = []
    const cuts: Partial<Record<SentEvent['tipo'], (revision: number) => Shift>> = {
      llegada: (revision) => shift(revision, { transitions, waitingTriage: [{ visitId: 'visit-1', patientId: 'PAC-901', arrivedAt: at('00:00:00') }] }),
      triage: (revision) => shift(revision, { transitions, time: '00:05:00', items: [waiting('PAC-901', 2, '00:05:00', 0, 0, { visitId: 'visit-1' })] }),
      inicio_atencion: (revision) => shift(revision, { transitions, time: '00:20:00', inCare: [inCare] }),
      [closing]: (revision: number) => shift(revision, { transitions, time: '00:40:00' }),
    }
    service.on('recordEvent', ({ body }) => {
      const event = body as SentEvent
      transitions.push(transition(transitions.length + 1, 'visit-1', event.tipo, '00:00:00', event.event_id))
      service.shift = cuts[event.tipo]?.(transitions.length)
      return answer(200, { outcome: 'accepted', reason: null })
    })

    await openTool(user, 'Registrar')
    await fill(user, 'Paciente', 'PAC-901')
    await user.click(screen.getByRole('button', { name: 'Confirmar llegada' }))
    expect(await lastResult().findByText('Sin visita → Esperando triage')).toBeTruthy()

    await goTo(user, 'Cola')
    await user.click(screen.getByRole('button', { name: 'Preparar triage de PAC-901, espera hace 0 min' }))
    expect(screen.getByRole<HTMLInputElement>('textbox', { name: 'Paciente' }).value).toBe('PAC-901')
    // The draft changes twice and the service only hears about the confirmed one.
    await pickCategory(user, 'C4')
    await fill(user, 'Fecha y hora del turno', '2026-12-16 00:05:00')
    await pickCategory(user, 'C2')
    expect(service.requests('recordEvent')).toHaveLength(1)
    await goTo(user, 'Cola')
    expect(screen.getByText('La cola está vacía.')).toBeTruthy()
    await openTool(user, 'Registrar')
    await user.click(screen.getByRole('button', { name: 'Confirmar triage' }))
    expect(await lastResult().findByText('Esperando triage → En cola')).toBeTruthy()
    expect(service.requests('recordEvent')[1]?.body).toMatchObject({ tipo: 'triage', categoria: 2, fecha_hora: at('00:05:00') })

    await goTo(user, 'Cola')
    await seeQueueAs(user, 'Lista')
    expect(column('Cola de espera', 'Prioridad')).toEqual(['C2'])
    await user.click(screen.getByRole('button', { name: 'PAC-901' }))
    await user.click(screen.getByRole('button', { name: 'Preparar inicio de atención' }))
    await fill(user, 'Box', 'BOX-01')
    await fill(user, 'Fecha y hora del turno', '2026-12-16 00:20:00')
    await user.click(screen.getByRole('button', { name: 'Confirmar inicio de atención' }))
    expect(await lastResult().findByText('En cola → En atención')).toBeTruthy()
    expect(facts(screen.getByRole('region', { name: 'Último resultado' }))).toMatchObject({ 'Espera final': '15 min', Exceso: '+5 min', Box: 'BOX-01' })

    await goTo(user, 'En uso')
    const [occupied] = within(screen.getByRole('list', { name: 'En atención' })).getAllByRole('listitem') as [HTMLElement]
    expect(within(occupied).getByText('BOX-01')).toBeTruthy()
    expect(within(occupied).getByText(/^PAC-901/).textContent).toBe('PAC-901 C2 ')
    expect(facts(occupied)).toEqual({ Inicio: '00:20', Esperó: '15 min', Exceso: '+5 min' })
    await user.click(screen.getByRole('button', { name: `Preparar ${label.toLowerCase()} de PAC-901` }))
    await fill(user, 'Fecha y hora del turno', '2026-12-16 00:40:00')
    await user.click(screen.getByRole('button', { name: `Confirmar ${label.toLowerCase()}` }))
    expect(await lastResult().findByText(`En atención → ${label}`)).toBeTruthy()
    await user.click(screen.getByRole('button', { name: 'Cerrar registrar un evento' }))
    expect(within(screen.getByRole('region', { name: 'Boxes' })).getByText('No hay atenciones en curso.')).toBeTruthy()
    const identifiers = service.requests('recordEvent').map((request) => (request.body as SentEvent).event_id)
    expect(new Set(identifiers).size).toBe(4)
  })

  it('explains every invalid field next to it, goes to the first one and sends nothing', async () => {
    const { service, user } = await openConsole(shift(0))
    await openTool(user, 'Registrar')
    await user.selectOptions(screen.getByRole('combobox', { name: 'Tipo de evento' }), 'Triage')
    await fill(user, 'Paciente', 'PAC 901')
    await fill(user, 'Fecha y hora del turno', '2026-02-30 10:00:00')
    await user.click(screen.getByRole('button', { name: 'Confirmar triage' }))
    const patient = screen.getByRole('textbox', { name: 'Paciente' })
    await waitFor(() => expect(patient.getAttribute('aria-invalid')).toBe('true'))
    expect(document.activeElement).toBe(patient)
    expect(announced().at(-1)).toBe('El evento no se envió. Revisa los campos marcados.')
    expect(explanationOf(patient)).toBe('Usa solo letras sin tilde, números, guion y guion bajo.')
    expect(explanationOf(screen.getByRole('group', { name: 'Categoría' }))).toBe('Elige la categoría del triage.')
    expect(explanationOf(screen.getByRole('textbox', { name: 'Fecha y hora del turno' }))).toBe('Escribe una fecha y hora existentes, como 2026-12-16 11:00:01.')
    expect(service.requests('recordEvent')).toHaveLength(0)

    await user.selectOptions(screen.getByRole('combobox', { name: 'Tipo de evento' }), 'Inicio de atención')
    await fill(user, 'Paciente', 'PAC-901')
    await user.click(screen.getByRole('button', { name: 'Confirmar inicio de atención' }))
    await waitFor(() => expect(explanationOf(screen.getByRole('textbox', { name: 'Box' }))).toBe('Escribe el box donde empieza la atención.'))
  })

  it('lets another event go when the box that is no longer on the screen was too long', async () => {
    const { service, user } = await openConsole(shift(0))
    service.on('recordEvent', () => answer(200, { outcome: 'accepted', reason: null }))
    await openTool(user, 'Registrar')
    await fill(user, 'Paciente', 'PAC-901')
    await user.selectOptions(screen.getByRole('combobox', { name: 'Tipo de evento' }), 'Inicio de atención')
    await user.click(screen.getByRole('textbox', { name: 'Box' }))
    await user.paste('B'.repeat(257))
    await user.click(screen.getByRole('button', { name: 'Confirmar inicio de atención' }))
    await waitFor(() => expect(explanationOf(screen.getByRole('textbox', { name: 'Box' }))).toBe('Usa 256 caracteres como máximo.'))
    await user.selectOptions(screen.getByRole('combobox', { name: 'Tipo de evento' }), 'Llegada')
    await user.click(screen.getByRole('button', { name: 'Confirmar llegada' }))
    expect(await lastResult().findByText('Aceptado: llegada de PAC-901.')).toBeTruthy()
    expect(service.requests('recordEvent')).toHaveLength(1)
  })

  it('keeps the draft when the service refuses its data and shows no internal detail', async () => {
    const { service, user } = await openConsole(shift(0))
    service.on('recordEvent', () => refusal(422, 'clock_advance_exceeded', { traceId: 'trace-77' }))
    await openTool(user, 'Registrar')
    await fill(user, 'Paciente', 'PAC-901')
    await fill(user, 'Fecha y hora del turno', '2026-12-19 10:00:00')
    await user.click(screen.getByRole('button', { name: 'Confirmar llegada' }))
    expect(await screen.findByText('El servicio rechazó los datos. El turno no cambió.')).toBeTruthy()
    expect(screen.getByText('Código clock_advance_exceeded · Referencia trace-77')).toBeTruthy()
    expect(screen.getByRole<HTMLInputElement>('textbox', { name: 'Paciente' }).value).toBe('PAC-901')
  })

  it('starts the next draft at the time that the shift reached, with another identifier', async () => {
    const { service, user } = await openConsole(shift(0))
    service.on('recordEvent', () => {
      service.shift = shift(1, { time: '10:30:00' })
      return answer(200, { outcome: 'accepted', reason: null })
    })
    await openTool(user, 'Registrar')
    const valueOf = (name: string) => screen.getByRole<HTMLInputElement>('textbox', { name }).value
    const identifier = valueOf('Identificador del evento')
    await fill(user, 'Paciente', 'PAC-901')
    await user.click(screen.getByRole('button', { name: 'Confirmar llegada' }))
    await lastResult().findByText('Aceptado: llegada de PAC-901.')
    await waitFor(() => expect(valueOf('Fecha y hora del turno')).toBe('2026-12-16 10:30:00'))
    expect(valueOf('Paciente')).toBe('')
    expect(valueOf('Identificador del evento')).not.toBe(identifier)
  })

  it('keeps the data of a refused event and gives it another identifier', async () => {
    const { service, user } = await openConsole(shift(0))
    service.on('recordEvent', () => answer(200, { outcome: 'rejected', reason: 'invalid_transition' }))
    await openTool(user, 'Registrar')
    const identifier = screen.getByRole<HTMLInputElement>('textbox', { name: 'Identificador del evento' })
    const used = identifier.value
    await fill(user, 'Paciente', 'PAC-901')
    await user.click(screen.getByRole('button', { name: 'Confirmar llegada' }))
    await waitFor(() => expect(identifier.value).not.toBe(used))
    expect(screen.getByRole<HTMLInputElement>('textbox', { name: 'Paciente' }).value).toBe('PAC-901')
  })

  it('asks before replacing a draft that has changes', async () => {
    const { user } = await openConsole(shift(1, { waitingTriage: [{ visitId: 'visit-1', patientId: 'PAC-901', arrivedAt: at('00:00:00') }] }))
    await openTool(user, 'Registrar')
    await fill(user, 'Paciente', 'PAC-777')
    await goTo(user, 'Cola')
    await user.click(screen.getByRole('button', { name: 'Preparar triage de PAC-901' }))
    const patient = screen.getByRole<HTMLInputElement>('textbox', { name: 'Paciente' })
    expect(patient.value).toBe('PAC-777')
    await user.click(screen.getByRole('button', { name: 'Conservar mi borrador' }))
    expect(patient.value).toBe('PAC-777')
    await goTo(user, 'Cola')
    await user.click(screen.getByRole('button', { name: 'Preparar triage de PAC-901' }))
    await user.click(screen.getByRole('button', { name: 'Reemplazar el borrador' }))
    expect(screen.getByRole<HTMLInputElement>('textbox', { name: 'Paciente' }).value).toBe('PAC-901')
  })
})
