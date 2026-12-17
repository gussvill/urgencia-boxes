import { z } from 'zod'
import { limits, type Event, type EventResult, type History } from '../api/contract'
import { eventTypes, type EventType } from './labels'
import { instantOf } from './time'

// The content policy of the site forbids code built from text, which zod would try otherwise.
z.config({ jitless: true })

const identifier = (missing: string) =>
  z.string().trim().min(1, missing)
    .max(limits.identifier.maxLength, `Usa ${limits.identifier.maxLength} caracteres como máximo.`)
    .regex(new RegExp(limits.identifier.pattern), 'Usa solo letras sin tilde, números, guion y guion bajo.')

/** Only the form of the data. Whether the event is possible now is the answer of the service. */
export const eventDraft = z.object({
  tipo: z.enum(Object.keys(eventTypes) as [EventType, ...EventType[]]),
  paciente: identifier('Escribe el paciente.'),
  categoria: z.string(),
  box: z.string().trim(),
  fecha: z.string().trim().refine((text) => instantOf(text) !== undefined, 'Escribe una fecha y hora existentes, como 2026-12-16 11:00:01.'),
  evento: identifier('Escribe el identificador del evento.'),
}).superRefine(({ tipo, categoria, box }, context) => {
  if (tipo === 'triage' && categoria === '') {
    context.addIssue({ code: 'custom', path: ['categoria'], message: 'Elige la categoría del triage.' })
  }
  // The form hides the box of the other events, so an error there would stop them without a visible reason.
  if (tipo !== 'inicio_atencion') return
  if (box === '') context.addIssue({ code: 'custom', path: ['box'], message: 'Escribe el box donde empieza la atención.' })
  if (box.length > limits.box.maxLength) {
    context.addIssue({ code: 'custom', path: ['box'], message: `Usa ${limits.box.maxLength} caracteres como máximo.` })
  }
})

export type EventDraft = z.infer<typeof eventDraft>

export const categories = Array.from(
  { length: limits.category.maximum - limits.category.minimum + 1 },
  (_, index) => limits.category.minimum + index,
)

export const newDraft = (tipo: EventType, fecha: string): EventDraft =>
  ({ tipo, paciente: '', categoria: '', box: '', fecha, evento: crypto.randomUUID() })

export function toEvent({ tipo, paciente, categoria, box, fecha, evento }: EventDraft): Event {
  const common = { event_id: evento, paciente_id: paciente, fecha_hora: instantOf(fecha) ?? fecha }
  if (tipo === 'triage') return { ...common, tipo, categoria: Number(categoria) }
  if (tipo === 'inicio_atencion') return { ...common, tipo, box }
  return { ...common, tipo }
}

const transitionsOf = (history: History, eventId: string) => history.transitions.filter((step) => step.correlationId === eventId)
const notesOf = (history: History, eventId: string) => history.items.filter((note) => note.eventId === eventId)

/** How often a history names an event, to recognize later what one more delivery left in it. */
export const mentionsOf = (history: History, eventId: string) =>
  ({ transitions: transitionsOf(history, eventId).length, notes: notesOf(history, eventId).length })

/** The result that the history shows for a delivery without answer, or undefined when it shows nothing new. */
export function resultIn(history: History, eventId: string, before: ReturnType<typeof mentionsOf>): EventResult | undefined {
  if (transitionsOf(history, eventId).length > before.transitions) return { outcome: 'accepted', reason: null }
  const notes = notesOf(history, eventId)
  const last = notes.length > before.notes ? notes.at(-1) : undefined
  if (last?.kind === 'duplicate') return { outcome: 'duplicate', reason: last.reason ?? null }
  if (last?.kind === 'rejected') return { outcome: 'rejected', reason: last.reason ?? last.kind }
  return undefined
}
