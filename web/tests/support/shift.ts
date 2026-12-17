import type { Alert, Evidence, HistoryTransition, ImportLine, InCare, Queue, QueueItem, ReplaySnapshots, WaitingTriage } from '../../src/api/contract'
import type { Shift } from './service'

/** An instant of the day of the exercise, in the zone of the service. */
export const at = (time: string) => `2026-12-16T${time}-03:00`

const targets = [0, 600, 3600, 7200, 14400]

/** A waiting visit. The numbers are the answer of the service, so every test writes them down. */
export function waiting(
  patientId: string,
  category: number,
  triageAt: string,
  waitSeconds: number,
  excessSeconds: number,
  more: Partial<QueueItem> = {},
): QueueItem {
  return {
    patientId,
    visitId: patientId.replace('PAC', 'visit'),
    originalCategory: category,
    category,
    triageAt: at(triageAt),
    waitSeconds,
    excessSeconds,
    targetSeconds: targets[category - 1] ?? 0,
    escalated: false,
    escalatedAt: null,
    escalationReason: null,
    box: null,
    boxStatus: 'unassigned',
    eligible: true,
    ...more,
  }
}

export const escalatedTo = (category: number, time: string, reason: string): Partial<QueueItem> => ({
  category,
  escalated: true,
  escalatedAt: at(time),
  escalationReason: 'wait_above_double_target',
  reason,
})

interface Cut {
  runId?: string
  time?: string
  mode?: Queue['mode']
  items?: QueueItem[]
  waitingTriage?: WaitingTriage[]
  inCare?: InCare[]
  alerts?: Alert[]
  transitions?: HistoryTransition[]
  activity?: Shift['history']['items']
}

/** The three projections of a run in one revision. Without content it is the empty live shift. */
export function shift(revision: number, cut: Cut = {}): Shift {
  const { runId = 'run-1', time = '00:00:00', mode = 'live', items = [], inCare = [], waitingTriage = [] } = cut
  const same = { runId, revision, simulatedAt: at(time), serverTime: '2026-12-16T14:05:00Z' }
  return {
    queue: {
      ...same,
      mode,
      items: mode === 'replay' ? items.map((item) => ({ ...item, eligible: false })) : items,
      waitingTriage,
      inCare,
      pendingOperations: [],
      nextEligibleVisitId: mode === 'live' ? items.find((item) => item.eligible)?.visitId ?? null : null,
      paused: false,
      circuitOpen: false,
      simulationMode: 'normal',
    },
    alerts: { ...same, mode, items: cut.alerts ?? [] },
    history: {
      ...same,
      items: cut.activity ?? [],
      transitions: (cut.transitions ?? []).map((transition) => ({ ...transition, runId })),
      metrics: {
        attempts: 0,
        retries: 0,
        overdueVisits: items.filter((item) => item.excessSeconds > 0).length,
        excessSeconds: items.reduce((total, item) => total + item.excessSeconds, 0),
      },
    },
  }
}

const steps = {
  llegada: ['none', 'waiting_triage'],
  triage: ['waiting_triage', 'waiting'],
  inicio_atencion: ['waiting', 'in_care'],
  alta: ['in_care', 'discharged'],
  hospitalizacion: ['in_care', 'hospitalized'],
} as const

/** The transition that an accepted event leaves in the history. */
export function transition(sequence: number, visitId: string, reason: keyof typeof steps, time: string, eventId: string): HistoryTransition {
  const [fromState, toState] = steps[reason]
  return { runId: 'run-1', visitId, sequence, at: at(time), subject: 'visit', fromState, toState, reason, correlationId: eventId }
}

const overdue = (patientId: string, time: string): Alert => ({ type: 'overdue', patientId, at: at(time) })

/** The four visits of the isolated example at the three instants of its demonstration. */
export const example = {
  atTheLimit: shift(9, {
    time: '11:00:00',
    items: [
      waiting('PAC-103', 2, '10:20:00', 2400, 1800),
      waiting('PAC-101', 3, '10:00:00', 3600, 0),
      waiting('PAC-104', 4, '07:00:00', 14400, 7200),
      waiting('PAC-102', 4, '10:05:00', 3300, 0),
    ],
    alerts: [overdue('PAC-104', '09:00:01'), overdue('PAC-103', '10:30:01')],
  }),
  oneSecondLater: shift(10, {
    time: '11:00:01',
    items: [
      waiting('PAC-103', 2, '10:20:00', 2401, 1801),
      waiting('PAC-104', 4, '07:00:00', 14401, 7201, escalatedTo(3, '11:00:01', 'escalada de C4 a C3: espera 241 min > 2 x 120 min')),
      waiting('PAC-101', 3, '10:00:00', 3601, 1),
      waiting('PAC-102', 4, '10:05:00', 3301, 0),
    ],
    alerts: [overdue('PAC-104', '09:00:01'), overdue('PAC-103', '10:30:01'), overdue('PAC-101', '11:00:01')],
  }),
  atElevenOhFive: shift(11, {
    time: '11:05:00',
    items: [
      waiting('PAC-103', 2, '10:20:00', 2700, 2100),
      waiting('PAC-104', 4, '07:00:00', 14700, 7500, escalatedTo(3, '11:00:01', 'escalada de C4 a C3: espera 245 min > 2 x 120 min')),
      waiting('PAC-101', 3, '10:00:00', 3900, 300),
      waiting('PAC-102', 4, '10:05:00', 3600, 0),
    ],
    alerts: [overdue('PAC-104', '09:00:01'), overdue('PAC-103', '10:30:01'), overdue('PAC-101', '11:00:01')],
  }),
}

/** The evidence of a processed file, counted from its lines. */
export function imported(runId: string, revision: number, lines: ImportLine[]): Evidence {
  const count = (outcome: ImportLine['outcome']) => lines.filter((line) => line.outcome === outcome).length
  const total = String(lines.length)
  return {
    runId,
    revision,
    mode: 'replay',
    source: 'import',
    status: 'passed',
    inputSha256: 'a'.repeat(64),
    accepted: count('accepted'),
    duplicates: count('duplicate'),
    rejected: count('rejected'),
    checks: [{ name: 'rows', passed: true, expected: total, observed: total }],
    lines,
  }
}

const rejectedIds = ['ev-12', 'ev-40', 'ev-41', 'ev-90']

/** The two cuts of a complete day, with invented visits. */
export const snapshots: ReplaySnapshots = {
  noon: {
    simulatedAt: at('12:00:00'),
    rows: 161,
    accepted: 152,
    duplicates: 5,
    rejected: 4,
    rejectedIds,
    queue: [{ patientId: 'PAC-150', category: 1, escalated: false }],
    saturationAlerts: [at('07:14:00'), at('08:18:00')],
  },
  final: {
    simulatedAt: at('18:37:00'),
    rows: 311,
    accepted: 298,
    duplicates: 9,
    rejected: 4,
    rejectedIds,
    queue: [{ patientId: 'PAC-301', category: 2, escalated: false }, { patientId: 'PAC-302', category: 3, escalated: true }],
    saturationAlerts: [at('07:14:00'), at('08:18:00')],
  },
}
