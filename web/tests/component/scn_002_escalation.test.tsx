import { screen, waitFor, within } from '@testing-library/react'
import { describe, expect, it } from 'vitest'
import { alerts, announced, column, explanationOf, facts, fill, goTo, openConsole, openTool, rows } from '../support/console'
import { answer } from '../support/service'
import { at, example } from '../support/shift'

describe('SCN-002 · W4 · a long wait raises the category once', () => {
  it('moves the clock to 11:00:00, 11:00:01 and 11:05:00 and shows what the service answers at each instant', async () => {
    const { queue, ...others } = example.atTheLimit
    const { service, user } = await openConsole({ ...others, queue: { ...queue, revision: 8, simulatedAt: at('10:20:00') } })
    const cuts = [example.atTheLimit, example.oneSecondLater, example.atElevenOhFive]
    service.on('advanceClock', () => {
      service.shift = cuts.shift()
      return answer(200, { now: service.shift?.queue.simulatedAt, revision: service.shift?.queue.revision })
    })

    await openTool(user, 'Reloj')
    await fill(user, 'Avanzar hasta', '2026-12-16 11:00:00')
    await user.click(screen.getByRole('button', { name: 'Avanzar hasta esa hora' }))
    await screen.findByText('El reloj del turno marca 16-12-2026 11:00:00.')
    await goTo(user, 'Cola')
    await waitFor(() => expect(column('Cola de espera', 'Paciente')).toEqual(['PAC-103', 'PAC-101', 'PAC-104', 'PAC-102']))
    expect(column('Cola de espera', 'Prioridad')).toEqual(['C2', 'C3', 'C4', 'C4'])

    await openTool(user, 'Reloj')
    expect(alerts()).toHaveLength(2)
    await user.click(screen.getByRole('button', { name: 'Avanzar 1 segundo' }))
    await waitFor(() => expect(alerts()).toHaveLength(3))
    expect(alerts()[2]).toBe('Exceso del objetivo · PAC-101 · 11:00:01')
    await goTo(user, 'Cola')
    expect(column('Cola de espera', 'Paciente')).toEqual(['PAC-103', 'PAC-104', 'PAC-101', 'PAC-102'])
    expect(column('Cola de espera', 'Prioridad')).toEqual(['C2', 'C3 desde C4', 'C3', 'C4'])
    expect(column('Cola de espera', 'Espera')[1]).toBe('4 h 1 s')

    await openTool(user, 'Reloj')
    await fill(user, 'Avanzar hasta', '2026-12-16 11:05:00')
    await user.click(screen.getByRole('button', { name: 'Avanzar hasta esa hora' }))
    await screen.findByText('El reloj del turno marca 16-12-2026 11:05:00.')
    expect(alerts()).toHaveLength(3)

    expect(service.requests('advanceClock').map((request) => request.body)).toEqual([{ seconds: 2400 }, { seconds: 1 }, { seconds: 299 }])
    expect(announced().filter((text) => text === 'PAC-104 sube a C3.')).toHaveLength(1)
  })

  it.each([
    ['Segundos', 'Avanzar segundos', '0', 'Escribe un número entero de 1 a 86400.'],
    ['Segundos', 'Avanzar segundos', '1.5', 'Escribe un número entero de 1 a 86400.'],
    ['Avanzar hasta', 'Avanzar hasta esa hora', '11:05', 'Escribe una fecha y hora existentes, como 2026-12-16 11:00:01.'],
    ['Avanzar hasta', 'Avanzar hasta esa hora', '2026-12-16 11:00:00', 'Elige una hora posterior a la del turno.'],
    ['Avanzar hasta', 'Avanzar hasta esa hora', '2026-12-17 11:00:01', 'Cada avance admite 86400 segundos como máximo. Elige una hora más cercana.'],
  ])('explains in %s an advance that the contract does not admit: %s %s', async (field, button, value, expected) => {
    const { service, user } = await openConsole(example.atTheLimit)
    await openTool(user, 'Reloj')
    await fill(user, field, value)
    await user.click(screen.getByRole('button', { name: button }))
    const input = screen.getByRole('textbox', { name: field })
    expect(explanationOf(input)).toBe(expected)
    expect(input.getAttribute('aria-invalid')).toBe('true')
    expect(document.activeElement).toBe(input)
    expect(announced().at(-1)).toBe('El reloj no avanzó. Revisa el campo marcado.')
    expect(service.requests('advanceClock')).toHaveLength(0)
  })

  it('announces the error of an advance that was confirmed from its own field', async () => {
    const { user } = await openConsole(example.atTheLimit)
    await openTool(user, 'Reloj')
    await fill(user, 'Segundos', 'abc')
    await user.keyboard('{Enter}')
    expect(document.activeElement).toBe(screen.getByRole('textbox', { name: 'Segundos' }))
    expect(announced().filter((text) => text === 'El reloj no avanzó. Revisa el campo marcado.')).toHaveLength(1)
  })

  it('explains the raise with the literal reason, the detection and the category of the triage', async () => {
    const { user } = await openConsole(example.atElevenOhFive)
    await user.click(screen.getByRole('button', { name: 'PAC-104' }))
    const detail = screen.getByRole('region', { name: 'Detalle de PAC-104' })
    expect(within(detail).getByText('escalada de C4 a C3: espera 245 min > 2 x 120 min')).toBeTruthy()
    expect(facts(detail)).toMatchObject({
      Espera: '4 h 5 min',
      Objetivo: '2 h',
      Exceso: '+2 h 5 min',
      'Triage en C4': '07:00',
      'Venció su objetivo': '09:00',
      'Ascenso detectado': '11:00:01',
      Box: 'Sin box',
    })
  })

  it('shows no raise for a visit that the service did not raise', async () => {
    const { user } = await openConsole(example.atElevenOhFive)
    await user.click(screen.getByRole('button', { name: 'PAC-102' }))
    const told = facts(screen.getByRole('region', { name: 'Detalle de PAC-102' }))
    expect(told).toMatchObject({ Margen: 'quedan 1 h', 'Vence su objetivo': '12:05' })
    expect(told).not.toHaveProperty('Ascenso detectado')
    expect(rows('Cola de espera').filter((cells) => cells.join(' ').includes('desde'))).toHaveLength(1)
  })
})
