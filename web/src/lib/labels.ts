import type { ServiceFailure } from '../api/client'
import type { Alert, EventResult, HistoryTransition, QueueItem } from '../api/contract'
import { showDuration, showInstant } from './time'

type Labels = Partial<Record<string, string>>

export const eventTypes = {
  llegada: 'Llegada',
  triage: 'Triage',
  inicio_atencion: 'Inicio de atención',
  alta: 'Alta',
  hospitalizacion: 'Hospitalización',
} as const

export type EventType = keyof typeof eventTypes

export const typeInSentence = (type: EventType) => eventTypes[type].toLowerCase()

/** The category in force, with the original one when the service raised it. */
export function priority({ category, originalCategory, escalated }: Pick<QueueItem, 'category' | 'originalCategory' | 'escalated'>): string {
  return escalated ? `C${category} (original C${originalCategory}, escalada)` : `C${category}`
}

export const excess = (seconds: number) => (seconds > 0 ? `+${showDuration(seconds)}` : 'Dentro del objetivo')

const holds: Labels = { circuit_open: 'detenida por la protección de camas', manual_pause: 'detenida por la pausa del turno' }

export function boxOf({ box, boxStatus, blockedReason }: Pick<QueueItem, 'box' | 'boxStatus' | 'blockedReason'>): string {
  const texts: Record<QueueItem['boxStatus'], string> = {
    unassigned: 'Sin box',
    transport_pending: 'Solicitud sin acuse',
    processing: 'Solicitud en curso',
    reserved: `${box ?? 'Box'} reservado, aún en espera`,
    pending: 'Pendiente de box',
    conflict: 'Conflicto de box',
    no_capacity: 'Sin capacidad',
  }
  return blockedReason ? `${texts[boxStatus]}, ${holds[blockedReason] ?? blockedReason}` : texts[boxStatus]
}

const alertTypes: Record<Alert['type'], string> = {
  overdue: 'Exceso del objetivo',
  saturation: 'Saturación',
  pending_box: 'Pendiente de box',
  box_conflict: 'Conflicto de box',
}

export const alertText = ({ type, patientId, box, at, reason }: Alert) =>
  [alertTypes[type], patientId, box, showInstant(at), reason].filter(Boolean).join(' · ')

/** Causes that the engine gives today. Any other code is shown as it comes. */
const causes: Labels = {
  invalid_transition: 'la visita no está en un estado que admita este evento',
  event_id_conflict: 'el identificador ya pertenece a otro evento y el original no cambia',
  time_regression: 'su hora es anterior al último evento aceptado de esa persona',
}

export function causeWithCode(reason: string | null | undefined): string {
  if (!reason) return ''
  const cause = causes[reason]
  return cause ? `${cause} (${reason})` : reason
}

export function resultText(result: EventResult, type: EventType, patient: string): string {
  if (result.outcome === 'rejected') return `Rechazado: ${causes[result.reason] ?? 'el servicio informa la causa con su código'}.`
  if (result.outcome === 'duplicate') return 'Duplicado: el turno ya tenía este evento y no cambió.'
  return `Aceptado: ${typeInSentence(type)} de ${patient}.`
}

const states: Labels = {
  none: 'Sin visita',
  waiting_triage: 'Esperando triage',
  waiting: 'En cola',
  in_care: 'En atención',
  discharged: 'Alta',
  hospitalized: 'Hospitalización',
}

export const step = ({ fromState, toState }: Pick<HistoryTransition, 'fromState' | 'toState'>) =>
  `${states[fromState] ?? fromState} → ${states[toState] ?? toState}`

const kinds: Labels = {
  accepted: 'Aceptado',
  duplicate: 'Duplicado',
  rejected: 'Rechazado',
  box_overlap: 'Box ya ocupado en el archivo (observación)',
}

export const kindOf = (kind: string) => kinds[kind] ?? kind

export const lineOutcomes = { accepted: 'Aceptada', duplicate: 'Duplicada', rejected: 'Rechazada' } as const

const limits: Labels = {
  run_quota: 'Se alcanzó el límite de turnos de la sesión.',
  session_quota: 'Se alcanzó el límite de sesiones nuevas.',
}

/** What a refusal means for the person. The code of the service is shown next to it. */
export function refusalText({ code, status, retryAfter }: ServiceFailure, renewed: boolean): string {
  if (code === 'csrf_rejected') {
    return renewed
      ? 'La autorización de esta página venció. La acción no se aplicó: confírmala de nuevo y se enviará con una autorización nueva.'
      : 'La autorización de esta página venció y no se pudo renovar. La acción no se aplicó: recarga la página.'
  }
  if (status === 429) {
    const next = retryAfter === undefined ? 'La acción no se aplicó.' : `Vuelve a intentarlo en ${retryAfter} s.`
    return `${limits[code] ?? 'Se alcanzó el límite de acciones de la sesión.'} ${next}`
  }
  if (code === 'idempotency_conflict') return 'El servicio ya recibió otra acción con esta clave. Confírmala de nuevo para enviarla con una clave nueva.'
  if (code === 'replay_read_only') return 'El turno activo es una reproducción de solo lectura y no admite esta acción. Nada cambió.'
  if (status === 409) return 'El servicio rechazó la acción por el estado actual del turno. Nada cambió.'
  if (status === 413) return 'El servicio rechazó el envío por su tamaño. El turno no cambió.'
  if (status === 400 || status === 422) return 'El servicio rechazó los datos. El turno no cambió.'
  return 'El servicio rechazó la acción. El turno no cambió.'
}
