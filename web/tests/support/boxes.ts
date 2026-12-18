import type { Alert, Dispatch, Evidence, HistoryTransition, PendingOperation, Queue, QueueItem } from '../../src/api/contract'
import { example as documented, type Shift } from './service'
import { at, example, shift, transition, waiting } from './shift'

/** The stages of the order of one box for PAC-103, in C2, early in the day. */
export type Stage = 'free' | 'processing' | 'reserved' | 'uncertain' | 'no_capacity'

/** The visit of the cases that order a box, at one stage of its order. Every number is what the service would say. */
export function boxShift(revision: number, stage: Stage, runId = 'run-1', time = '01:05:00'): Shift {
  const visit = waiting('PAC-103', 2, '01:00:00', 300, 0)
  const order = { operationId: 'op-1', visitId: 'visit-103', patientId: 'PAC-103' }
  const stages: Record<Stage, { item: QueueItem; pending: PendingOperation[]; alerts: Alert[]; attempts: number; retries: number }> = {
    free: { item: visit, pending: [], alerts: [], attempts: 0, retries: 0 },
    processing: {
      item: { ...visit, boxStatus: 'processing', operationId: 'op-1', eligible: false },
      pending: [{ ...order, attempts: 1, resolution: 'processing', status: 'processing', resultVersion: 1 }],
      alerts: [],
      attempts: 1,
      retries: 0,
    },
    reserved: {
      item: { ...visit, boxStatus: 'reserved', box: 'BOX-01', operationId: 'op-1', eligible: false },
      pending: [],
      alerts: [],
      attempts: 3,
      retries: 2,
    },
    uncertain: {
      item: { ...visit, boxStatus: 'pending', operationId: 'op-1', eligible: false },
      pending: [{ ...order, attempts: 3, resolution: 'uncertain', status: 'pending', resultVersion: 2 }],
      alerts: [{ type: 'pending_box', patientId: 'PAC-103', at: at('01:00:20') }],
      attempts: 3,
      retries: 2,
    },
    no_capacity: {
      item: { ...visit, boxStatus: 'no_capacity', operationId: 'op-1' },
      pending: [{ ...order, attempts: 1, resolution: 'no_capacity', status: 'pending', resultVersion: 1 }],
      alerts: [],
      attempts: 1,
      retries: 0,
    },
  }
  const { item, pending, alerts, attempts, retries } = stages[stage]
  const ends: Record<Stage, HistoryTransition[]> = {
    free: [],
    processing: [opStep(3, 'none', 'processing', 'order_accepted')],
    reserved: [opStep(3, 'none', 'processing', 'order_accepted'), opStep(4, 'processing', 'reserved', 'result_confirmed')],
    uncertain: [opStep(3, 'none', 'processing', 'order_accepted'), opStep(4, 'processing', 'pending', 'result_uncertain')],
    no_capacity: [opStep(3, 'none', 'processing', 'order_accepted'), opStep(4, 'processing', 'no_capacity', 'result_no_capacity')],
  }
  const tries = Array.from({ length: attempts }, (_, index) => ({
    at: at('01:00:10'),
    kind: 'reservation_attempt',
    patientId: 'PAC-103',
    visitId: 'visit-103',
    operationId: 'op-1',
    attempt: index + 1,
  }))
  const built = shift(revision, {
    runId,
    time,
    items: [item],
    alerts,
    activity: tries,
    transitions: [
      transition(1, 'visit-103', 'llegada', '00:55:00', 'visit-103'),
      transition(2, 'visit-103', 'triage', '01:00:00', 'triage-103'),
      ...ends[stage],
    ],
  })
  built.queue.pendingOperations = pending
  built.history.metrics = { ...built.history.metrics, attempts, retries }
  return built
}

/** A change of the operation of PAC-103, as the history lists it after the two changes of the visit. */
const opStep = (sequence: number, from: string, to: string, reason: string): HistoryTransition => ({
  runId: 'run-1',
  visitId: 'visit-103',
  operationId: 'op-1',
  sequence,
  at: at('01:00:10'),
  subject: 'operation',
  fromState: from,
  toState: to,
  reason,
  correlationId: 'op-1',
})

/**
 * The same shift with other values in its queue, such as a pause or an open circuit.
 * The contract allows no next visit while the queue is paused or the circuit is open, so that field becomes null unless it is given.
 */
export function withQueue(base: Shift, change: Partial<Queue>): Shift {
  const queue = { ...base.queue, ...change }
  if (!('nextEligibleVisitId' in change) && (queue.paused || queue.circuitOpen)) queue.nextEligibleVisitId = null
  return { ...base, queue }
}

export type Reading = 'enProceso' | 'confirmada' | 'incierta' | 'sinCapacidad' | 'sinAcuse' | 'retenidaPorPausa'

/** What the service says of an operation, from the documented examples of the contract. */
export const dispatchOf = (name: Reading, operationId = 'op-1'): Dispatch => ({ ...documented('readDispatch', name), operationId })

const escalation = (sequence: number): HistoryTransition => ({
  runId: 'run-1',
  visitId: 'visit-104',
  sequence,
  at: at('11:00:01'),
  subject: 'visit',
  fromState: 'C4',
  toState: 'C3',
  reason: 'wait_above_double_target',
  correlationId: 'rise-104',
})

/** The shift and the evidence of CA1 for one run: four visits, nine transitions and three alerts of delay. */
export function caseOne(runId: string, revision = 11): { shift: Shift; evidence: Evidence } {
  const visits = ['101', '102', '103', '104']
  const arrivals = visits.flatMap((number, index) => [
    transition(index * 2 + 1, `visit-${number}`, 'llegada', '07:00:00', `visit-${number}`),
    transition(index * 2 + 2, `visit-${number}`, 'triage', '07:00:01', `triage-${number}`),
  ])
  const day = example.atElevenOhFive
  const built = shift(revision, {
    runId,
    time: '11:05:00',
    items: day.queue.items,
    alerts: day.alerts.items,
    transitions: [...arrivals, escalation(9)],
  })
  return {
    shift: built,
    evidence: {
      runId,
      revision,
      mode: 'live',
      source: 'case',
      caseId: 'CA1',
      status: 'passed',
      checks: [
        { name: 'order', passed: true, expected: 'PAC-103,PAC-104,PAC-101,PAC-102', observed: 'PAC-103,PAC-104,PAC-101,PAC-102' },
        { name: 'categories', passed: true, expected: '2,3,3,4', observed: '2,3,3,4' },
      ],
      queue: built.queue,
      alerts: built.alerts,
      history: built.history,
    },
  }
}
