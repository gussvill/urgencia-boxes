import { useEffect, useLayoutEffect, useRef, useState, type KeyboardEvent, type ReactNode } from 'react'
import type { InCare, QueueItem, WaitingTriage } from '../api/contract'
import type { EventDraft } from '../lib/eventDraft'
import { boxOf, excess, priority, typeInSentence, type EventType } from '../lib/labels'
import { showDuration, showInstant } from '../lib/time'
import { useOpenShift } from '../state/context'
import { CallNow } from './NextBox'
import { Facts, Table, WaitBar } from './parts'
import type { Scenario } from './ShiftHeader'

/** Takes known data to the form of events. It sends nothing. */
export type Prepare = (tipo: EventType, values: Partial<EventDraft>) => void

const filters: Record<string, { label: string; shows: (visit: QueueItem) => boolean }> = {
  all: { label: 'Todas', shows: () => true },
  excess: { label: 'Con exceso', shows: (visit) => visit.excessSeconds > 0 },
  within: { label: 'Dentro del objetivo', shows: (visit) => visit.excessSeconds === 0 },
  raised: { label: 'Escaladas', shows: (visit) => visit.escalated },
}

/** The field that Control + K reaches from any view. */
export const searchId = 'queue-search'

const rowOf = (visitId: string) => document.getElementById(`visit-${visitId}`)
/** Below this width the detail goes after the queue and not next to it, as the styles say. */
const isNarrow = () => globalThis.matchMedia?.('(max-width: 80rem)').matches ?? false

interface QueueViewProps {
  prepare: Prepare
  goToHeading: () => void
  go: (view: 'events' | 'file') => void
  ask: (scenario: Scenario) => void
}

export function QueueView({ prepare, goToHeading, go, ask }: QueueViewProps) {
  const { run: { queue } } = useOpenShift()
  const { items, waitingTriage, inCare, mode } = queue
  const [filter, setFilter] = useState('all')
  const [search, setSearch] = useState('')
  const [selected, setSelected] = useState<QueueItem>()
  const [gone, setGone] = useState<string>()
  // What has the focus in this view, with its visit for a row or the detail. The focus falls to the page when it leaves.
  const focused = useRef<{ visit?: QueueItem }>(undefined)

  // The position is the one of the whole queue: a filter hides visits, it does not number them again.
  const numbered = items.map((visit, index) => ({ visit, position: index + 1 }))
  const wanted = search.trim().toLowerCase()
  const visible = numbered.filter(({ visit }) => filters[filter]?.shows(visit) && visit.patientId.toLowerCase().includes(wanted))
  const detail = items.find((visit) => visit.visitId === selected?.visitId)

  useEffect(() => {
    const isWaiting = (visit: QueueItem) => items.some(({ visitId }) => visitId === visit.visitId)
    const { current } = focused
    if (current && document.activeElement === document.body) {
      focused.current = undefined
      goToHeading()
      if (current.visit && !isWaiting(current.visit)) setGone(current.visit.patientId)
    }
    if (selected && !isWaiting(selected)) {
      setSelected(undefined)
      setGone(selected.patientId)
    }
  }, [items, selected, goToHeading])

  const follow = (visit: QueueItem) => ({
    onFocus() { focused.current = { visit } },
  })
  // A filter may hide the row of the visit in the detail.
  const goToRow = (visit: QueueItem) => {
    const row = rowOf(visit.visitId)
    if (row) row.focus()
    else goToHeading()
  }
  const prepareLive = mode === 'live' ? prepare : undefined
  const isEmpty = items.length + waitingTriage.length + inCare.length === 0
  return (
    <div className="view" onFocus={() => { focused.current ??= {} }} onBlur={() => { focused.current = undefined }}>
      {gone && <p className="notice">{`${gone} ya no está en la cola.`}</p>}
      {isEmpty && <EmptyShift live={mode === 'live'} go={go} ask={ask} />}
      {items.length > 0 && <CallNow />}
      {!isEmpty && (
        <div className="queue">
          <div className="waiting">
            {items.length === 0 ? <p className="panel">La cola está vacía.</p> : (
              <>
                <div className="toolbar">
                  <div role="group" aria-label="Mostrar" className="filters">
                    {Object.entries(filters).map(([name, { label, shows }]) => (
                      <button key={name} type="button" aria-pressed={name === filter} onClick={() => setFilter(name)}>
                        {label} <span>{items.filter(shows).length}</span>
                      </button>
                    ))}
                  </div>
                  <div className="search">
                    <label htmlFor={searchId}>Buscar en la cola</label>
                    <input
                      id={searchId}
                      type="search"
                      autoComplete="off"
                      spellCheck={false}
                      aria-keyshortcuts="Control+K Meta+K"
                      value={search}
                      onChange={(event) => setSearch(event.target.value)}
                    />
                    <kbd aria-hidden="true">Ctrl K</kbd>
                  </div>
                </div>
                <div onKeyDown={moveBetweenRows}>
                  <Table name="Cola de espera" headings={queueHeadings} stacks>
                    {visible.map(({ visit, position }) => (
                      <tr
                        key={visit.visitId}
                        role="row"
                        className={[visit.excessSeconds > 0 && 'over', visit.visitId === selected?.visitId && 'chosen'].filter(Boolean).join(' ') || undefined}
                      >
                        <Cell name="N.º">{position}</Cell>
                        <Cell name="Paciente">
                          <button
                            type="button"
                            id={`visit-${visit.visitId}`}
                            className="link"
                            aria-pressed={visit.visitId === selected?.visitId}
                            {...follow(visit)}
                            onClick={() => {
                              setSelected(visit)
                              setGone(undefined)
                            }}
                          >
                            {visit.patientId}
                          </button>
                        </Cell>
                        <Cell name="Prioridad"><Priority visit={visit} /></Cell>
                        <Cell name="Espera">{showDuration(visit.waitSeconds)}<WaitBar visit={visit} /></Cell>
                        <Cell name="Objetivo">{showDuration(visit.targetSeconds)}</Cell>
                        <Cell name="Exceso">{excess(visit.excessSeconds)}</Cell>
                        <Cell name="Box">{boxOf(visit)}</Cell>
                        <Cell name="Llamado">{visit.visitId === queue.nextEligibleVisitId ? 'Siguiente elegible' : ''}</Cell>
                      </tr>
                    ))}
                  </Table>
                </div>
                {visible.length === 0 && <p>Ninguna visita coincide con lo que buscas.</p>}
              </>
            )}
          </div>
          <div className="side">
            {detail && (
              <div {...follow(detail)} className="detail">
                <VisitDetail key={detail.visitId} visit={detail} prepare={prepareLive} goToRow={() => goToRow(detail)} close={() => setSelected(undefined)} />
              </div>
            )}
            <WaitingForTriage visits={waitingTriage} prepare={prepareLive} />
          </div>
          <Care visits={inCare} prepare={prepareLive} />
        </div>
      )}
    </div>
  )
}

const queueHeadings = ['N.º', 'Paciente', 'Prioridad', 'Espera', 'Objetivo', 'Exceso', 'Box', 'Llamado']

/** A cell that names its column by itself, for the narrow screens where each row becomes a card. */
function Cell({ name, children }: { name: string; children: ReactNode }) {
  return <td role="cell" data-label={name}>{children}</td>
}

/** The text of the priority, with its category as a mark. */
function Priority({ visit }: { visit: QueueItem }) {
  const category = `C${visit.category}`
  return <><span className={`category c${visit.category}`}>{category}</span><small>{priority(visit).slice(category.length)}</small></>
}

/** The arrows go from one visit to the next one while the focus is on the queue. */
function moveBetweenRows(event: KeyboardEvent<HTMLDivElement>) {
  const step = { ArrowDown: 1, ArrowUp: -1 }[event.key]
  if (!step) return
  const visits = [...event.currentTarget.querySelectorAll<HTMLElement>('tbody button')]
  const from = visits.findIndex((visit) => visit === event.target)
  if (from < 0) return
  event.preventDefault()
  visits[from + step]?.focus()
}

/** A shift without visits says what can be done with it. */
function EmptyShift({ live, go, ask }: { live: boolean } & Pick<QueueViewProps, 'go' | 'ask'>) {
  return (
    <div className="empty">
      <p className="lead">La cola está vacía.</p>
      {live && (
        <>
          <p>Registra la primera llegada, importa un archivo o mira un ejemplo con visitas en espera.</p>
          <div className="actions">
            <button type="button" onClick={() => go('events')}>Registrar una llegada</button>
            <button type="button" className="secondary" onClick={() => ask('queue')}>Ver un ejemplo</button>
            <button type="button" className="secondary" onClick={() => go('file')}>Importar un archivo</button>
          </div>
        </>
      )}
      <p className="hint"><span>Nadie espera triage.</span> <span>No hay atenciones en curso.</span></p>
    </div>
  )
}

interface VisitDetailProps {
  visit: QueueItem
  prepare: Prepare | undefined
  goToRow: () => void
  close: () => void
}

function VisitDetail({ visit, prepare, goToRow, close }: VisitDetailProps) {
  const heading = useRef<HTMLHeadingElement>(null)
  // On a narrow screen the detail is below the queue, so the keyboard and the reader go there.
  useLayoutEffect(() => {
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
        <button type="button" className="secondary" onClick={goToRow}>Volver a la fila</button>
        <button
          type="button"
          className="secondary"
          onClick={() => {
            goToRow()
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
    <section className="panel care">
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
