import type { ServiceFailure } from '../api/client'
import type { Alert, EventResult, HistoryTransition, QueueItem } from '../api/contract'
import { showDuration, showInstant } from './time'

/** What each category asks for, as the triage names it. */
export const urgencies = ['Inmediata', 'Muy urgente', 'Urgente', 'Menos urgente', 'No urgente']

export const urgencyOf = (category: number) => urgencies[category - 1] ?? `Categoría ${category}`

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

type Wait = Pick<QueueItem, 'waitSeconds' | 'targetSeconds' | 'excessSeconds'>

/** How far a wait is from its target: positive once it is beyond it. */
export const distance = ({ waitSeconds, targetSeconds, excessSeconds }: Wait) => (excessSeconds > 0 ? excessSeconds : waitSeconds - targetSeconds)

export function margin(visit: Wait): string {
  const away = distance(visit)
  if (away > 0) return `+${showDuration(away)}`
  return away === 0 ? 'vence ahora' : `quedan ${showDuration(-away)}`
}

/** Where a visit stands, with the data of the service. The order is the one of the service, so this does not explain another rule. */
export function standing(visit: QueueItem): string {
  const { category, originalCategory, escalated, waitSeconds, targetSeconds } = visit
  const raise = escalated ? `Subió de C${originalCategory} a C${category}. ` : ''
  const wait = `${raise}Lleva ${showDuration(waitSeconds)} en espera`
  if (targetSeconds === 0) return `${wait}. Necesita atención inmediata.`
  const away = distance(visit)
  if (away > 0) return `${wait}: ${showDuration(away)} más que su objetivo de ${showDuration(targetSeconds)}.`
  return `${wait}. Su objetivo de ${showDuration(targetSeconds)} vence ${away === 0 ? 'ahora' : `en ${showDuration(-away)}`}.`
}

export const excess = (seconds: number) => (seconds > 0 ? `+${showDuration(seconds)}` : 'Dentro del objetivo')

const holds: Labels = { circuit_open: 'detenida por la protección de camas', manual_pause: 'detenida por la pausa del turno' }

export const holdText = (reason: string): string => holds[reason] ?? reason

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

export const alertTypes: Record<Alert['type'], string> = {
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
  processing: 'En curso',
  pending: 'Pendiente de box',
  reserved: 'Box reservado',
  cancelled: 'Cancelada',
  conflict: 'Conflicto de box',
  released: 'Box devuelto',
  no_capacity: 'Sin capacidad',
  permanent_error: 'Error definitivo',
  sealed_absent: 'Ausencia definitiva',
  reauthorized: 'Reautorizada',
  waiting_triage: 'Esperando triage',
  waiting: 'En cola',
  in_care: 'En atención',
  discharged: 'Alta',
  hospitalized: 'Hospitalización',
}

type Change = Pick<HistoryTransition, 'fromState' | 'toState'> & Partial<Pick<HistoryTransition, 'subject'>>

/** Where an operation starts, there is no request yet, as where a visit starts there is no visit. */
const stateOf = (state: string, subject: Change['subject']) =>
  subject === 'operation' && state === 'none' ? 'Sin solicitud' : (states[state] ?? state)

export const step = ({ fromState, toState, subject }: Change) => `${stateOf(fromState, subject)} → ${stateOf(toState, subject)}`

const kinds: Labels = {
  accepted: 'Aceptado',
  duplicate: 'Duplicado',
  rejected: 'Rechazado',
  box_overlap: 'Box ya ocupado en el archivo (observación)',
  escalation: 'Escalada de categoría',
  reservation_attempt: 'Intento de reserva',
  pending_box_opened: 'Pendiente de box abierto',
  pending_box_closed: 'Pendiente de box cerrado',
  manual_care_start: 'Inicio de atención manual',
  wait_correction: 'Corrección de la espera',
}

export const kindOf = (kind: string) => kinds[kind] ?? kind

export const lineOutcomes = { accepted: 'Aceptada', duplicate: 'Duplicada', rejected: 'Rechazada' } as const

const limits: Labels = {
  run_quota: 'Se alcanzó el límite de turnos de la sesión.',
  session_quota: 'Se alcanzó el límite de sesiones nuevas.',
}

/** The refusals of the dispatch of boxes. None of them changes the shift. */
const dispatchRefusals: Labels = {
  stale_dispatch:
    'La cola cambió desde la revisión que ves, o el turno activo es otro. La solicitud no se aplicó ni reservó nada: revisa la cola y vuelve a pedir el siguiente box.',
  run_paused: 'Los despachos están en pausa y no admiten una solicitud nueva. Nada cambió.',
  circuit_open: 'La protección de camas está abierta y no admite una solicitud nueva. Concilia antes de pedir otro box. Nada cambió.',
  no_eligible_visit: 'No hay una visita elegible para pedir un box. Nada cambió.',
  closure_unavailable: 'Esta instalación no ofrece un cierre definitivo. La consola no puede dar por ausente una reserva dudosa. Nada cambió.',
  closure_not_proven: 'No hay un cierre demostrable de esa operación, así que no se concede otra autorización. Nada cambió.',
  result_conflict: 'El servicio ya tiene otro resultado para esa operación. Nada cambió.',
  probe_failed: 'La sonda de camas falló y la protección sigue abierta. Espera 30 s reales y concilia con una acción nueva.',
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
  if (code === 'probe_not_due') {
    const wait = retryAfter === undefined ? 'Espera un momento' : `Espera ${retryAfter} s reales`
    return `La sonda de camas todavía no está habilitada y no se consultó nada. ${wait} y concilia de nuevo.`
  }
  const dispatch = dispatchRefusals[code]
  if (dispatch) return dispatch
  if (code === 'idempotency_conflict') return 'El servicio ya recibió otra acción con esta clave. Confírmala de nuevo para enviarla con una clave nueva.'
  if (code === 'replay_read_only') return 'El turno activo es una reproducción de solo lectura y no admite esta acción. Nada cambió.'
  if (status === 409) return 'El servicio rechazó la acción por el estado actual del turno. Nada cambió.'
  if (status === 413) return 'El servicio rechazó el envío por su tamaño. El turno no cambió.'
  if (status === 400 || status === 422) return 'El servicio rechazó los datos. El turno no cambió.'
  return 'El servicio rechazó la acción. El turno no cambió.'
}
