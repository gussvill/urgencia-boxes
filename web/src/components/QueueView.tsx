import { useEffect, useRef, useState } from 'react'
import type { InCare, QueueItem, WaitingTriage } from '../api/contract'
import type { EventDraft } from '../lib/eventDraft'
import { boxOf, excess, priority, typeInSentence, type EventType } from '../lib/labels'
import { showDuration, showInstant } from '../lib/time'
import { useOpenShift } from '../state/context'
import { Facts, Field, Table } from './parts'

/** Takes known data to the form of events. It sends nothing. */
export type Prepare = (tipo: EventType, values: Partial<EventDraft>) => void

const filters: Record<string, { label: string; shows: (visit: QueueItem) => boolean }> = {
  all: { label: 'Todas las visitas', shows: () => true },
  excess: { label: 'Con exceso', shows: (visit) => visit.excessSeconds > 0 },
  within: { label: 'Dentro del objetivo', shows: (visit) => visit.excessSeconds === 0 },
  raised: { label: 'Escaladas', shows: (visit) => visit.escalated },
}

const rowOf = (visitId: string) => document.getElementById(`visit-${visitId}`)
const isNarrow = () => globalThis.matchMedia?.('(max-width: 60rem)').matches ?? false

export function QueueView({ prepare, goToHeading }: { prepare: Prepare; goToHeading: () => void }) {
  const { run: { queue } } = useOpenShift()
  const { items, waitingTriage, inCare, mode } = queue
  const [filter, setFilter] = useState('all')
  const [selected, setSelected] = useState<QueueItem>()
  const [gone, setGone] = useState<string>()
  const focused = useRef<QueueItem>(undefined)

  // The position is the one of the whole queue: a filter hides visits, it does not number them again.
  const numbered = items.map((visit, index) => ({ visit, position: index + 1 }))
  const visible = numbered.filter(({ visit }) => filters[filter]?.shows(visit))
  const detail = items.find((visit) => visit.visitId === selected?.visitId)

  useEffect(() => {
    const isWaiting = (visit: QueueItem) => items.some(({ visitId }) => visitId === visit.visitId)
    const { current } = focused
    if (current && !rowOf(current.visitId)) {
      focused.current = undefined
      goToHeading()
      if (!isWaiting(current)) setGone(current.patientId)
    }
    if (selected && !isWaiting(selected)) {
      setSelected(undefined)
      setGone(selected.patientId)
    }
  }, [items, selected, goToHeading])

  const prepareLive = mode === 'live' ? prepare : undefined
  return (
    <>
      {gone && <p className="notice">{`${gone} ya no está en la cola.`}</p>}
      <div className="toolbar">
        <Field label="Mostrar">
          {(field) => (
            <select {...field} value={filter} onChange={(event) => setFilter(event.target.value)}>
              {Object.entries(filters).map(([name, { label }]) => <option key={name} value={name}>{label}</option>)}
            </select>
          )}
        </Field>
        <p>{items.length === 1 ? '1 visita en espera en todo el turno' : `${items.length} visitas en espera en todo el turno`}</p>
      </div>
      <div className="queue">
        <div>
          <Table name="Cola de espera" headings={['N.º', 'Paciente', 'Prioridad', 'Espera', 'Objetivo', 'Exceso', 'Box', 'Llamado']}>
            {visible.map(({ visit, position }) => (
              <tr key={visit.visitId} className={visit.excessSeconds > 0 ? 'over' : undefined}>
                <td>{position}</td>
                <td>
                  <button
                    type="button"
                    id={`visit-${visit.visitId}`}
                    className="link"
                    aria-pressed={visit.visitId === selected?.visitId}
                    onFocus={() => { focused.current = visit }}
                    onBlur={() => { focused.current = undefined }}
                    onClick={() => {
                      setSelected(visit)
                      setGone(undefined)
                    }}
                  >
                    {visit.patientId}
                  </button>
                </td>
                <td>{priority(visit)}</td>
                <td>{showDuration(visit.waitSeconds)}</td>
                <td>{showDuration(visit.targetSeconds)}</td>
                <td>{excess(visit.excessSeconds)}</td>
                <td>{boxOf(visit)}</td>
                <td>{visit.visitId === queue.nextEligibleVisitId ? 'Siguiente elegible' : ''}</td>
              </tr>
            ))}
          </Table>
          {items.length === 0 && <p>La cola está vacía.</p>}
          {items.length > 0 && visible.length === 0 && <p>Ninguna visita coincide con el filtro.</p>}
        </div>
        {detail && <VisitDetail key={detail.visitId} visit={detail} prepare={prepareLive} close={() => setSelected(undefined)} />}
      </div>
      <WaitingForTriage visits={waitingTriage} prepare={prepareLive} />
      <Care visits={inCare} prepare={prepareLive} />
    </>
  )
}

function VisitDetail({ visit, prepare, close }: { visit: QueueItem; prepare: Prepare | undefined; close: () => void }) {
  const heading = useRef<HTMLHeadingElement>(null)
  // On a narrow screen the detail is below the queue, so the keyboard and the reader go there.
  useEffect(() => {
    if (isNarrow()) heading.current?.focus()
  }, [])
  const name = `Detalle de ${visit.patientId}`
  return (
    <section className="panel" aria-label={name}>
      <h3 ref={heading} tabIndex={-1}>{name}</h3>
      <Facts
        entries={[
          ['Categoría original', `C${visit.originalCategory}`],
          ['Categoría efectiva', `C${visit.category}`],
          ['Espera', showDuration(visit.waitSeconds)],
          ['Objetivo', showDuration(visit.targetSeconds)],
          ['Exceso', excess(visit.excessSeconds)],
          ['Triage', showInstant(visit.triageAt)],
          ['Ascenso detectado', visit.escalatedAt && showInstant(visit.escalatedAt)],
          ['Box', boxOf(visit)],
        ]}
      />
      {visit.escalated && <p className="reason">{visit.reason ?? visit.escalationReason}</p>}
      <div className="actions">
        {prepare && (
          <button type="button" onClick={() => prepare('inicio_atencion', { paciente: visit.patientId })}>Preparar inicio de atención</button>
        )}
        <button type="button" className="secondary" onClick={() => rowOf(visit.visitId)?.focus()}>Volver a la fila</button>
        <button
          type="button"
          className="secondary"
          onClick={() => {
            rowOf(visit.visitId)?.focus()
            close()
          }}
        >
          Cerrar el detalle
        </button>
      </div>
    </section>
  )
}

function WaitingForTriage({ visits, prepare }: { visits: WaitingTriage[]; prepare: Prepare | undefined }) {
  return (
    <section className="panel">
      <h3 id="waiting-triage">Esperando triage</h3>
      {visits.length === 0 ? <p>Nadie espera triage.</p> : (
        <ul className="cards" aria-labelledby="waiting-triage">
          {visits.map(({ visitId, patientId, arrivedAt }) => (
            <li key={visitId}>
              <strong>{patientId}</strong>
              <span>Llegada {showInstant(arrivedAt)}</span>
              {prepare && (
                <button
                  type="button"
                  className="secondary"
                  aria-label={`Preparar triage de ${patientId}`}
                  onClick={() => prepare('triage', { paciente: patientId })}
                >
                  Preparar triage
                </button>
              )}
            </li>
          ))}
        </ul>
      )}
    </section>
  )
}

const closings = ['alta', 'hospitalizacion'] as const

function Care({ visits, prepare }: { visits: InCare[]; prepare: Prepare | undefined }) {
  return (
    <section className="panel">
      <h3>Atenciones en curso</h3>
      {visits.length === 0 ? <p>No hay atenciones en curso.</p> : (
        <Table name="En atención" headings={['Paciente', 'Prioridad', 'Espera final', 'Exceso', 'Box', 'Inicio', 'Cierre']}>
          {visits.map((visit) => (
            <tr key={visit.visitId}>
              <td>{visit.patientId}</td>
              <td>{priority(visit)}</td>
              <td>{showDuration(visit.waitSeconds)}</td>
              <td>{excess(visit.excessSeconds)}</td>
              <td>{visit.conflict ? `${visit.box}, en conflicto` : visit.box}</td>
              <td>{showInstant(visit.startedAt)}</td>
              <td>
                <div className="actions">
                  {prepare && closings.map((closing) => (
                    <button
                      key={closing}
                      type="button"
                      className="secondary"
                      aria-label={`Preparar ${typeInSentence(closing)} de ${visit.patientId}`}
                      onClick={() => prepare(closing, { paciente: visit.patientId })}
                    >
                      Preparar {typeInSentence(closing)}
                    </button>
                  ))}
                </div>
              </td>
            </tr>
          ))}
        </Table>
      )}
    </section>
  )
}
