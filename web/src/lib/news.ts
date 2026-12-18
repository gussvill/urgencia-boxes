import type { Alerts, Evidence, Queue } from '../api/contract'
import { alertText } from './labels'

interface Cut {
  queue: Queue
  alerts: Alerts
  evidence?: Evidence | undefined
}

/** The service has not finished the file of a replay, so its queue and its alerts may be partial. */
export const isPartial = ({ queue, evidence }: Cut): boolean =>
  queue.mode === 'replay' && (!evidence || evidence.status === 'processing')

// After a long advance of the clock, a list of every change would take minutes to listen to.
const several = 3

/** What a screen reader hears when the shift moves: a new head, the raises and the alerts. Never the clock. */
export function newsBetween(before: Cut, after: Cut): string[] {
  const head = after.queue.items[0]?.patientId
  const raisedBefore = new Set(before.queue.items.filter((visit) => visit.escalated).map((visit) => visit.visitId))
  const raises = after.queue.items.filter((visit) => visit.escalated && !raisedBefore.has(visit.visitId))
  const reservedBefore = new Set(before.queue.items.filter((visit) => visit.boxStatus === 'reserved').map((visit) => visit.visitId))
  const reserved = after.queue.items.filter((visit) => visit.boxStatus === 'reserved' && !reservedBefore.has(visit.visitId))
  const known = new Set(before.alerts.items.map((alert) => JSON.stringify(alert)))
  const alerts = after.alerts.items.filter((alert) => !known.has(JSON.stringify(alert)))
  return [
    ...(isPartial(before) && !isPartial(after) ? ['El servicio terminó de procesar el archivo.'] : []),
    ...(head && head !== before.queue.items[0]?.patientId ? [`${head} encabeza la cola.`] : []),
    ...(raises.length > several
      ? [`${raises.length} visitas subieron de categoría.`]
      : raises.map((visit) => `${visit.patientId} sube a C${visit.category}.`)),
    // A confirmed box is told once, when the visit gets it.
    ...reserved.map((visit) => `${visit.patientId} tiene el box ${visit.box ?? 'asignado'} reservado.`),
    ...(alerts.length > several ? [`${alerts.length} alertas nuevas.`] : alerts.map((alert) => `Alerta: ${alertText(alert)}.`)),
  ]
}

export function summary({ queue, alerts }: Cut): string {
  const visits = queue.items.length === 1 ? '1 visita' : `${queue.items.length} visitas`
  const raised = alerts.items.length === 1 ? '1 alerta' : `${alerts.items.length} alertas`
  return `Turno cargado: ${visits} en espera y ${raised}.`
}
