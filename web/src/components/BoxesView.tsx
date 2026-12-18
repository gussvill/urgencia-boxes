import { useEffect, useId, useState } from 'react'
import type { Dispatch, Queue, SimulationMode } from '../api/contract'
import { operationsOf, rowOf, selectableModes, simulationModes } from '../lib/dispatch'
import { priority } from '../lib/labels'
import { useOpenShift, useShift } from '../state/context'
import { blockOf, reachesAnotherRun } from '../state/shift'
import { useCommand } from '../state/useCommand'
import { CommandStatus } from './CommandStatus'
import { Facts, Field, Table } from './parts'

/** The simulator of beds, the request of the next box and what became of each request. */
export function BoxesView({ active }: { active: boolean }) {
  return (
    <>
      <Simulator />
      <NextBox />
      <Requests active={active} />
    </>
  )
}

function Simulator() {
  const shift = useShift()
  const open = useOpenShift()
  const blockId = useId()
  const current = open.run.queue.simulationMode
  const [mode, setMode] = useState<SimulationMode>(current === 'sealed_absent' ? 'normal' : current)

  const command = useCommand<SimulationMode, { mode: SimulationMode }>({
    send: (wanted, key) => shift.setSimulation(wanted, key),
    async check(wanted) {
      const { run, changedElsewhere } = await shift.readAgain()
      if (changedElsewhere) return { finding: reachesAnotherRun }
      const now = run.queue.simulationMode
      if (now === wanted) return { result: { mode: wanted } }
      return {
        finding: `El simulador sigue en «${simulationModes[now]}». Puedes reenviar la acción: conserva su clave y no se aplicará dos veces.`,
      }
    },
    onDone: ({ mode: applied }) => shift.announce(`Simulador de camas en «${simulationModes[applied]}».`),
  })
  const block = blockOf(open, 'change', command.busy)

  function apply() {
    if (block || command.busy) return
    void command.run(mode)
  }

  return (
    <form className="panel" noValidate onSubmit={(event) => { event.preventDefault(); apply() }}>
      <h3>Simulador de camas</h3>
      <Facts entries={[['Modo actual', simulationModes[current]]]} />
      <Field label="Modo del simulador" hint="Vale para el turno activo. Cambiarlo no pide ningún box.">
        {(field) => (
          <select {...field} value={mode} onChange={(event) => setMode(event.target.value as SimulationMode)}>
            {selectableModes.map((value) => <option key={value} value={value}>{simulationModes[value]}</option>)}
          </select>
        )}
      </Field>
      {block && <p id={blockId} className="notice">{block}</p>}
      <button type="submit" aria-disabled={Boolean(block) || command.busy} aria-describedby={block ? blockId : undefined}>
        Aplicar el modo
      </button>
      <CommandStatus command={command} blockId={block && blockId} />
    </form>
  )
}

/** What this page saw when it asked, so that it can look for the effect of a request without an answer. */
interface Seen {
  runId: string
  revision: number
  known: string[]
  patientId: string | undefined
}

/** Why the queue cannot be asked for a box now, as the queue itself says it. */
function stoppedBy(queue: Queue): string | undefined {
  if (queue.paused) return 'Los despachos están en pausa. Reanúdalos en Recuperación antes de pedir otro box.'
  if (queue.circuitOpen) return 'La protección de camas está abierta. Concilia en Recuperación antes de pedir otro box.'
  if (!queue.nextEligibleVisitId) return 'Ninguna visita es elegible para pedir un box ahora.'
  return undefined
}

function NextBox() {
  const shift = useShift()
  const open = useOpenShift()
  const blockId = useId()
  const { run } = open
  const { queue } = run
  const [requested, setRequested] = useState<{ operationId: string; patientId: string | undefined }>()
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
      setRequested({ operationId, patientId: seen.patientId })
      shift.announce(`Solicitud ${operationId} enviada para ${seen.patientId ?? 'la primera visita elegible'}.`)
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

  return (
    <section className="panel" aria-labelledby={`${blockId}-title`}>
      <h3 id={`${blockId}-title`}>Siguiente box</h3>
      <Facts entries={[['Siguiente visita elegible', next ? `${next.patientId}, ${priority(next)}` : 'Ninguna']]} />
      {block && <p id={blockId} className="notice">{block}</p>}
      <button type="button" aria-disabled={Boolean(block) || command.busy} aria-describedby={block ? blockId : undefined} onClick={request}>
        Solicitar el siguiente box
      </button>
      <CommandStatus command={command} blockId={block && blockId} />
      {requested && (
        <p className="result">
          {`La solicitud ${requested.operationId} salió para ${requested.patientId ?? 'la primera visita elegible'}. Su respuesta aparece en la tabla.`}
        </p>
      )}
    </section>
  )
}

/** The table of requests. It reads each one only while the person looks at it, once per revision. */
function Requests({ active }: { active: boolean }) {
  const shift = useShift()
  const { run } = useOpenShift()
  const known = operationsOf(run)
  const wanted = known.map(({ operationId }) => operationId).join(' ')
  const { revision } = run.queue
  const [read, setRead] = useState<Record<string, Dispatch>>({})

  useEffect(() => {
    if (!active || !wanted) return
    let current = true
    void Promise.all(wanted.split(' ').map((id) => shift.readDispatch(id).catch(() => undefined))).then((found) => {
      if (!current) return
      setRead(Object.fromEntries(found.filter((dispatch): dispatch is Dispatch => dispatch !== undefined).map((dispatch) => [dispatch.operationId, dispatch] as const)))
    })
    return () => { current = false }
  }, [shift, active, wanted, revision])

  if (known.length === 0) return <section className="panel"><p>El turno no tiene solicitudes de box.</p></section>
  return (
    <section className="panel">
      <Table name="Solicitudes de box" headings={['Solicitud', 'Visita', 'Intentos', 'Respuesta', 'Titular o pendiente', 'Aviso']}>
        {known.map((operation) => {
          const row = rowOf(operation, run.queue, run.alerts, read[operation.operationId])
          return (
            <tr key={row.operationId}>
              <td>{row.operationId}</td>
              <td>{row.patientId}</td>
              <td>{row.attempts}</td>
              <td>{row.answer}</td>
              <td>{row.holder}</td>
              <td>{row.notice}</td>
            </tr>
          )
        })}
      </Table>
    </section>
  )
}
