import { act, screen, waitFor, within } from '@testing-library/react'
import { describe, expect, it, vi } from 'vitest'
import { pack, placeOf } from '../../src/components/Horizon'
import { announced, fill, goTo, openConsole, openTool } from '../support/console'
import { at, example, shift, waiting } from '../support/shift'
import { widthOf } from '../support/width'

const horizon = () => within(screen.getByRole('group', { name: 'Horizonte de la cola' }))
const heading = (name: string) => screen.getByRole('heading', { name })

const plan = () => within(screen.getByRole('group', { name: 'Plano de la urgencia' }))
const room = (name: string) => within(plan().getByRole('region', { name }))
const namesIn = (list: ReturnType<typeof room>) => list.queryAllByRole('button').map((person) => person.firstElementChild?.textContent)

describe('W4 · the plan of the floor', () => {
  const busy = shift(1, {
    time: '11:05:00',
    items: [
      ...example.atElevenOhFive.queue.items,
      waiting('PAC-105', 5, '11:04:30', 30, 0, { boxStatus: 'reserved', box: 'BOX-10', operationId: 'op-1', eligible: false }),
      waiting('VISITA', 5, '11:05:00', 0, 0, { targetSeconds: 0 }),
    ],
    waitingTriage: [{ visitId: 'visit-200', patientId: 'PAC-200', arrivedAt: at('10:00:00') }],
    inCare: [{
      visitId: 'visit-50', patientId: 'PAC-050', originalCategory: 2, category: 2, triageAt: at('10:00:00'), startedAt: at('10:05:00'),
      targetSeconds: 600, waitSeconds: 300, excessSeconds: 0, box: 'BOX-2', conflict: false, escalated: false, escalatedAt: null, escalationReason: null,
    }],
  })

  it('keeps triage and occupied boxes next to the ordered list', async () => {
    const { user } = await openConsole(busy, 'Lista')
    const care = within(screen.getByRole('region', { name: 'Atenciones por box' }))
    expect(care.getByText('PAC-050')).toBeTruthy()
    expect(care.getByText('BOX-2')).toBeTruthy()
    expect(screen.getByRole('list', { name: 'Esperando triage' })).toBeTruthy()
    await user.click(care.getByRole('button', { name: 'Ver boxes' }))
    expect(screen.getByRole('heading', { name: 'Boxes' })).toBeTruthy()
  })

  it('is what the queue shows first, with each person in the room of the category and in the order of the service', async () => {
    await openConsole(busy, 'Plano')
    expect(plan().getAllByRole('heading').map((title) => title.textContent)).toEqual([
      'Triage 1', 'C1 Inmediata nadie', 'C2 Muy urgente 1', 'C3 Urgente 2', 'C4 Menos urgente 1', 'C5 No urgente 2', 'Boxes en uso 2',
    ])
    expect(namesIn(room('C2 Muy urgente 1'))).toEqual(['PAC-103, C2, +35 min, sigue'])
    expect(namesIn(room('C3 Urgente 2'))).toEqual(['PAC-104, C3, +2 h 5 min', 'PAC-101, C3, +5 min'])
    expect(namesIn(room('C5 No urgente 2'))).toEqual(['PAC-105, C5, quedan 3 h 59 min 30 s, BOX-10 reservado, aún en espera', 'VISITA, C5, vence ahora'])
    const [late, left] = [room('C3 Urgente 2').getByRole('button', { name: 'PAC-104, C3, +2 h 5 min' }), room('C5 No urgente 2').getByRole('button', { name: /^PAC-105, / })]
    expect([late, left].map((person) => [person.querySelector('b')?.textContent, person.querySelector('small')?.textContent])).toEqual([['104', '+2 h 5'], ['105', '3 h 59']])
  })

  it('goes from each person to what can be done: the detail, the triage and the boxes', async () => {
    const { user } = await openConsole(busy, 'Plano')
    await user.click(room('Boxes en uso 2').getByRole('button', { name: /PAC-105/ }))
    expect(screen.getByRole('region', { name: 'Detalle de PAC-105' })).toBeTruthy()
    await user.click(room('C3 Urgente 2').getByRole('button', { name: /PAC-101/ }))
    await user.click(screen.getByRole('button', { name: 'Cerrar el detalle' }))
    expect(document.activeElement).toBe(room('C3 Urgente 2').getByRole('button', { name: /PAC-101/ }))

    await user.click(room('Triage 1').getByRole('button', { name: 'Preparar triage de PAC-200, espera hace 1 h 5 min' }))
    expect(screen.getByRole<HTMLInputElement>('textbox', { name: 'Paciente' }).value).toBe('PAC-200')
    await user.click(screen.getByRole('button', { name: 'Cerrar registrar un evento' }))
    await user.click(room('Boxes en uso 2').getByRole('button', { name: 'PAC-050, en atención en BOX-2' }))
    expect(document.activeElement).toBe(heading('Boxes'))
    expect(screen.getByRole('list', { name: 'En atención' })).toBeTruthy()
  })

  it('leaves in their chair the people that a filter hides, but not as a control', async () => {
    const { user } = await openConsole(busy, 'Plano')
    await user.click(screen.getByRole('button', { name: 'Subieron 1' }))
    expect(namesIn(room('C3 Urgente 2'))).toHaveLength(1)
    expect(plan().getByText('101').closest('li[aria-hidden="true"]')).not.toBeNull()
    await user.type(screen.getByRole('searchbox', { name: 'Buscar en la cola' }), 'nadie')
    expect(screen.getByText('Ninguna visita coincide con lo que buscas.')).toBeTruthy()
    expect(plan().getByText('104').closest('li[aria-hidden="true"]')).not.toBeNull()
  })

  it('says next to it in which order the service calls, and opens a visit from there', async () => {
    const { user } = await openConsole(busy, 'Plano')
    const order = within(screen.getByRole('complementary', { name: 'En orden de llamado' }))
    expect(order.getAllByRole('button').map((line) => line.textContent?.replace(/\s+/g, ' '))).toEqual([
      '1 C2 PAC-103 Sigue +35 min', '2 C3 PAC-104 +2 h 5 min', '3 C3 PAC-101 +5 min', '4 C4 PAC-102 quedan 1 h',
      '5 C5 PAC-105 quedan 3 h 59 min 30 s', '6 C5 VISITA vence ahora',
    ])
    await user.click(order.getByRole('button', { name: /PAC-102/ }))
    expect(screen.getByRole('region', { name: 'Detalle de PAC-102' })).toBeTruthy()
  })

  it('puts the most urgent room first on a narrow screen, without the list', async () => {
    vi.stubGlobal('matchMedia', widthOf('narrow'))
    await openConsole(busy, 'Plano')
    expect(plan().getAllByRole('heading').at(0)?.textContent).toBe('C1 Inmediata nadie')
    expect(plan().getAllByRole('heading').at(-2)?.textContent).toBe('Triage 1')
    expect(screen.queryByRole('complementary', { name: 'En orden de llamado' })).toBeNull()
  })

  it('draws a replay without the way to prepare a triage, also when nobody waits for a box', async () => {
    await openConsole(shift(1, { mode: 'replay', time: '10:00:00', waitingTriage: busy.queue.waitingTriage }), 'Plano')
    expect(screen.getByText('La cola está vacía.')).toBeTruthy()
    expect(room('Triage 1').getByText('200')).toBeTruthy()
    expect(plan().queryAllByRole('button')).toHaveLength(0)
  })
})

describe('A1 · the focus when another page moves the shift', () => {
  const changeTo = (service: Awaited<ReturnType<typeof openConsole>>['service'], next: typeof service.shift) => {
    service.shift = next
    act(() => { document.dispatchEvent(new Event('visibilitychange')) })
  }

  it.each(['Plano', 'Lista', 'Horizonte'] as const)('stays on a visit that goes up, in its new place of the %s', async (layout) => {
    const { service } = await openConsole(example.atTheLimit, layout)
    document.getElementById('visit-visit-104')?.focus()
    changeTo(service, example.atElevenOhFive)
    await waitFor(() => expect(screen.getByText('Hora simulada del turno').nextElementSibling?.textContent).toBe('16-12-2026 11:05:00'))
    expect(document.activeElement?.id).toBe('visit-visit-104')
  })

  it.each([
    ['Cola', /^1 C2 PAC-1/, 'Cola'],
    ['En uso', 'Preparar inicio de atención de PAC-1', 'Boxes'],
    ['Alertas', 'Ver en la cola: PAC-1', 'Avisos'],
  ] as const)('goes to the place when a control of %s leaves with its visit', async (part, control, place) => {
    const reserved = waiting('PAC-1', 2, '10:00:00', 60, 0, { boxStatus: 'reserved', box: 'BOX-07', operationId: 'op-1', eligible: false })
    const other = waiting('PAC-2', 3, '10:00:00', 60, 0)
    const alerts = [{ type: 'overdue' as const, patientId: 'PAC-1', at: at('10:30:01') }]
    const { service, user } = await openConsole(shift(1, { items: [reserved, other], alerts }), 'Plano')
    await goTo(user, part)
    screen.getByRole('button', { name: control }).focus()
    changeTo(service, shift(2, { items: [other], alerts }))
    await waitFor(() => expect(document.activeElement).toBe(heading(place)))
  })
})

describe('W4 · the horizon of the queue', () => {
  it('puts each distance on its side of the target, nearer to it the less it is', () => {
    const places = [-14400, -3600, -60, 0, 60, 3600, 14400].map(placeOf)
    expect(places).toEqual(places.toSorted((one, other) => one - other))
    expect(new Set(places).size).toBe(7)
    expect([placeOf(-86400), placeOf(86400)]).toEqual([placeOf(-14400), placeOf(18000)])
  })

  it('gives another row to a visit that would touch the previous one, and no visit touches another in its row', () => {
    const visits = [600, 660, 720, 3000].map((wait, index) => ({ visit: waiting(`PAC-${index}`, 3, '10:00:00', wait, 0), position: index + 1 }))
    const { spots, rows } = pack(visits, 1000)
    expect(rows).toBe(3)
    expect(spots.map(({ position, row }) => [position, row])).toEqual([[1, 0], [2, 1], [3, 2], [4, 0]])
    expect(pack([], 1000).rows).toBe(1)
  })

  it('draws the same visits with the place of the service, their category and their margin', async () => {
    const { user } = await openConsole(example.atElevenOhFive)
    await user.click(screen.getByRole('button', { name: 'Horizonte' }))
    expect(screen.getByText('3 visitas pasaron su objetivo')).toBeTruthy()
    const lane = within(horizon().getByRole('region', { name: 'C3 Urgente' }))
    expect(lane.getByText('2 en espera')).toBeTruthy()
    expect(lane.getAllByRole('button').map((visit) => visit.textContent)).toEqual(['3 PAC-101, +5 min', '2 PAC-104, +2 h 5 min'])
    expect(within(horizon().getByRole('region', { name: 'C5 No urgente' })).getByText('Nadie en espera')).toBeTruthy()

    await user.click(lane.getByRole('button', { name: /PAC-104/ }))
    expect(screen.getByRole('region', { name: 'Detalle de PAC-104' })).toBeTruthy()
    await user.click(screen.getByRole('button', { name: 'Cerrar el detalle' }))
    expect(document.activeElement).toBe(lane.getByRole('button', { name: /PAC-104/ }))
    await user.click(screen.getByRole('button', { name: 'A tiempo 1' }))
    expect(horizon().getAllByRole('button')).toHaveLength(1)
  })

  it('becomes three spans of time on a narrow screen', async () => {
    vi.stubGlobal('matchMedia', widthOf('narrow'))
    const items = [
      waiting('PAC-1', 2, '10:00:00', 1200, 600),
      waiting('PAC-2', 3, '10:00:00', 3000, 0),
      waiting('PAC-3', 4, '10:00:00', 60, 0),
    ]
    const { user } = await openConsole(shift(1, { items }))
    await user.click(screen.getByRole('button', { name: 'Horizonte' }))
    const told = (name: string) => within(screen.getByRole('region', { name })).getAllByRole('button').map((visit) => visit.textContent?.replace(/\s+/g, ' ').trim())
    expect(told('Pasaron su objetivo')).toEqual([expect.stringMatching(/^1 C2 PAC-1 .*\+10 min$/)])
    expect(told('Vencen en 15 minutos')).toEqual(['2 C3 PAC-2 quedan 10 min'])
    expect(told('Dentro de su objetivo')).toEqual(['3 C4 PAC-3 quedan 1 h 59 min'])
  })
})

describe('W4 · who passes the target next', () => {
  it('lists the visits of the next hour from the first one to pass, and opens one', async () => {
    const items = Array.from({ length: 8 }, (_, index) => waiting(`PAC-${index + 1}`, 3, '10:00:00', 600 + index * 60, 0))
    const { user } = await openConsole(shift(1, { time: '10:30:00', items }))
    const soon = within(screen.getByRole('complementary', { name: 'Vencen en la próxima hora' }))
    expect(soon.getAllByRole('button').map((line) => line.textContent)).toHaveLength(6)
    expect(soon.getAllByRole('button')[0]?.textContent).toBe('11:13 PAC-8 C3 en 43 min')
    expect(soon.getByText('Y 2 más.')).toBeTruthy()
    await user.click(soon.getByRole('button', { name: /PAC-8/ }))
    expect(screen.getByRole('region', { name: 'Detalle de PAC-8' })).toBeTruthy()
  })

  it('says that nobody is about to pass it', async () => {
    await openConsole(shift(1, { items: [waiting('PAC-1', 2, '10:00:00', 1200, 600)] }))
    expect(screen.getByText('Nadie más pasa su objetivo en la próxima hora.')).toBeTruthy()
  })
})

describe('W4 · the search of the side', () => {
  it('goes to the first visit that it finds', async () => {
    const { user } = await openConsole(example.atElevenOhFive)
    await user.type(screen.getByRole('searchbox', { name: 'Buscar en la cola' }), '102{Enter}')
    expect(document.activeElement).toBe(screen.getByRole('button', { name: 'PAC-102' }))
  })

  it('leaves the tool that covers the queue of a narrow screen', async () => {
    vi.stubGlobal('matchMedia', widthOf('narrow'))
    const { user } = await openConsole(example.atElevenOhFive)
    await openTool(user, 'Reloj')
    expect(screen.queryByRole('heading', { name: 'Cola' })).toBeNull()
    await user.keyboard('{Control>}k{/Control}')
    expect(heading('Cola').closest('[inert]')).toBeNull()
    expect(document.activeElement).toBe(screen.getByRole('searchbox', { name: 'Buscar en la cola' }))
  })
})

describe('A1 and A2 · the tools in the main workspace', () => {
  it.each(['Escape', 'the button', 'reselecting and then closing'])('returns the focus to the control after %s', async (way) => {
    const { user } = await openConsole(example.atElevenOhFive)
    const opener = screen.getByRole('button', { name: 'Registrar' })
    await user.click(opener)
    expect([document.activeElement, opener.getAttribute('aria-expanded')]).toEqual([heading('Registrar un evento'), 'true'])
    if (way === 'Escape') await user.keyboard('{Escape}')
    else {
      if (way === 'reselecting and then closing') {
        await user.click(opener)
        expect(document.activeElement).toBe(heading('Registrar un evento'))
      }
      await user.click(screen.getByRole('button', { name: 'Cerrar registrar un evento' }))
    }
    expect([document.activeElement, opener.getAttribute('aria-expanded')]).toEqual([opener, 'false'])
  })

  it('goes to the control of the tool when the one that opened it left meanwhile', async () => {
    const { service, user } = await openConsole(shift(1), 'Plano')
    await user.click(screen.getByRole('button', { name: 'Registrar una llegada' }))
    await user.click(screen.getByRole('textbox', { name: 'Paciente' }))
    service.shift = shift(2, { items: [waiting('PAC-1', 3, '10:00:00', 60, 0)] })
    act(() => { document.dispatchEvent(new Event('visibilitychange')) })
    await waitFor(() => expect(screen.queryByRole('button', { name: 'Registrar una llegada' })).toBeNull())
    await user.keyboard('{Escape}')
    expect(document.activeElement).toBe(screen.getByRole('button', { name: 'Registrar' }))
  })

  it('keeps the draft when the tool closes and when another one opens', async () => {
    const { user } = await openConsole(example.atElevenOhFive)
    await openTool(user, 'Registrar')
    await fill(user, 'Paciente', 'PAC-901')
    await openTool(user, 'Reloj')
    expect(screen.queryByRole('textbox', { name: 'Paciente' })).toBeNull()
    await openTool(user, 'Registrar')
    expect(screen.getByRole<HTMLInputElement>('textbox', { name: 'Paciente' }).value).toBe('PAC-901')
  })

  it('remembers the part of a place', async () => {
    const { user } = await openConsole(example.atElevenOhFive)
    await goTo(user, 'Recuperación')
    await goTo(user, 'Cola')
    await user.click(screen.getByRole('button', { name: 'Boxes' }))
    expect(screen.getByRole('button', { name: 'Recuperación' }).getAttribute('aria-pressed')).toBe('true')
  })
})

describe('W4 · the alerts of the shift', () => {
  it('shows the most recent one first and goes to its visit while it waits', async () => {
    const alerts = [
      { type: 'overdue' as const, patientId: 'PAC-103', at: at('10:30:01') },
      { type: 'overdue' as const, patientId: 'PAC-999', at: at('10:40:01') },
    ]
    const { user } = await openConsole(shift(1, { items: example.atElevenOhFive.queue.items, alerts }))
    await goTo(user, 'Alertas')
    const listed = within(screen.getByRole('list', { name: 'Alertas del turno' })).getAllByRole('listitem')
    expect(listed.map((alert) => within(alert).getByText(/^PAC-/).textContent)).toEqual(['PAC-999', 'PAC-103'])
    expect(within(listed[0] as HTMLElement).queryByRole('button')).toBeNull()
    await user.click(screen.getByRole('button', { name: 'Ver en la cola: PAC-103' }))
    expect(document.activeElement).toBe(heading('Cola'))
    expect(screen.getByRole('region', { name: 'Detalle de PAC-103' })).toBeTruthy()
  })
})

describe('W5 · the boxes in use', () => {
  it('prepares the start of care of a reserved box with the box that the service gave', async () => {
    const reserved = { boxStatus: 'reserved' as const, box: 'BOX-07', operationId: 'op-1', eligible: false }
    const { service, user } = await openConsole(shift(1, { items: [waiting('PAC-1', 2, '10:00:00', 60, 0, reserved)] }))
    await goTo(user, 'En uso')
    const card = within(within(screen.getByRole('list', { name: 'Reservados' })).getByRole('listitem'))
    expect([card.getByText('BOX-07'), card.getByText('Reservado'), card.getByText('Aún en espera')]).toHaveLength(3)
    await user.click(card.getByRole('button', { name: 'Preparar inicio de atención de PAC-1' }))
    await waitFor(() => expect(screen.getByRole<HTMLInputElement>('textbox', { name: 'Box' }).value).toBe('BOX-07'))
    expect(screen.getByRole<HTMLInputElement>('textbox', { name: 'Paciente' }).value).toBe('PAC-1')
    expect(service.requests('recordEvent')).toHaveLength(0)
    expect(announced()).toHaveLength(1)
  })

  it('goes to the recovery from the pause that stops the next call', async () => {
    const { queue, ...others } = example.atElevenOhFive
    const { user } = await openConsole({ ...others, queue: { ...queue, paused: true, nextEligibleVisitId: null } })
    await user.click(screen.getByRole('button', { name: 'Ir a Recuperación' }))
    expect(document.activeElement).toBe(heading('Boxes'))
    expect(heading('Estado de la recuperación')).toBeTruthy()
  })
})
