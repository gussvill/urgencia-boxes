import { useId, useState } from 'react'
import type { Queue, QueueItem } from '../api/contract'
import { operationsOf } from '../lib/dispatch'
import { priority } from '../lib/labels'
import { showDuration } from '../lib/time'
import { useOpenShift, useShift } from '../state/context'
import { blockOf, reachesAnotherRun } from '../state/shift'
import { useCommand, type Command } from '../state/useCommand'
import { CommandStatus } from './CommandStatus'
import { Facts, WaitBar } from './parts'

/** What this page saw when it asked, so that it can look for the effect of a request without an answer. */
interface Seen {
  runId: string
  revision: number
  known: string[]
  patientId: string | undefined
}

interface NextBoxRequest {
  next: QueueItem | undefined
  /** Why the box cannot be asked for now, or undefined when nothing prevents it. */
  block: string | undefined
  command: Command<Seen>
  /** What became of the last request of this control. */
  requested: string | undefined
  request: () => void
}

/** Why the queue cannot be asked for a box now, as the queue itself says it. */
function stoppedBy(queue: Queue): string | undefined {
  if (queue.paused) return 'Los despachos están en pausa. Reanúdalos en Recuperación antes de pedir otro box.'
  if (queue.circuitOpen) return 'La protección de camas está abierta. Concilia en Recuperación antes de pedir otro box.'
  if (!queue.nextEligibleVisitId) return 'Ninguna visita es elegible para pedir un box ahora.'
  return undefined
}

/** The request of the next box. The service chooses the visit, and the console only names the one that it announced. */
function useNextBox(): NextBoxRequest {
  const shift = useShift()
  const open = useOpenShift()
  const { run } = open
  const { queue } = run
  const [requested, setRequested] = useState<string>()
  const next = queue.items.find((visit) => visit.visitId === queue.nextEligibleVisitId)

  const command = useCommand<Seen, { operationId: string }>({
    send: (seen, key) => shift.startDispatch(seen, key),
    async check(seen) {
      const { run: now, changedElsewhere } = await shift.readAgain()
      if (changedElsewhere) return { finding: reachesAnotherRun }
      const fresh = operationsOf(now).filter(({ operationId }) => !seen.known.includes(operationId))
      if (fresh.length > 0) {
        const names = fresh.map(({ operationId }) => operationId).join(', ')
        return {
          finding: `El servicio registró ${names} desde tu envío. Si es la tuya, da la acción por terminada. Si no, puedes reenviarla: conserva su clave y no se aplicará dos veces.`,
        }
      }
      const moved = now.queue.revision === seen.revision
        ? ''
        : ` La revisión pasó de ${seen.revision} a ${now.queue.revision}: si la solicitud original no llegó, el servicio la rechazará por desactualizada y no reservará nada.`
      return { finding: `El turno no tiene una solicitud nueva.${moved} Puedes reenviar la acción: conserva su clave y no se aplicará dos veces.` }
    },
    onDone({ operationId }, seen) {
      const patient = seen.patientId ?? 'la primera visita elegible'
      setRequested(`La solicitud ${operationId} salió para ${patient}.`)
      shift.announce(`Solicitud ${operationId} enviada para ${patient}.`)
    },
  })
  const block = blockOf(open, 'change', command.busy) ?? stoppedBy(queue)

  function request() {
    if (block || command.busy) return
    setRequested(undefined)
    void command.run({
      runId: queue.runId,
      revision: queue.revision,
      known: operationsOf(run).map(({ operationId }) => operationId),
      patientId: next?.patientId,
    })
  }

  return { next, block, command, requested, request }
}

/** The request next to the table of requests, in the view of beds. */
export function NextBox() {
  const id = useId()
  const { next, block, command, requested, request } = useNextBox()
  return (
    <section className="panel" aria-labelledby={`${id}-title`}>
      <h3 id={`${id}-title`}>Siguiente box</h3>
      <Facts entries={[['Siguiente visita elegible', next ? `${next.patientId}, ${priority(next)}` : 'Ninguna']]} />
      {block && <p id={id} className="notice">{block}</p>}
      <button type="button" aria-disabled={Boolean(block) || command.busy} aria-describedby={block ? id : undefined} onClick={request}>
        Solicitar el siguiente box
      </button>
      <CommandStatus command={command} blockId={block && id} />
      {requested && <p className="result">{`${requested} Su respuesta aparece en la tabla.`}</p>}
    </section>
  )
}

/** Who goes first and why, above the queue. It answers the question of the shift with a single action. */
export function CallNow() {
  const id = useId()
  const { run: { queue } } = useOpenShift()
  const { next, block, command, requested, request } = useNextBox()
  // It stays mounted in an empty queue, because a request without a known result has to outlive the visit that asked for it.
  if (queue.items.length === 0 && command.step.name === 'idle') return null
  return (
    <section className={next ? 'call' : 'call idle'} aria-labelledby={`${id}-title`}>
      <div className="who">
        <h3 id={`${id}-title`}>{next ? <><span>Llamar ahora</span> <strong>{next.patientId}</strong></> : 'Nadie por llamar ahora'}</h3>
        {next && <p>{whyFirst(next)}</p>}
      </div>
      <div className="act">
        {next && <WaitBar visit={next} />}
        {block && <p id={id} className="block">{block}</p>}
        {next && (
          <button type="button" aria-disabled={Boolean(block) || command.busy} aria-describedby={block ? id : undefined} onClick={request}>
            {`Solicitar box para ${next.patientId}`}
          </button>
        )}
        <CommandStatus command={command} blockId={block && id} />
        {requested && <p className="result">{`${requested} Su respuesta aparece en Camas.`}</p>}
      </div>
    </section>
  )
}

/** The data of the service in one sentence. The order is the one of the service, so this does not explain another rule. */
function whyFirst(visit: QueueItem): string {
  const { waitSeconds, targetSeconds, excessSeconds } = visit
  const target = targetSeconds === 0 ? 'Necesita atención inmediata' : `Su objetivo es ${showDuration(targetSeconds)}`
  const late = excessSeconds > 0 && targetSeconds > 0 ? ` y lo superó por ${showDuration(excessSeconds)}` : ''
  return `${priority(visit)}. Lleva ${showDuration(waitSeconds)} en espera. ${target}${late}.`
}
