import { describe, expect, it } from 'vitest'
import type { Dispatch } from '../src/api/contract'
import { operationsOf, rowOf, selectableModes, simulationModes } from '../src/lib/dispatch'
import { newsBetween } from '../src/lib/news'
import { boxShift, dispatchOf } from './support/boxes'
import { at, shift, waiting } from './support/shift'

const known = { operationId: 'op-1', patientId: 'PAC-103' }

describe('the operations that a shift mentions', () => {
  it('names each operation once, with the patient of the first line that has one', () => {
    expect(operationsOf(boxShift(4, 'uncertain'))).toEqual([{ operationId: 'op-1', patientId: 'PAC-103' }])
    expect(operationsOf(boxShift(2, 'free'))).toEqual([])
  })

  it('finds an operation that only the queue mentions, and one that only the pending list mentions', () => {
    const onlyVisit = shift(3, {
      items: [waiting('PAC-103', 2, '01:00:00', 300, 0, { operationId: 'op-5', boxStatus: 'reserved', box: 'BOX-02', eligible: false })],
    })
    expect(operationsOf(onlyVisit)).toEqual([{ operationId: 'op-5', patientId: 'PAC-103' }])

    const onlyPending = shift(3)
    onlyPending.queue.pendingOperations = [
      { operationId: 'op-6', visitId: 'visit-8', patientId: 'PAC-8', attempts: 1, resolution: 'processing', status: 'processing', resultVersion: 1 },
    ]
    expect(operationsOf(onlyPending)).toEqual([{ operationId: 'op-6', patientId: 'PAC-8' }])
  })
})

describe('the row of an operation', () => {
  it('admits that it has no reading and no visit for an operation that nobody describes', () => {
    const empty = shift(1)
    expect(rowOf({ operationId: 'op-9', patientId: undefined }, empty.queue, empty.alerts, undefined)).toEqual({
      operationId: 'op-9',
      patientId: 'Sin dato',
      attempts: 'Sin lectura',
      answer: 'Sin lectura de la solicitud',
      holder: 'Pendiente: Sin dato no tiene un box confirmado',
      notice: 'Sin aviso',
    })
  })

  it('shows the box that the queue gives to the visit when the operation was not read yet', () => {
    const reserved = boxShift(5, 'reserved')
    expect(rowOf({ operationId: 'op-1', patientId: undefined }, reserved.queue, reserved.alerts, undefined)).toEqual({
      operationId: 'op-1',
      patientId: 'PAC-103',
      attempts: 'Sin lectura',
      answer: 'Reserva confirmada',
      holder: 'BOX-01, titular PAC-103',
      notice: 'Sin aviso',
    })
  })

  it('does not offer a conflicted reservation as an available box', () => {
    const reserved = boxShift(5, 'reserved')
    const read: Dispatch = { operationId: 'op-1', status: 'conflict', attempts: 1, box: 'BOX-01', reservations: 1, resultVersion: 2, resolution: 'confirmed' }
    const alerts = { ...reserved.alerts, items: [
      { type: 'box_conflict' as const, visitId: 'visit-104', conflictingVisitId: 'visit-103', box: 'BOX-01', at: at('01:01:00') },
    ] }
    expect(rowOf(known, reserved.queue, alerts, read)).toMatchObject({
      notice: 'Conflicto de box · BOX-01 · 16-12-2026 01:01:00',
      answer: 'Reserva en conflicto',
      holder: 'BOX-01 ocupado por otra visita',
    })
  })

  it('prefers the reading of the service to what the queue says', () => {
    const reserved = boxShift(5, 'reserved')
    const read: Dispatch = { operationId: 'op-1', status: 'reserved', attempts: 3, box: 'BOX-04', reservations: 1, resultVersion: 2, resolution: 'confirmed' }
    expect(rowOf(known, reserved.queue, reserved.alerts, read)).toMatchObject({ attempts: '3', holder: 'BOX-04, titular PAC-103' })
  })

  it('joins the alert of the doubt and the hold, and gives no holder to a doubt', () => {
    const doubt = boxShift(5, 'uncertain')
    const read: Dispatch = { ...dispatchOf('incierta'), blockedReason: 'circuit_open' }
    expect(rowOf({ operationId: 'op-1', patientId: undefined }, doubt.queue, doubt.alerts, read)).toEqual({
      operationId: 'op-1',
      patientId: 'PAC-103',
      attempts: String(read.attempts),
      answer: 'Incierta: no se sabe si Camas reservó el box. No se infiere ausencia ni una caída general.',
      holder: 'Pendiente: PAC-103 no tiene un box confirmado',
      notice: 'Pendiente de box · PAC-103 · 16-12-2026 01:00:20 · Retenida: detenida por la protección de camas',
    })
  })

  it('tells that an order in progress has no holder yet, and that a missing acknowledgement leaves its numbers as they were', () => {
    const running = boxShift(3, 'processing')
    expect(rowOf(known, running.queue, running.alerts, undefined)).toMatchObject({
      attempts: '1',
      answer: 'En curso, sin respuesta definitiva',
      holder: 'En curso, todavía sin titular',
    })
    running.queue.pendingOperations = running.queue.pendingOperations.map((operation) => ({ ...operation, status: 'transport_pending' as const }))
    expect(rowOf(known, running.queue, running.alerts, undefined).answer)
      .toBe('En curso, sin respuesta definitiva. Sin acuse de Asignaciones: los ceros son el último estado conocido.')
  })

  it('says that a cancelled order consumed no box and names a conflict of boxes', () => {
    const free = boxShift(3, 'free')
    const cancelled: Dispatch = { operationId: 'op-1', status: 'cancelled', attempts: 0, box: null, reservations: 0, resultVersion: 1, resolution: 'cancelled' }
    expect(rowOf(known, free.queue, free.alerts, cancelled)).toMatchObject({
      answer: 'Cancelada sin consumir un box',
      holder: 'Sin box: la solicitud se canceló',
    })
    const alerts = { ...free.alerts, items: [{ type: 'box_conflict' as const, patientId: 'PAC-103', box: 'BOX-01', at: at('01:01:00') }] }
    expect(rowOf(known, free.queue, alerts, cancelled).notice).toBe('Conflicto de box · PAC-103 · BOX-01 · 16-12-2026 01:01:00')
  })
})

describe('the modes of the simulator that the console offers', () => {
  it('names every mode and never offers the definitive absence', () => {
    expect(selectableModes).not.toContain('sealed_absent')
    expect(selectableModes.map((mode) => simulationModes[mode])).toEqual([
      'Normal', 'Éxito', 'Falla dos veces y luego responde', 'Sin conexión', 'Respuesta perdida', 'Sin capacidad',
    ])
    expect(simulationModes.sealed_absent).toBe('Ausencia definitiva, no disponible aquí')
  })
})

describe('the announcement of a box', () => {
  it('tells once that a visit got its box', () => {
    const reserved = boxShift(4, 'reserved')
    expect(newsBetween(boxShift(3, 'processing'), reserved)).toEqual(['PAC-103 tiene el box BOX-01 reservado.'])
    expect(newsBetween(reserved, boxShift(5, 'reserved'))).toEqual([])
  })

  it('tells that a box is reserved when the service does not say which', () => {
    const without = shift(4, { items: [waiting('PAC-103', 2, '01:00:00', 300, 0, { boxStatus: 'reserved', box: null, operationId: 'op-1', eligible: false })] })
    expect(newsBetween(boxShift(3, 'processing'), without)).toEqual(['PAC-103 tiene el box asignado reservado.'])
  })

  it('does not announce a doubt as a reservation', () => {
    expect(newsBetween(boxShift(3, 'processing'), boxShift(4, 'uncertain'))).toEqual([
      'Alerta: Pendiente de box · PAC-103 · 16-12-2026 01:00:20.',
    ])
  })
})
