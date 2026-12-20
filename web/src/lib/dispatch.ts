import type { Alerts, Dispatch, History, Queue, SimulationMode } from '../api/contract'
import { alertText, holdText } from './labels'

/** The modes that the console offers. The definitive absence needs a guarantee that this installation does not have. */
export const selectableModes = ['normal', 'success', 'fail_twice', 'offline', 'lost_reply', 'no_capacity'] as const satisfies readonly SimulationMode[]

export const simulationModes: Record<SimulationMode, string> = {
  normal: 'Normal',
  success: 'Éxito',
  fail_twice: 'Falla dos veces y luego responde',
  offline: 'Sin conexión',
  lost_reply: 'Respuesta perdida',
  no_capacity: 'Sin capacidad',
  sealed_absent: 'Ausencia definitiva, no disponible aquí',
}

const answers: Record<Dispatch['resolution'], string> = {
  processing: 'En curso, sin respuesta definitiva',
  confirmed: 'Reserva confirmada',
  uncertain: 'Incierta: no se sabe si Camas reservó el box. No se infiere ausencia ni una caída general.',
  sealed_absent: 'Ausencia definitiva informada',
  no_capacity: 'Sin capacidad informada por Camas. No prueba que no exista una reserva anterior.',
  permanent_error: 'Error definitivo',
  cancelled: 'Cancelada sin consumir un box',
}

/** An operation that the shift mentions, with the patient that it asked for when the shift says it. */
export interface Known {
  operationId: string
  patientId: string | undefined
}

/** The operations of the shift in the order in which the history first names them. */
export function operationsOf({ queue, history }: { queue: Queue; history: History }): Known[] {
  const found = new Map<string, Known>()
  const note = (operationId: string | undefined, patientId: string | undefined) => {
    if (operationId) found.set(operationId, { operationId, patientId: patientId ?? found.get(operationId)?.patientId })
  }
  history.items.forEach((item) => note(item.operationId, item.patientId))
  history.transitions.forEach((transition) => note(transition.operationId, undefined))
  queue.pendingOperations.forEach((operation) => note(operation.operationId, operation.patientId))
  queue.items.forEach((item) => note(item.operationId, item.patientId))
  return [...found.values()]
}

/** What the table of operations shows of one of them. */
export interface Row {
  operationId: string
  patientId: string
  attempts: string
  answer: string
  holder: string
  notice: string
}

/**
 * The row of an operation. Its reading, when there is one, wins over the queue: the queue only says what the visit shows.
 * The console decides nothing: it names what the service says.
 */
export function rowOf(known: Known, queue: Queue, alerts: Alerts, dispatch: Dispatch | undefined): Row {
  const pending = queue.pendingOperations.find((operation) => operation.operationId === known.operationId)
  const visit = queue.items.find((item) => item.operationId === known.operationId)
  const state = dispatch ?? pending
  const patientId = known.patientId ?? pending?.patientId ?? visit?.patientId ?? 'Sin dato'
  const reservedBox = visit?.boxStatus === 'reserved' ? visit.box : undefined
  const resolution = state?.resolution ?? (visit?.boxStatus === 'reserved' ? 'confirmed' : undefined)
  const box = dispatch?.box ?? reservedBox
  const conflict = state?.status === 'conflict' || visit?.boxStatus === 'conflict'
  const unconfirmed = state?.status === 'transport_pending'
    ? '. Sin acuse de Asignaciones: los ceros son el último estado conocido.'
    : ''
  // Box conflicts identify the two visits, even when the alert does not carry a patient ID.
  const visitId = visit?.visitId ?? pending?.visitId
  const alert = alerts.items.find((item) => {
    if (item.type === 'pending_box') return item.patientId === patientId
    if (item.type !== 'box_conflict') return false
    return item.patientId === patientId || (conflict && !!visitId && (item.visitId === visitId || item.conflictingVisitId === visitId))
  })
  const hold = state?.blockedReason ? `Retenida: ${holdText(state.blockedReason)}` : ''
  return {
    operationId: known.operationId,
    patientId,
    attempts: state ? String(state.attempts) : 'Sin lectura',
    answer: conflict ? 'Reserva en conflicto' : (resolution ? answers[resolution] : 'Sin lectura de la solicitud') + unconfirmed,
    holder: conflict ? `${box ?? visit?.box ?? 'Box'} ocupado por otra visita` : holderOf(resolution, box, patientId),
    notice: [alert && alertText(alert), hold].filter(Boolean).join(' · ') || 'Sin aviso',
  }
}

function holderOf(resolution: Dispatch['resolution'] | undefined, box: string | null | undefined, patientId: string): string {
  if (resolution === 'confirmed' && box) return `${box}, titular ${patientId}`
  if (resolution === 'processing') return 'En curso, todavía sin titular'
  if (resolution === 'cancelled') return 'Sin box: la solicitud se canceló'
  return `Pendiente: ${patientId} no tiene un box confirmado`
}
