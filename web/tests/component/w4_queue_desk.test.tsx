import { act, screen, waitFor, within } from '@testing-library/react'
import { describe, expect, it } from 'vitest'
import { changeElsewhere, column, explanationOf, goTo, kindOfShift, openConsole } from '../support/console'
import { answer, documentedShift, LostAnswer } from '../support/service'
import { example, shift, waiting } from '../support/shift'

const call = (name: string) => within(screen.getByRole('region', { name }))

describe('W4 · the queue says who goes first', () => {
  it('names the visit that the service announced, with its data, and asks for its box only once', async () => {
    const { service, user } = await openConsole(documentedShift())
    const first = call('Llamar ahora PAC-103')
    expect(first.getByText('Lleva 45 min en espera: 35 min más que su objetivo de 10 min.')).toBeTruthy()
    service.on('startDispatch', () => answer(202, { operationId: 'op-9' }))
    const release = service.hold('startDispatch')
    const ask = first.getByRole('button', { name: 'Solicitar box para PAC-103' })
    await user.tripleClick(ask)
    const { runId, revision } = documentedShift().queue
    expect(service.requests('startDispatch').map(({ body }) => body)).toEqual([{ expectedRunId: runId, expectedRevision: revision }])
    release()
    expect(await first.findByText('La solicitud op-9 salió para PAC-103. Su respuesta aparece en Boxes.')).toBeTruthy()
  })

  it('follows the service and not the first row', async () => {
    const { queue, ...others } = example.atElevenOhFive
    await openConsole({ ...others, queue: { ...queue, nextEligibleVisitId: 'visit-104' } })
    expect(call('Llamar ahora PAC-104').getByText('Subió de C4 a C3. Lleva 4 h 5 min en espera: 2 h 5 min más que su objetivo de 2 h.')).toBeTruthy()
  })

  it('says that nobody can be called when no visit is eligible', async () => {
    const { queue, ...others } = example.atElevenOhFive
    await openConsole({ ...others, queue: { ...queue, nextEligibleVisitId: null } })
    const nobody = call('Nadie por llamar ahora')
    expect(nobody.getByText('Ninguna visita es elegible para pedir un box ahora.')).toBeTruthy()
    expect(nobody.queryByRole('button')).toBeNull()
  })

  it('gives the pause as the reason to call nobody', async () => {
    const { queue, ...others } = example.atElevenOhFive
    await openConsole({ ...others, queue: { ...queue, paused: true, nextEligibleVisitId: null } })
    expect(call('Nadie por llamar ahora').getByText('Los despachos están en pausa. Reanúdalos en Recuperación antes de pedir otro box.')).toBeTruthy()
  })

  it('stops the request, and says why, when another page opened a shift', async () => {
    const { service, user } = await openConsole(documentedShift())
    await changeElsewhere(user, service, shift(0, { runId: 'run-2' }))
    const ask = screen.getByRole('button', { name: 'Solicitar box para PAC-103' })
    expect(ask.getAttribute('aria-disabled')).toBe('true')
    expect(explanationOf(ask)).toBe('El turno activo es otro. Decide si quieres verlo antes de seguir.')
    await user.click(ask)
    expect(service.requests('startDispatch')).toHaveLength(0)
  })

  it('keeps the keyboard in the queue when nobody is left to call', async () => {
    const { queue, ...others } = example.atElevenOhFive
    const { service } = await openConsole({ ...others, queue })
    screen.getByRole('button', { name: 'Solicitar box para PAC-103' }).focus()
    const next = { revision: queue.revision + 1 }
    service.shift = {
      queue: { ...queue, ...next, nextEligibleVisitId: null },
      alerts: { ...others.alerts, ...next },
      history: { ...others.history, ...next },
    }
    act(() => { document.dispatchEvent(new Event('visibilitychange')) })
    expect(await screen.findByRole('region', { name: 'Nadie por llamar ahora' })).toBeTruthy()
    expect(document.activeElement).toBe(screen.getByRole('heading', { name: 'Cola' }))
  })

  it('keeps a request without an answer when the queue is left without visits', async () => {
    const { service, user } = await openConsole(documentedShift())
    service.on('startDispatch', () => { throw new LostAnswer() })
    await user.click(screen.getByRole('button', { name: 'Solicitar box para PAC-103' }))
    const { runId, revision } = documentedShift().queue
    service.shift = shift(revision + 1, { runId })
    await user.click(await screen.findByRole('button', { name: 'Consultar antes de reenviar' }))
    await screen.findByText('La cola está vacía.')
    await goTo(user, 'Otro turno')
    expect(screen.getByRole('button', { name: 'Iniciar otro turno' }).getAttribute('aria-disabled')).toBe('true')
    await goTo(user, 'Cola')
    await user.click(screen.getByRole('button', { name: 'Dar por terminada' }))
    expect(screen.queryByRole('region', { name: 'Nadie por llamar ahora' })).toBeNull()
    await goTo(user, 'Otro turno')
    expect(screen.getByRole('button', { name: 'Iniciar otro turno' }).getAttribute('aria-disabled')).not.toBe('true')
  })

  it('says that a C1 needs immediate care', async () => {
    const items = [waiting('PAC-1', 1, '10:00:00', 0, 0)]
    const { queue, ...others } = shift(1, { items })
    await openConsole({ ...others, queue: { ...queue, nextEligibleVisitId: items[0]?.visitId ?? null } })
    expect(call('Llamar ahora PAC-1').getByText('Lleva 0 min en espera. Necesita atención inmediata.')).toBeTruthy()
  })
})

describe('W4 · the queue is found and walked with the keyboard', () => {
  it('goes to the search from any view and keeps the position of what it finds', async () => {
    const { user } = await openConsole(documentedShift())
    await goTo(user, 'Solicitudes')
    await user.keyboard('{Control>}k{/Control}')
    const search = screen.getByRole('searchbox', { name: 'Buscar en la cola' })
    expect(document.activeElement).toBe(search)
    await user.keyboard('pac-102')
    expect([column('Cola de espera', 'N.º'), column('Cola de espera', 'Paciente')]).toEqual([['4'], ['PAC-102']])
    await user.keyboard('9')
    expect(screen.getByText('Ninguna visita coincide con lo que buscas.')).toBeTruthy()
  })

  it('goes to the queue when there is nothing to search', async () => {
    const { user } = await openConsole(shift(0))
    await goTo(user, 'Solicitudes')
    await user.keyboard('{Control>}k{/Control}')
    expect(document.activeElement).toBe(screen.getByRole('heading', { name: 'Cola' }))
  })

  it('moves between the visits with the arrows and stops at both ends', async () => {
    const { user } = await openConsole(documentedShift())
    const focusedText = () => document.activeElement?.textContent
    screen.getByRole('button', { name: 'PAC-103' }).focus()
    await user.keyboard('{ArrowUp}')
    expect(focusedText()).toBe('PAC-103')
    await user.keyboard('{ArrowDown}{ArrowDown}{ArrowDown}{ArrowDown}')
    expect(focusedText()).toBe('PAC-102')
    await user.keyboard('{ArrowUp}')
    expect(focusedText()).toBe('PAC-101')
  })
})

describe('W4 · the detail of a visit that a filter hides', () => {
  it.each(['the button', 'Escape'])('%s closes it and takes the keyboard to the queue', async (way) => {
    const { user } = await openConsole(documentedShift())
    await user.click(screen.getByRole('button', { name: 'PAC-102' }))
    await user.click(screen.getByRole('button', { name: /^Atrasadas/ }))
    expect(screen.queryByRole('button', { name: 'PAC-102' })).toBeNull()
    const button = screen.getByRole('button', { name: 'Cerrar el detalle' })
    button.focus()
    await (way === 'Escape' ? user.keyboard('{Escape}') : user.click(button))
    expect(document.activeElement).toBe(screen.getByRole('heading', { name: 'Cola' }))
  })
})

describe('W4 · a shift without visits says what can be done', () => {
  it('opens the form of events and the one of files', async () => {
    const { user } = await openConsole(shift(0))
    await user.click(screen.getByRole('button', { name: 'Registrar una llegada' }))
    expect(document.activeElement).toBe(screen.getByRole('heading', { name: 'Registrar un evento' }))
    await goTo(user, 'Cola')
    await user.click(screen.getByRole('button', { name: 'Importar un archivo' }))
    expect(document.activeElement).toBe(screen.getByRole('heading', { name: 'Importar archivo' }))
    expect(screen.getByRole('button', { name: 'Importar archivo' }).getAttribute('aria-current')).toBe('page')
  })

  it('proposes the example and starts it only when the person confirms', async () => {
    const { service, user } = await openConsole(shift(0))
    service.on('startScenario', () => {
      service.shift = example.atElevenOhFive
      return answer(201, { runId: example.atElevenOhFive.queue.runId, revision: 1 })
    })
    await user.click(screen.getByRole('button', { name: 'Ver un ejemplo' }))
    const proposed = screen.getByRole('radio', { name: 'Ejemplo aislado de las 11:05' })
    expect([document.activeElement, (proposed as HTMLInputElement).checked]).toEqual([proposed, true])
    expect(service.requests('startScenario')).toHaveLength(0)
    await user.click(screen.getByRole('button', { name: 'Iniciar este turno' }))
    await waitFor(() => expect(column('Cola de espera', 'Paciente')).toEqual(['PAC-103', 'PAC-104', 'PAC-101', 'PAC-102']))
    expect(service.requests('startScenario')[0]?.body).toEqual({ scenario: 'queue' })
    expect(kindOfShift()).toBe('Ejemplo aislado de las 11:05')
    await waitFor(() => expect(document.activeElement).toBe(screen.getByRole('heading', { name: 'Cola' })))
  })
})
