import { useId, useRef, useState } from 'react'
import type { Operations, Queue } from '../api/contract'
import { rowOf } from '../lib/dispatch'
import { useOpenShift, useShift } from '../state/context'
import { blockOf, failureOf, reachesAnotherRun } from '../state/shift'
import { useCommand } from '../state/useCommand'
import { CommandStatus } from './CommandStatus'
import { Confirmation, Facts, Table } from './parts'

type Control = Operations['controlDispatch']['body']['action']
type Answer = Operations['controlDispatch']['response']

/** What the person asks and what this page saw when it asked. */
interface Request {
  action: Control
  before: Seen
}

interface Seen {
  paused: boolean
  circuitOpen: boolean
  offline: boolean
}

const seenIn = ({ paused, circuitOpen, simulationMode }: Queue): Seen => ({ paused, circuitOpen, offline: simulationMode === 'offline' })

const buttons: { action: Exclude<Control, 'reauthorize'>; label: string; about: string }[] = [
  { action: 'outage', label: 'Activar la caída', about: 'Simula que Camas no responde. No pausa los despachos.' },
  { action: 'pause', label: 'Pausar despachos', about: 'No admite solicitudes nuevas. No toca la caída ni la protección.' },
  {
    action: 'restore',
    label: 'Restaurar el servicio',
    about: 'Termina la caída que activó «Activar la caída». No cambia el modo «Sin conexión» del simulador, que se elige en Boxes, en «Solicitudes». No cierra la protección ni reanuda.',
  },
  { action: 'reconcile', label: 'Conciliar', about: 'Consulta las dudas o hace la sonda de la protección. No envía nada ni reanuda.' },
  { action: 'resume', label: 'Reanudar despachos', about: 'Levanta la pausa. Pide confirmación y no desbloquea las dudas.' },
]

/**
 * The result of an action, in the words of the person. The pause and the protection are never told as one. Restoring
 * does nothing unless the outage came from «Activar la caída», so it is told from what the page saw before sending and
 * what it reads now: an outage that stays was not restored, and one that cannot be read is not told either way.
 */
function resultOf(action: Control, answer: Answer | undefined, before: Seen, now: Seen | undefined): string {
  if (!answer) return 'La sonda de camas falló. La protección sigue abierta: espera 30 s reales y concilia con una acción nueva.'
  const pause = `La pausa ${answer.paused ? 'sigue activa' : 'no está activa'}.`
  if (action === 'outage') return `Caída simulada activa. ${pause}`
  if (action === 'pause') return 'Despachos en pausa. La caída y la protección no cambiaron.'
  if (action === 'restore') {
    if (!now) {
      return `El servicio respondió, pero la consola no pudo leer el estado de Camas después de restaurar. Revisa la caída simulada cuando vuelva la conexión. ${pause}`
    }
    if (now.offline) {
      return `Camas sigue sin conexión. Esa caída viene del modo del simulador y restaurar el servicio no la termina: cambia el modo en Boxes, en «Solicitudes». ${pause}`
    }
    if (!before.offline) return `No había una caída simulada que terminar. Camas no cambió. ${pause}`
    return `Servicio restablecido. La protección no se cierra por restaurar. ${pause}`
  }
  if (action === 'resume') return 'Despachos reanudados para las visitas elegibles. Las dudas siguen bloqueadas y nada se duplica.'
  return answer.probePerformed
    ? `Camas respondió a la sonda y la protección puede cerrarse. ${pause} La reanudación sigue siendo explícita.`
    : `Conciliación hecha sin sonda. ${pause}`
}

/** The finding of a check: what the page sees now, next to what it saw when the action left. */
function findingOf(before: Seen, now: Seen): string {
  const state = `Pausa ${now.paused ? 'activa' : 'no activa'}, protección ${now.circuitOpen ? 'abierta' : 'cerrada'}, caída simulada ${now.offline ? 'activa' : 'no activa'}.`
  const changed = before.paused !== now.paused || before.circuitOpen !== now.circuitOpen || before.offline !== now.offline
  return changed
    ? `${state} Algo cambió desde tu envío. Si fue tu acción, dala por terminada.`
    : `${state} Nada cambió desde tu envío. Puedes reenviar la acción: conserva su clave y no se aplicará dos veces.`
}

/** The outage, the pause and the protection of beds, each with its own indicator and its own action. */
export function RecoveryView() {
  const shift = useShift()
  const open = useOpenShift()
  const blockId = useId()
  const trigger = useRef<HTMLButtonElement>(null)
  const [asking, setAsking] = useState(false)
  const [told, setTold] = useState<string>()
  const { run } = open
  const { queue } = run

  const command = useCommand<Request, Answer | undefined>({
    async send({ action }, key) {
      try {
        return await shift.control(action, key)
      } catch (reason) {
        const failure = failureOf(reason)
        // The probe failed and the service reopened the protection, so the page shows it as it is now.
        if (failure.code !== 'probe_failed') throw failure
        await shift.refresh()
        return undefined
      }
    },
    async check({ before }) {
      const { run: now, changedElsewhere } = await shift.readAgain()
      if (changedElsewhere) return { finding: reachesAnotherRun }
      return { finding: findingOf(before, seenIn(now.queue)) }
    },
    onDone(answer, { action, before }) {
      // The action read the queue again before it ended. Without that reading the snapshot is not what the service says now.
      const { state } = shift.getSnapshot()
      const text = resultOf(action, answer, before, state.phase === 'open' && !state.lost ? seenIn(state.run.queue) : undefined)
      setTold(text)
      shift.announce(`Recuperación: ${text}`)
    },
    onRefused: () => setTold(undefined),
  })
  const block = blockOf(open, 'change', command.busy)
  const stopped = Boolean(block) || command.busy

  function send(action: Control) {
    if (stopped) return
    setTold(undefined)
    void command.run({ action, before: seenIn(queue) })
  }

  /** Resuming asks first: it is the one action that lets orders go out again. */
  function press(action: Control) {
    if (action !== 'resume') return send(action)
    if (!stopped) setAsking(!asking)
  }

  function leave() {
    setAsking(false)
    trigger.current?.focus()
  }

  const retained = queue.pendingOperations.filter((operation) => operation.blockedReason || operation.resolution === 'uncertain')
  return (
    <>
      <section className="panel" aria-labelledby={`${blockId}-state`}>
        <h3 id={`${blockId}-state`}>Estado de la recuperación</h3>
        <Facts
          entries={[
            ['Caída simulada de Camas', queue.simulationMode === 'offline' ? 'Activa' : 'No activa'],
            ['Pausa de despachos', queue.paused ? 'Activa' : 'No activa'],
            ['Protección de camas', queue.circuitOpen ? 'Abierta' : 'Cerrada'],
            ['Solicitudes con retención o duda', retained.length],
          ]}
        />
        <p>{recoveryText(queue, retained.length)}</p>
      </section>
      <section className="panel" aria-labelledby={`${blockId}-actions`}>
        <h3 id={`${blockId}-actions`}>Acciones</h3>
        {block && <p id={blockId} className="notice">{block}</p>}
        <ul className="cards">
          {buttons.map(({ action, label, about }) => (
            <li key={action}>
              <button
                ref={action === 'resume' ? trigger : undefined}
                type="button"
                aria-disabled={stopped}
                aria-describedby={block ? blockId : undefined}
                aria-expanded={action === 'resume' ? asking : undefined}
                onClick={() => press(action)}
              >
                {label}
              </button>
              <span className="hint">{about}</span>
            </li>
          ))}
        </ul>
        {asking && (
          <Confirmation
            title="Confirmar la reanudación"
            accept="Reanudar los despachos"
            statement="Reanudar levanta la pausa para las visitas elegibles, en el orden de la cola. Las solicitudes con duda siguen bloqueadas y no se asigna ningún box de nuevo."
            onAccept={() => {
              leave()
              send('resume')
            }}
            onLeave={leave}
          />
        )}
        <CommandStatus command={command} blockId={block && blockId} />
        {told && <p className="result">{told}</p>}
      </section>
      <section className="panel">
        {retained.length === 0 ? <p>Ninguna solicitud está retenida ni con duda.</p> : (
          <Table name="Solicitudes retenidas o inciertas" headings={['Solicitud', 'Visita', 'Intentos', 'Respuesta', 'Aviso']}>
            {retained.map((operation) => {
              const row = rowOf({ operationId: operation.operationId, patientId: operation.patientId }, queue, run.alerts, undefined)
              return (
                <tr key={row.operationId}>
                  <td>{row.operationId}</td>
                  <td>{row.patientId}</td>
                  <td>{row.attempts}</td>
                  <td>{row.answer}</td>
                  <td>{row.notice}</td>
                </tr>
              )
            })}
          </Table>
        )}
      </section>
    </>
  )
}

/** What is left to do, as the three indicators say it. */
function recoveryText(queue: Queue, retained: number): string {
  if (queue.circuitOpen) return 'La protección sigue abierta. Concilia para probar a Camas: la pausa no cambia por ello.'
  if (queue.paused && retained > 0) return 'La protección está cerrada. La pausa sigue activa y las solicitudes con duda siguen bloqueadas: reanuda de forma explícita.'
  if (queue.paused) return 'La protección está cerrada. La pausa sigue activa: reanuda de forma explícita.'
  if (retained > 0) return 'Hay solicitudes retenidas o con duda. Concilia: nada se reasigna mientras persista la duda.'
  return 'No hay nada que recuperar.'
}
