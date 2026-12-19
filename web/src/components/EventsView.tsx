import { zodResolver } from '@hookform/resolvers/zod'
import { useEffect, useId, useImperativeHandle, useRef, useState, type Ref } from 'react'
import { useForm } from 'react-hook-form'
import type { Event, EventResult } from '../api/contract'
import { categories, eventDraft, mentionsOf, newDraft, resultIn, toEvent, type EventDraft } from '../lib/eventDraft'
import { boxOf, eventTypes, excess, resultText, step, typeInSentence, urgencyOf, type EventType } from '../lib/labels'
import { showDuration, wallText } from '../lib/time'
import { useOpenShift, useShift } from '../state/context'
import { blockOf, reachesAnotherRun, type Run } from '../state/shift'
import { useCommand } from '../state/useCommand'
import { CommandStatus } from './CommandStatus'
import { Facts, Field } from './parts'

export interface EventFormHandle {
  prepare: (tipo: EventType, values: Partial<EventDraft>) => void
}

interface Delivery {
  draft: EventDraft
  event: Event
  before: ReturnType<typeof mentionsOf>
}

interface Outcome {
  draft: EventDraft
  result: EventResult
}

/** Registers one event at a time. The draft belongs to this page until the person confirms it. */
export function EventsView({ ref }: { ref: Ref<EventFormHandle> }) {
  const shift = useShift()
  const open = useOpenShift()
  const { run } = open
  const clock = wallText(run.queue.simulatedAt)
  const blockId = useId()
  const [outcome, setOutcome] = useState<Outcome>()
  const [proposal, setProposal] = useState<EventDraft>()
  // A draft follows the clock of the shift until somebody writes a time or loads an event again.
  const followsClock = useRef(true)
  const [initial] = useState(() => newDraft('llegada', clock))
  const { register, handleSubmit, reset, resetField, getValues, watch, formState } = useForm<EventDraft>({
    resolver: zodResolver(eventDraft),
    defaultValues: initial,
  })
  const { errors, isDirty, dirtyFields } = formState
  const hasOwnTime = Boolean(dirtyFields.fecha)
  const tipo = watch('tipo')

  function load(draft: EventDraft, follows: boolean) {
    followsClock.current = follows
    reset(draft)
    setProposal(undefined)
  }

  useEffect(() => {
    if (followsClock.current && !hasOwnTime) resetField('fecha', { defaultValue: clock })
  }, [clock, hasOwnTime, resetField])

  useImperativeHandle(ref, () => ({
    prepare(type, values) {
      const draft = { ...newDraft(type, clock), ...values }
      if (isDirty) setProposal(draft)
      else load(draft, true)
    },
  }))

  const command = useCommand<Delivery, EventResult>({
    send: ({ event }, key) => shift.recordEvent(event, key),
    async check({ event, before }) {
      const { run: { history }, changedElsewhere } = await shift.readAgain()
      const result = resultIn(history, event.event_id, before)
      if (result) return { result }
      return changedElsewhere
        ? { finding: reachesAnotherRun }
        : { finding: 'El historial del turno no muestra este envío. Puedes reenviarlo: conserva su clave y no se aplicará dos veces.' }
    },
    onDone(result, { draft }) {
      setOutcome({ draft, result })
      shift.announce(resultText(result, draft.tipo, draft.paciente))
      if (getValues('evento') !== draft.evento) return
      const { state } = shift.getSnapshot()
      const next = newDraft(draft.tipo, state.phase === 'open' ? wallText(state.run.queue.simulatedAt) : clock)
      // A refused event used its identifier. The other data stay, so the person can correct them.
      if (result.outcome === 'rejected') resetField('evento', { defaultValue: next.evento })
      else load(next, true)
    },
  })
  const block = blockOf(open, 'change', command.busy)

  const confirm = handleSubmit(
    async (draft) => {
      const event = toEvent(draft)
      await command.run({ draft, event, before: mentionsOf(run.history, event.event_id) })
    },
    () => shift.announce('El evento no se envió. Revisa los campos marcados.'),
  )

  return (
    <>
      <form
        noValidate
        onSubmit={(submission) => {
          submission.preventDefault()
          if (!block && !command.busy) void confirm()
        }}
      >
        <p>Nada cambia en el turno hasta que confirmas. El servicio decide si el evento se acepta.</p>
        {proposal && (
          <div className="notice warning">
            <p>{`Tienes un borrador sin confirmar. ¿Quieres reemplazarlo por ${typeInSentence(proposal.tipo)} de ${proposal.paciente}?`}</p>
            <div className="actions">
              <button type="button" className="secondary" onClick={() => setProposal(undefined)}>Conservar mi borrador</button>
              <button type="button" className="secondary" onClick={() => load(proposal, true)}>Reemplazar el borrador</button>
            </div>
          </div>
        )}
        <Field label="Tipo de evento">
          {(field) => (
            <select {...field} {...register('tipo')}>
              {Object.entries(eventTypes).map(([name, label]) => <option key={name} value={name}>{label}</option>)}
            </select>
          )}
        </Field>
        <Field label="Paciente" hint="Identificador ficticio, como PAC-901." error={errors.paciente?.message}>
          {(field) => <input {...field} {...register('paciente')} autoComplete="off" spellCheck={false} />}
        </Field>
        {tipo === 'triage' && (
          <fieldset className="pick" aria-describedby={errors.categoria && `${blockId}-category`}>
            <legend>Categoría</legend>
            <div>
              {categories.map((category) => (
                <label key={category} className={`c${category}`}>
                  <input
                    type="radio"
                    value={category}
                    aria-label={`C${category} ${urgencyOf(category)}`}
                    aria-invalid={Boolean(errors.categoria)}
                    {...register('categoria')}
                  />
                  <strong>{`C${category}`}</strong>
                  <span>{urgencyOf(category)}</span>
                </label>
              ))}
            </div>
            {errors.categoria && <p id={`${blockId}-category`} className="field-error">{errors.categoria.message}</p>}
          </fieldset>
        )}
        {tipo === 'inicio_atencion' && (
          <Field label="Box" hint="Registra el box observado. No pide una reserva." error={errors.box?.message}>
            {(field) => <input {...field} {...register('box')} autoComplete="off" spellCheck={false} />}
          </Field>
        )}
        <Field label="Fecha y hora del turno" hint="AAAA-MM-DD HH:MM:SS, hora de Santiago." error={errors.fecha?.message}>
          {(field) => <input {...field} {...register('fecha')} autoComplete="off" />}
        </Field>
        <Field label="Identificador del evento" hint="Repetir uno ya usado sirve para probar duplicados." error={errors.evento?.message}>
          {(field) => <input {...field} {...register('evento')} autoComplete="off" spellCheck={false} />}
        </Field>
        {block && <p id={blockId} className="notice">{block}</p>}
        <button type="submit" aria-disabled={Boolean(block) || command.busy} aria-describedby={block ? blockId : undefined}>
          Confirmar {typeInSentence(tipo)}
        </button>
        <CommandStatus command={command} blockId={block && blockId} />
      </form>
      <LastResult outcome={outcome} run={run} repeat={(draft) => load(draft, false)} />
    </>
  )
}

interface LastResultProps {
  outcome: Outcome | undefined
  run: Run
  repeat: (draft: EventDraft) => void
}

function LastResult({ outcome, run, repeat }: LastResultProps) {
  return (
    <section className="panel" aria-label="Último resultado">
      <h3>Último resultado</h3>
      {outcome ? (
        <>
          <p className="result">{resultText(outcome.result, outcome.draft.tipo, outcome.draft.paciente)}</p>
          {outcome.result.reason && <p>Código <code>{outcome.result.reason}</code></p>}
          {outcome.result.outcome === 'accepted' && <Effect eventId={outcome.draft.evento} run={run} />}
          <button type="button" className="secondary" onClick={() => repeat(outcome.draft)}>Cargar de nuevo este evento</button>
        </>
      ) : <p>Todavía no confirmas un evento en este turno.</p>}
    </section>
  )
}

/** What the service shows for the visit after the event: its transition, its wait and its box. */
function Effect({ eventId, run: { history, queue } }: { eventId: string; run: Run }) {
  const transition = history.transitions.find((entry) => entry.correlationId === eventId)
  if (!transition) return null
  const waiting = queue.items.find((visit) => visit.visitId === transition.visitId)
  const care = queue.inCare.find((visit) => visit.visitId === transition.visitId)
  return (
    <>
      <p>{step(transition)}</p>
      {waiting && (
        <Facts
          entries={[
            ['Espera', showDuration(waiting.waitSeconds)],
            ['Objetivo', showDuration(waiting.targetSeconds)],
            ['Exceso', excess(waiting.excessSeconds)],
            ['Box', boxOf(waiting)],
          ]}
        />
      )}
      {care && (
        <Facts entries={[['Espera final', showDuration(care.waitSeconds)], ['Exceso', excess(care.excessSeconds)], ['Box', care.box]]} />
      )}
    </>
  )
}
