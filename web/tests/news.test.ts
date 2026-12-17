import { describe, expect, it } from 'vitest'
import { newsBetween, summary } from '../src/lib/news'
import { at, escalatedTo, example, shift, waiting } from './support/shift'

const patients = ['PAC-1', 'PAC-2', 'PAC-3', 'PAC-4']

describe('what the page announces between two readings', () => {
  it('names the head, each raise and each alert once', () => {
    expect(newsBetween(example.atTheLimit, example.oneSecondLater)).toEqual([
      'PAC-104 sube a C3.', 'Alerta: Exceso del objetivo · PAC-101 · 16-12-2026 11:00:01.',
    ])
    expect(newsBetween(example.oneSecondLater, example.atElevenOhFive)).toEqual([])
  })

  it('counts the changes instead of listing them after a long advance', () => {
    const before = shift(1, { items: patients.map((patient) => waiting(patient, 4, '07:00:00', 14400, 7200)) })
    const after = shift(2, {
      items: patients.map((patient) => waiting(patient, 4, '07:00:00', 14401, 7201, escalatedTo(3, '11:00:01', 'escalada'))),
      alerts: patients.map((patientId) => ({ type: 'overdue', patientId, at: at('11:00:01') })),
    })
    expect(newsBetween(before, after)).toEqual(['4 visitas subieron de categoría.', '4 alertas nuevas.'])
  })

  it('says nothing about a queue that becomes empty', () => {
    expect(newsBetween(example.atTheLimit, shift(12, { alerts: example.atTheLimit.alerts.items }))).toEqual([])
  })

  it('summarizes a shift when it opens', () => {
    expect(summary(shift(0))).toBe('Turno cargado: 0 visitas en espera y 0 alertas.')
    expect(summary(shift(1, { items: [waiting('PAC-1', 1, '10:00:00', 0, 0)], alerts: [{ type: 'saturation', at: at('10:00:00') }] })))
      .toBe('Turno cargado: 1 visita en espera y 1 alerta.')
  })
})
