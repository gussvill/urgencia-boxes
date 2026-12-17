import { screen, waitFor } from '@testing-library/react'
import { describe, expect, it } from 'vitest'
import type { Alert } from '../../src/api/contract'
import { alerts, announced, column, fill, goTo, openConsole } from '../support/console'
import { answer } from '../support/service'
import { at, escalatedTo, shift, waiting } from '../support/shift'

const saturation = (time: string): Alert => ({ type: 'saturation', at: at(time) })
const visits = (count: number, seconds: number) =>
  Array.from({ length: count }, (_, index) => waiting(`PAC-20${index + 1}`, 3, '10:50:00', seconds, 0))

describe('SCN-007 · W4 · saturation alerts', () => {
  it('S1 · shows the alerts of 10:55 and 11:55, announces each one once and deduces none', async () => {
    // Five visits in category 3 and no alert in the answer: the console must not raise one by itself.
    const { service, user } = await openConsole(shift(1, { time: '10:55:00', items: visits(5, 300) }))
    await goTo(user, 'Reloj y alertas')
    expect(screen.getByText('El turno no tiene alertas.')).toBeTruthy()

    const [first, second] = [saturation('10:55:00'), saturation('11:55:00')]
    const cuts = [
      shift(2, { time: '10:55:01', items: visits(5, 301), alerts: [first] }),
      shift(3, { time: '11:54:59', items: visits(6, 3899), alerts: [first] }),
      shift(4, { time: '11:55:00', items: visits(5, 3900), alerts: [first, second] }),
    ]
    service.on('advanceClock', () => {
      service.shift = cuts.shift()
      return answer(200, { now: service.shift?.queue.simulatedAt, revision: service.shift?.queue.revision })
    })
    await user.click(screen.getByRole('button', { name: 'Avanzar 1 segundo' }))
    await waitFor(() => expect(alerts()).toEqual(['Saturación · 16-12-2026 10:55:00']))
    await fill(user, 'Segundos', '3598')
    await user.click(screen.getByRole('button', { name: 'Avanzar segundos' }))
    await screen.findByText('El reloj del turno marca 16-12-2026 11:54:59.')
    expect(alerts()).toEqual(['Saturación · 16-12-2026 10:55:00'])
    await user.click(screen.getByRole('button', { name: 'Avanzar 1 segundo' }))
    await waitFor(() => expect(alerts()).toEqual(['Saturación · 16-12-2026 10:55:00', 'Saturación · 16-12-2026 11:55:00']))

    expect(service.requests('advanceClock').map((request) => request.body)).toEqual([{ seconds: 1 }, { seconds: 3598 }, { seconds: 1 }])
    expect(announced().filter((text) => text?.startsWith('Alerta: Saturación'))).toEqual([
      'Alerta: Saturación · 16-12-2026 10:55:00.', 'Alerta: Saturación · 16-12-2026 11:55:00.',
    ])
  })

  it('S2 · shows together the raise that completes the fifth visit and its alert', async () => {
    const { service, user } = await openConsole(shift(1, { time: '11:00:00', items: [...visits(4, 600), waiting('PAC-104', 4, '07:00:00', 14400, 7200)] }))
    service.on('advanceClock', () => {
      const raise = escalatedTo(3, '11:00:01', 'escalada de C4 a C3: espera 241 min > 2 x 120 min')
      const items = [waiting('PAC-104', 4, '07:00:00', 14401, 7201, raise), ...visits(4, 601)]
      service.shift = shift(2, { time: '11:00:01', items, alerts: [saturation('11:00:01')] })
      return answer(200, { now: at('11:00:01'), revision: 2 })
    })
    await goTo(user, 'Reloj y alertas')
    await user.click(screen.getByRole('button', { name: 'Avanzar 1 segundo' }))
    await waitFor(() => expect(alerts()).toEqual(['Saturación · 16-12-2026 11:00:01']))
    await goTo(user, 'Cola')
    expect(column('Cola de espera', 'Prioridad')).toEqual(['C3 (original C4, escalada)', 'C3', 'C3', 'C3', 'C3'])
  })
})
