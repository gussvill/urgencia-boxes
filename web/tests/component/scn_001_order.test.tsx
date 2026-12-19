import { act, screen, waitFor, within } from '@testing-library/react'
import { describe, expect, it } from 'vitest'
import { announced, column, openConsole, rows } from '../support/console'
import { documentedShift } from '../support/service'
import { example, shift, waiting } from '../support/shift'

describe('SCN-001 · W4 · the queue of the example at 11:05', () => {
  it('shows the four visits in the order of the service with exact waits and excesses', async () => {
    await openConsole(documentedShift())
    expect(column('Cola de espera', 'Paciente')).toEqual(['PAC-103', 'PAC-104', 'PAC-101', 'PAC-102'])
    expect(column('Cola de espera', 'Espera')).toEqual(['45 min', '245 min', '65 min', '60 min'])
    expect(column('Cola de espera', 'Exceso')).toEqual(['+35 min', '+125 min', '+5 min', 'Dentro del objetivo'])
    expect(column('Cola de espera', 'Objetivo')).toEqual(['10 min', '120 min', '60 min', '120 min'])
    expect(screen.getByText('Hora del turno').nextSibling?.textContent).toBe('16-12-2026 11:05:00')
  })

  it('never sorts by itself: the order of the answer wins over category and wait', async () => {
    const { queue, ...others } = example.atElevenOhFive
    await openConsole({ ...others, queue: { ...queue, items: [...queue.items].reverse() } })
    expect(column('Cola de espera', 'Paciente')).toEqual(['PAC-102', 'PAC-101', 'PAC-104', 'PAC-103'])
    expect(column('Cola de espera', 'N.º')).toEqual(['1', '2', '3', '4'])
  })

  it('marks the next eligible visit that the service names, even when it is not the first one', async () => {
    const { queue, ...others } = example.atElevenOhFive
    await openConsole({ ...others, queue: { ...queue, nextEligibleVisitId: 'visit-104' } })
    const marked = rows('Cola de espera').filter((cells) => cells.join(' ').includes('Siguiente elegible'))
    expect(marked.map((cells) => cells[1])).toEqual(['PAC-104'])
  })

  it('keeps the position of every visit when a filter hides the others', async () => {
    const { user } = await openConsole(example.atElevenOhFive)
    const filters = within(screen.getByRole('group', { name: 'Mostrar' }))
    expect(filters.getAllByRole('button').map((filter) => filter.textContent)).toEqual([
      'Todas 4', 'Con exceso 3', 'Dentro del objetivo 1', 'Escaladas 1',
    ])
    await user.click(filters.getByRole('button', { name: 'Con exceso 3' }))
    expect(filters.getByRole('button', { name: 'Con exceso 3' }).getAttribute('aria-pressed')).toBe('true')
    expect(column('Cola de espera', 'Paciente')).toEqual(['PAC-103', 'PAC-104', 'PAC-101'])
    await user.click(filters.getByRole('button', { name: 'Dentro del objetivo 1' }))
    expect(rows('Cola de espera').map((cells) => cells.slice(0, 2))).toEqual([['4', 'PAC-102']])
    expect(filters.getByRole('button', { name: 'Todas 4' })).toBeTruthy()
  })

  it('keeps the selected visit and the focus when the order changes', async () => {
    const { service, user } = await openConsole(example.atTheLimit)
    await user.click(screen.getByRole('button', { name: 'PAC-104' }))
    service.shift = example.oneSecondLater
    const row = screen.getByRole('button', { name: 'PAC-104' })
    row.focus()
    // The update arrives while the keyboard is on the row that moves.
    act(() => { document.dispatchEvent(new Event('visibilitychange')) })
    await waitFor(() => expect(column('Cola de espera', 'Paciente')).toEqual(['PAC-103', 'PAC-104', 'PAC-101', 'PAC-102']))
    expect(document.activeElement).toBe(row)
    expect(within(screen.getByRole('region', { name: 'Detalle de PAC-104' })).getByText('240 min 1 s')).toBeTruthy()
  })

  it('announces a new head of the queue once', async () => {
    const { service, user } = await openConsole(shift(1, { items: [waiting('PAC-101', 3, '10:00:00', 0, 0)] }))
    service.shift = example.atTheLimit
    await user.click(screen.getByRole('button', { name: 'Actualizar' }))
    await waitFor(() => expect(announced()).toContain('PAC-103 encabeza la cola.'))
    service.shift = example.oneSecondLater
    await user.click(screen.getByRole('button', { name: 'Actualizar' }))
    await waitFor(() => expect(column('Cola de espera', 'Espera')[0]).toBe('40 min 1 s'))
    expect(announced().filter((text) => text === 'PAC-103 encabeza la cola.')).toHaveLength(1)
  })
})
