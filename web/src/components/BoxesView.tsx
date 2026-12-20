import { useEffect, useId, useState } from 'react'
import type { Dispatch, InCare, SimulationMode } from '../api/contract'
import { typeInSentence } from '../lib/labels'
import { showDuration, showTime } from '../lib/time'
import { operationsOf, rowOf, selectableModes, simulationModes } from '../lib/dispatch'
import { useOpenShift, useShift } from '../state/context'
import { blockOf, reachesAnotherRun } from '../state/shift'
import { useCommand } from '../state/useCommand'
import { CommandStatus } from './CommandStatus'
import { Icon } from './Icon'
import { NextBox } from './NextBox'
import { Category, Facts, Field, Table } from './parts'
import type { Prepare } from './QueueView'

/** The boxes that the shift knows: the ones with a person in care and the ones that wait for theirs. */
export function InUse({ prepare }: { prepare: Prepare }) {
  const { run: { queue: { items, inCare, simulatedAt, mode } } } = useOpenShift()
  const reserved = items.filter((visit) => visit.boxStatus === 'reserved')
  const isLive = mode === 'live'
  return (
    <>
      {inCare.length === 0 ? <p className="nobody">No hay atenciones en curso.</p> : (
        <ul className="slots" aria-label="En atención">
          {inCare.map((visit) => <Occupied key={visit.visitId} visit={visit} now={simulatedAt} prepare={isLive ? prepare : undefined} />)}
        </ul>
      )}
      {reserved.length > 0 && (
        <ul className="slots" aria-label="Reservados">
          {reserved.map(({ visitId, patientId, category, box }) => (
            <li key={visitId}>
              <header><strong>{box ?? 'Box'}</strong> <span className="pill">Reservado</span></header>
              <p className="who">{patientId} <Category value={category} /></p>
              <p>Aún en espera</p>
              {isLive && (
                <button type="button" aria-label={`Preparar inicio de atención de ${patientId}`} onClick={() => prepare('inicio_atencion', { paciente: patientId, box: box ?? '' })}>
                  Preparar inicio de atención
                </button>
              )}
            </li>
          ))}
        </ul>
      )}
    </>
  )
}

const closings = ['alta', 'hospitalizacion'] as const

function Occupied({ visit, now, prepare }: { visit: InCare; now: string; prepare: Prepare | undefined }) {
  const { patientId, category, originalCategory, escalated, box, conflict, startedAt, waitSeconds, excessSeconds } = visit
  return (
    <li>
      <header><strong><Icon name="occupied" className={`icon occupied-bed c${category}`} />{box}</strong> {conflict && <span className="pill bad">En conflicto</span>}</header>
      <p className="who">{patientId} <Category value={category} /> {escalated && <span>{`desde C${originalCategory}`}</span>}</p>
      <Facts
        entries={[
          ['Inicio', showTime(startedAt, now)],
          ['Esperó', showDuration(waitSeconds)],
          ['Exceso', excessSeconds > 0 ? `+${showDuration(excessSeconds)}` : 'Ninguno'],
        ]}
      />
      {prepare && (
        <div className="actions">
          {closings.map((closing) => (
            <button
              key={closing}
              type="button"
              className="secondary"
              aria-label={`Preparar ${typeInSentence(closing)} de ${patientId}`}
              onClick={() => prepare(closing, { paciente: patientId })}
            >
              Preparar {typeInSentence(closing)}
            </button>
          ))}
        </div>
      )}
    </li>
  )
}

/** The request of the next box, the simulator that answers it and what became of each request. */
export function RequestsView({ active }: { active: boolean }) {
  return (
    <>
      <div className="columns">
        <NextBox />
        <Simulator />
      </div>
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
