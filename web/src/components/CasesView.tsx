import { useEffect, useId, useRef, useState } from 'react'
import type { ServiceFailure } from '../api/client'
import type { Evidence } from '../api/contract'
import { alertText, boxOf, priority } from '../lib/labels'
import { showInstant } from '../lib/time'
import { useOpenShift, useShift } from '../state/context'
import { cases, inputOf, type CaseId, type Execution } from '../state/cases'
import { blockOf, checkRun, failureOf } from '../state/shift'
import { useCommand } from '../state/useCommand'
import { CommandStatus } from './CommandStatus'
import { Confirmation, Facts, Table } from './parts'

const results: Record<Evidence['status'], string> = {
  passed: 'Aprobado',
  failed: 'No aprobado',
  processing: 'En proceso',
  blocked: 'Bloqueado',
}

const checkNames: Record<string, string> = {
  order: 'Orden de la cola',
  categories: 'Categorías',
  patientId: 'Paciente que sube',
  category: 'Categoría actual',
  originalCategory: 'Categoría original',
  waitSeconds: 'Espera en segundos',
  escalations: 'Escaladas',
  reason: 'Causa de la escalada',
  duplicates: 'Duplicados',
  visits: 'Visitas',
  transitions: 'Transiciones',
  overdueAlerts: 'Alertas de exceso',
  rejected: 'Rechazados',
  waitingTriage: 'Esperando triage',
  attempts: 'Intentos',
  retries: 'Reintentos',
  distinctKeys: 'Claves distintas',
  reservations: 'Reservas',
  pendingAlerts: 'Alertas de box pendiente',
  status: 'Estado del box',
  resolution: 'Resolución',
  visible: 'Visita visible',
  alerts: 'Alertas de saturación',
}

const nameOf = (name: string) => (checkNames[name] ? `${checkNames[name]} (${name})` : name)

/** The cases of the criteria, each in a run of its own, and the evidence that the service keeps of every execution. */
export function CasesView() {
  const shift = useShift()
  const open = useOpenShift()
  const blockId = useId()
  const trigger = useRef<HTMLButtonElement>(null)
  const [executions, setExecutions] = useState<Execution[]>(shift.executions)
  const [chosen, setChosen] = useState<CaseId>('CA1')
  const [shown, setShown] = useState<number | undefined>(() => executions.at(-1)?.number)
  const [asking, setAsking] = useState(false)

  const command = useCommand<CaseId, void>({
    send: (caseId, key) => shift.runCase(caseId, key),
    check: () => checkRun(shift),
    onDone(_, caseId) {
      const all = shift.executions()
      setExecutions(all)
      setShown(all.at(-1)?.number)
      shift.announce(`${caseId} se ejecutó en un turno nuevo. Su evidencia está en este panel.`)
    },
  })
  const block = blockOf(open, 'open', command.busy)
  const stopped = Boolean(block) || command.busy

  function leave() {
    setAsking(false)
    trigger.current?.focus()
  }

  const execution = executions.find(({ number }) => number === shown)
  return (
    <>
      <form
        className="panel"
        noValidate
        onSubmit={(event) => {
          event.preventDefault()
          if (!stopped) setAsking(true)
        }}
      >
        <fieldset>
          <legend>Caso</legend>
          {cases.map(({ id, title, input }) => (
            <div key={id} className="choice">
              <input
                type="radio"
                id={`${blockId}-${id}`}
                name={blockId}
                checked={chosen === id}
                aria-describedby={`${blockId}-${id}-input`}
                onChange={() => setChosen(id)}
              />
              <div>
                <label htmlFor={`${blockId}-${id}`}>{title}</label>
                <p id={`${blockId}-${id}-input`} className="hint">{input}</p>
              </div>
            </div>
          ))}
        </fieldset>
        {block && <p id={blockId} className="notice">{block}</p>}
        <button ref={trigger} type="submit" aria-disabled={stopped} aria-describedby={block ? blockId : undefined}>
          Ejecutar el caso elegido
        </button>
        {asking && (
          <Confirmation
            title={`Confirmar la ejecución de ${chosen}`}
            accept="Ejecutar y dejar este turno"
            onAccept={() => {
              leave()
              if (!stopped) void command.run(chosen)
            }}
            onLeave={leave}
          />
        )}
        {/* The repetition returns the run that the case opened, or opens one, as the check says. As in the other openings, another active run does not stop it. */}
        <CommandStatus command={command} />
      </form>
      <Executions executions={executions} shown={shown} show={setShown} />
      {execution ? <Result key={execution.runId} execution={execution} /> : <p>Todavía no ejecutaste ningún caso en esta pestaña.</p>}
    </>
  )
}

/** The executions of this tab, and their comparison once the person asks for it. */
function Executions({ executions, shown, show }: { executions: Execution[]; shown: number | undefined; show: (number: number) => void }) {
  const shift = useShift()
  const [compared, setCompared] = useState<{ execution: Execution; evidence: Evidence | undefined }[]>()

  async function compare() {
    const found = await Promise.all(
      executions.map(async (execution) => ({ execution, evidence: await shift.readEvidenceOf(execution.runId).catch(() => undefined) })),
    )
    setCompared(found)
    shift.announce(`Comparación lista: ${found.length} ejecuciones.`)
  }

  if (executions.length === 0) return null
  return (
    <section className="panel" aria-label="Ejecuciones de esta pestaña">
      <Table name="Ejecuciones de esta pestaña" headings={['N.º', 'Caso', 'Turno', 'Evidencia']}>
        {executions.map(({ number, caseId, runId }) => (
          <tr key={runId}>
            <td>{number}</td>
            <td>{caseId}</td>
            <td>{runId}</td>
            <td>
              <button type="button" className="secondary" aria-pressed={shown === number} onClick={() => show(number)}>
                {`Ver la ejecución ${number}`}
              </button>
            </td>
          </tr>
        ))}
      </Table>
      <button type="button" className="secondary" onClick={() => void compare()}>Comparar ejecuciones</button>
      {compared && (
        <Table name="Comparación de ejecuciones" headings={['N.º', 'Caso', 'Turno', 'Resultado', 'Comprobaciones correctas', 'Diferencias']}>
          {compared.map(({ execution, evidence }) => {
            const checks = evidence?.checks
            return (
              <tr key={execution.runId}>
                <td>{execution.number}</td>
                <td>{execution.caseId}</td>
                <td>{execution.runId}</td>
                <td>{evidence ? results[evidence.status] : 'Sin lectura'}</td>
                <td>{checks ? `${checks.filter(({ passed }) => passed).length} de ${checks.length}` : 'Sin comprobaciones'}</td>
                <td>{checks?.filter(({ passed }) => !passed).map(({ name }) => nameOf(name)).join(', ') || 'Ninguna'}</td>
              </tr>
            )
          })}
        </Table>
      )}
    </section>
  )
}

/** The evidence of one run, read again each time the active run moves. Another run keeps the one it had. */
function useEvidence(runId: string): { reading: { evidence: Evidence } | { failure: ServiceFailure } | undefined; again: () => void } {
  const shift = useShift()
  const { run } = useOpenShift()
  const revision = run.runId === runId ? run.queue.revision : -1
  const [reading, setReading] = useState<{ evidence: Evidence } | { failure: ServiceFailure }>()
  const [times, setTimes] = useState(0)
  useEffect(() => {
    let current = true
    shift.readEvidenceOf(runId).then(
      (evidence) => { if (current) setReading({ evidence }) },
      (reason: unknown) => { if (current) setReading({ failure: failureOf(reason) }) },
    )
    return () => { current = false }
  }, [shift, runId, revision, times])
  return { reading, again: () => setTimes((count) => count + 1) }
}

function Result({ execution }: { execution: Execution }) {
  const { run } = useOpenShift()
  const { reading, again } = useEvidence(execution.runId)
  const title = `Evidencia de ${execution.caseId}, ejecución ${execution.number}`
  const active = run.runId === execution.runId
  return (
    <section className="panel" aria-label={title}>
      <h3>{title}</h3>
      <p>{active ? 'Este es el turno activo.' : 'Este turno ya no es el activo. La evidencia es la que el servicio guardó.'}</p>
      {!reading && <p className="notice">Leyendo la evidencia del servicio.</p>}
      {reading && 'failure' in reading && (
        <p className="notice warning">{`El servicio no entregó la evidencia de esta ejecución (${reading.failure.code}). Vuelve a pedirla.`}</p>
      )}
      {reading && 'evidence' in reading && <EvidenceSheet execution={execution} evidence={reading.evidence} />}
      <div className="actions">
        <button type="button" className="secondary" onClick={again}>Actualizar la evidencia</button>
        {reading && 'evidence' in reading && (
          <a
            className="button secondary"
            download={`evidencia-${execution.caseId}-ejecucion-${execution.number}.json`}
            href={`data:application/json;charset=utf-8,${encodeURIComponent(exported(execution, reading.evidence))}`}
          >
            Exportar la evidencia
          </a>
        )}
      </div>
    </section>
  )
}

/** What leaves the page: the case, its input and the evidence as the service gave it. No credential is part of it. */
const exported = (execution: Execution, evidence: Evidence): string =>
  JSON.stringify({ caseId: execution.caseId, execution: execution.number, input: inputOf(execution.caseId), evidence }, null, 2)

function EvidenceSheet({ execution, evidence }: { execution: Execution; evidence: Evidence }) {
  const { queue, alerts, history, checks = [] } = evidence
  const different = checks.filter(({ passed }) => !passed)
  return (
    <>
      <Facts
        entries={[
          ['Caso', execution.caseId],
          ['Turno', evidence.runId],
          ['Revisión', evidence.revision],
          ['Resultado', results[evidence.status]],
          ['Motivo', evidence.reason],
        ]}
      />
      {evidence.status === 'processing' && <p className="notice">El servicio todavía no tiene el resultado de este caso.</p>}
      <h4>Entrada</h4>
      <p>{inputOf(execution.caseId)}</p>
      {queue && alerts && history && (
        <Facts
          entries={[
            ['Visitas en la cola', queue.items.length],
            ['Alertas', alerts.items.length],
            ['Transiciones', history.transitions.length],
            ['Intentos de reserva', history.metrics.attempts],
            ['Reintentos', history.metrics.retries],
          ]}
        />
      )}
      {checks.length > 0 && (
        <Table name="Esperado y observado" headings={['Comprobación', 'Esperado', 'Observado', 'Coincide']}>
          {checks.map(({ name, expected, observed, passed }) => (
            <tr key={name}>
              <td>{nameOf(name)}</td>
              <td>{expected}</td>
              <td>{observed}</td>
              <td>{passed ? 'Sí' : 'No'}</td>
            </tr>
          ))}
        </Table>
      )}
      <h4>Diferencias</h4>
      {evidence.status === 'blocked' || evidence.status === 'processing' ? (
        <p>{evidence.reason ?? 'Todavía no hay comprobaciones que comparar.'}</p>
      ) : different.length === 0 ? <p>Sin diferencias: lo observado coincide con lo esperado.</p> : (
        <ul>
          {different.map(({ name, expected, observed }) => (
            <li key={name}>{`${nameOf(name)}: esperaba ${expected} y observó ${observed}.`}</li>
          ))}
        </ul>
      )}
      {queue && queue.items.length > 0 && (
        <Table name="Cola de la ejecución" headings={['N.º', 'Paciente', 'Categoría', 'Box']}>
          {queue.items.map((visit, index) => (
            <tr key={visit.visitId}>
              <td>{index + 1}</td>
              <td>{visit.patientId}</td>
              <td>{priority(visit)}</td>
              <td>{boxOf(visit)}</td>
            </tr>
          ))}
        </Table>
      )}
      {alerts && alerts.items.length > 0 && (
        <>
          <h4 id={`${execution.runId}-alerts`}>Alertas de la ejecución</h4>
          <ol aria-labelledby={`${execution.runId}-alerts`}>
            {alerts.items.map((alert) => <li key={alertText(alert)}>{alertText(alert)}</li>)}
          </ol>
        </>
      )}
      {queue && <p className="hint">{`Hora simulada del turno ${showInstant(queue.simulatedAt)}.`}</p>}
    </>
  )
}
