import { useEffect, useRef, useState, type KeyboardEvent, type ReactNode } from 'react'
import { createPortal, flushSync } from 'react-dom'
import type { InCare, QueueItem, WaitingTriage } from '../api/contract'
import type { EventDraft } from '../lib/eventDraft'
import { boxOf, distance, margin, urgencyOf, type EventType } from '../lib/labels'
import { after, showDuration, showTime } from '../lib/time'
import { useOpenShift } from '../state/context'
import { useNarrow } from '../state/useNarrow'
import { Horizon } from './Horizon'
import { Icon } from './Icon'
import { CallNow } from './NextBox'
import { Category, Choices, Ring } from './parts'
import { Plan } from './Plan'
import type { Scenario } from './ShiftHeader'
import { VisitDetail } from './VisitDetail'

/** Takes known data to the form of events. It sends nothing. */
export type Prepare = (tipo: EventType, values: Partial<EventDraft>) => void

const filters = {
  all: { label: 'Todas', shows: () => true },
  excess: { label: 'Atrasadas', shows: (visit) => visit.excessSeconds > 0 },
  within: { label: 'A tiempo', shows: (visit) => visit.excessSeconds === 0 },
  raised: { label: 'Subieron', shows: (visit) => visit.escalated },
} satisfies Record<string, { label: string; shows: (visit: QueueItem) => boolean }>
type Filter = keyof typeof filters
const filterNames = Object.keys(filters) as Filter[]

/** The field that Control + K reaches from any view. */
export const searchId = 'queue-search'

export type Layout = 'plan' | 'list' | 'horizon'

/** A visit of the queue with its place in it. A filter hides visits, it does not number them again. */
export interface Placed {
  visit: QueueItem
  position: number
}

/** What every drawing of the queue need to know of each visit. */
export interface Drawing {
  visits: Placed[]
  selected: string | undefined
  nextId: string | null
  select: (visit: QueueItem) => void
}

const visitId = (id: string) => `visit-${id}`
const rowOf = (id: string) => document.getElementById(visitId(id))

interface QueueViewProps {
  layout: Layout
  search: string
  selected: QueueItem | undefined
  select: (visit: QueueItem | undefined) => void
  /** Where the detail goes, next to the queue or over it, or undefined while something else is there. */
  panel: HTMLElement | null | undefined
  prepare: Prepare
  goToHeading: () => void
  go: (view: 'file' | 'recovery' | 'use') => void
  ask: (scenario: Scenario) => void
}

export function QueueView({ layout, search, selected, select, panel, prepare, goToHeading, go, ask }: QueueViewProps) {
  const { run: { queue } } = useOpenShift()
  const { items, waitingTriage, inCare, mode } = queue
  const [filter, setFilter] = useState<Filter>('all')
  const [gone, setGone] = useState<string>()
  // What has the focus in this view, with its visit for a row or the detail. The focus falls to the page when it leaves.
  const focused = useRef<{ visit?: QueueItem }>(undefined)

  const wanted = search.trim().toLowerCase()
  const visits = items
    .map((visit, index) => ({ visit, position: index + 1 }))
    .filter(({ visit }) => filters[filter].shows(visit) && visit.patientId.toLowerCase().includes(wanted))
  const detail = items.find((visit) => visit.visitId === selected?.visitId)

  useEffect(() => {
    const isWaiting = (visit: QueueItem) => items.some((item) => item.visitId === visit.visitId)
    const { current } = focused
    if (current && document.activeElement === document.body) {
      focused.current = undefined
      // A visit that went up is drawn again in its new category, and the focus follows it there.
      const row = current.visit && rowOf(current.visit.visitId)
      if (row) row.focus()
      else goToHeading()
      if (current.visit && !isWaiting(current.visit)) setGone(current.visit.patientId)
    }
    if (selected && !isWaiting(selected)) {
      select(undefined)
      setGone(selected.patientId)
    }
  }, [items, selected, select, goToHeading])

  const drawing: Drawing = {
    visits,
    selected: detail?.visitId,
    nextId: queue.nextEligibleVisitId,
    select(visit) {
      select(visit)
      setGone(undefined)
    },
  }
  /** The panel may have been over the queue, so it leaves before the focus goes back to the row. A filter may hide it. */
  function close(visit: QueueItem) {
    flushSync(() => select(undefined))
    const row = rowOf(visit.visitId)
    if (row) row.focus()
    else goToHeading()
  }

  const prepareLive = mode === 'live' ? prepare : undefined
  if (items.length + waitingTriage.length + inCare.length === 0) {
    return (
      <div className="main">
        {gone && <Gone patient={gone} />}
        <CallNow go={go} />
        <EmptyShift live={mode === 'live'} go={go} ask={ask} />
      </div>
    )
  }
  return (
    <>
      <div className="main" onFocus={() => { focused.current ??= {} }} onBlur={() => { focused.current = undefined }}>
        {gone && <Gone patient={gone} />}
        <CallNow go={go} />
        {layout !== 'plan' && <WaitingForTriage visits={waitingTriage} now={queue.simulatedAt} prepare={prepareLive} />}
        {items.length === 0 ? <p className={layout === 'plan' ? 'hint' : 'nobody'}>La cola está vacía.</p> : (
          <>
            <Choices
              label="Mostrar"
              options={filterNames.map((name) => [name, filters[name].label, items.filter(filters[name].shows).length] as const)}
              chosen={filter}
              choose={setFilter}
            />
            {visits.length === 0 && <p className={layout === 'plan' ? 'hint' : 'nobody'}>Ninguna visita coincide con lo que buscas.</p>}
          </>
        )}
        <div
          className="drawing"
          onKeyDown={moveBetweenVisits}
          onFocus={(event) => {
            const visit = items.find((item) => visitId(item.visitId) === event.target.id)
            if (visit) focused.current = { visit }
          }}
        >
          {layout === 'plan'
            ? <Plan {...drawing} items={items} waitingTriage={waitingTriage} inCare={inCare} now={queue.simulatedAt} prepare={prepareLive} goToBoxes={() => go('use')} />
            : visits.length > 0 && <Queue layout={layout} drawing={drawing} />}
        </div>
      </div>
      {visits.length > 0 && layout === 'plan' && <InOrder {...drawing} />}
      {layout === 'list' && (items.length > 0 || inCare.length > 0) && (
        <div className="list-side">
          {items.length > 0 && <Soon items={items} now={queue.simulatedAt} select={drawing.select} />}
          <CareByBox visits={inCare} open={() => go('use')} />
        </div>
      )}
      {detail && panel && createPortal(
        <div
          className="detail"
          onFocus={() => { focused.current = { visit: detail } }}
          onBlur={() => { focused.current = undefined }}
          onKeyDown={(event) => { if (event.key === 'Escape') close(detail) }}
        >
          <VisitDetail
            key={detail.visitId}
            visit={detail}
            position={items.indexOf(detail) + 1}
            now={queue.simulatedAt}
            prepare={prepareLive}
            close={() => close(detail)}
          />
        </div>,
        panel,
      )}
    </>
  )
}

const Gone = ({ patient }: { patient: string }) => <p className="notice">{`${patient} ya no está en la cola.`}</p>

function Queue({ layout, drawing }: { layout: Exclude<Layout, 'plan'>; drawing: Drawing }) {
  const narrow = useNarrow()
  if (layout === 'list') return <List {...drawing} />
  return narrow ? <ByTime {...drawing} /> : <Horizon {...drawing} />
}

/** The control of a visit in any drawing of the queue. */
export function VisitButton({ visit, selected, select, className, children }: {
  visit: QueueItem
  className: string
  children: ReactNode
} & Pick<Drawing, 'selected' | 'select'>) {
  return (
    <button type="button" id={visitId(visit.visitId)} data-visit className={className} aria-pressed={visit.visitId === selected} onClick={() => select(visit)}>
      {children}
    </button>
  )
}

const queueHeadings = ['N.º', 'Paciente', 'Prioridad', 'Llamado', 'Box', 'Espera', 'Margen']

/** Cuts the queue where the category changes. The order of the service never does. */
function groupsOf(visits: Placed[]): Placed[][] {
  return visits.reduce<Placed[][]>((groups, placed) => {
    const last = groups.at(-1)
    if (last?.[0]?.visit.category === placed.visit.category) last.push(placed)
    else groups.push([placed])
    return groups
  }, [])
}

/** The queue as a table. The roles are written because the display of a narrow screen may drop them. */
function List({ visits, selected, nextId, select }: Drawing) {
  return (
    <table className="rows" role="table">
      <caption className="visually-hidden">Cola de espera</caption>
      <thead role="rowgroup">
        <tr role="row">{queueHeadings.map((heading) => <th key={heading} role="columnheader" scope="col">{heading}</th>)}</tr>
      </thead>
      {groupsOf(visits).map((group) => {
        const { visit: { category, visitId: first } } = group[0] as Placed
        return (
          <tbody key={first} role="rowgroup">
            <tr role="row" className="group">
              <th role="rowheader" scope="rowgroup" colSpan={queueHeadings.length}>
                <Category value={category} /> {urgencyOf(category)} <span>{group.length}</span>
              </th>
            </tr>
            {group.map(({ visit, position }) => (
              <tr key={visit.visitId} role="row" className={visit.visitId === selected ? 'chosen' : undefined}>
                <td role="cell">{position}</td>
                <td role="cell"><Ring visit={visit} /><Icon name="seated" className={`icon list-patient c${category}`} /><VisitButton visit={visit} selected={selected} select={select} className="who">{visit.patientId}</VisitButton></td>
                <td role="cell"><span className="visually-hidden">{`C${visit.category}`}</span><Raise visit={visit} /></td>
                <td role="cell">{visit.visitId === nextId ? <span className="pill">Sigue</span> : ''}</td>
                <td role="cell"><BoxMark visit={visit} /></td>
                <td role="cell">{showDuration(visit.waitSeconds)}</td>
                <td role="cell" className={visit.excessSeconds > 0 ? 'late' : undefined}>
                  {visit.excessSeconds > 0 && <Icon name="alarm" />}{margin(visit)}
                </td>
              </tr>
            ))}
          </tbody>
        )
      })}
    </table>
  )
}

export const Raise = ({ visit }: { visit: QueueItem }) =>
  visit.escalated ? <span className="raise"><Icon name="up" />{` desde C${visit.originalCategory}`}</span> : null

function BoxMark({ visit }: { visit: QueueItem }) {
  const text = boxOf(visit)
  return visit.boxStatus === 'unassigned' && !visit.blockedReason
    ? <span className="visually-hidden">{text}</span>
    : <span className="pill"><Icon name="bed" />{text}</span>
}

const quarter = 15 * 60
const spans = [
  { name: 'late', label: 'Pasaron su objetivo', holds: (away: number) => away > 0 },
  { name: 'soon', label: 'Vencen en 15 minutos', holds: (away: number) => away <= 0 && away >= -quarter },
  { name: 'calm', label: 'Dentro de su objetivo', holds: (away: number) => away < -quarter },
]

/** The horizon of a narrow screen: the same three spans of time, one below the other. */
function ByTime({ visits, selected, nextId, select }: Drawing) {
  return spans.map(({ name, label, holds }) => {
    const found = visits.filter(({ visit }) => holds(distance(visit)))
    if (found.length === 0) return null
    return (
      <section key={name} className={`span ${name}`} aria-label={label}>
        <h3>{label} <span>{found.length}</span></h3>
        <ol className="lines">
          {found.map(({ visit, position }) => (
            <li key={visit.visitId}>
              <VisitButton visit={visit} selected={selected} select={select} className="line">
                <Line visit={visit} position={position} isNext={visit.visitId === nextId} />
              </VisitButton>
            </li>
          ))}
        </ol>
      </section>
    )
  })
}

const Line = ({ visit, position, isNext }: Placed & { isNext: boolean }) => (
  <>
    <span className="place">{position}</span> <Category value={visit.category} /> <strong>{visit.patientId}</strong>{' '}
    {isNext && <span className="pill">Sigue</span>}{' '}
    <span className={visit.excessSeconds > 0 ? 'late away' : 'away'}>{margin(visit)}</span>
  </>
)

/** The order of the service next to the plan, which shows where each person is and not whose turn it is. */
function InOrder({ visits, nextId, select }: Drawing) {
  if (useNarrow()) return null
  return (
    <aside className="soon order" aria-labelledby="in-order">
      <h3 id="in-order">En orden de llamado</h3>
      <ol className="lines">
        {visits.map(({ visit, position }) => (
          <li key={visit.visitId}>
            <button type="button" className="line" onClick={() => select(visit)}><Line visit={visit} position={position} isNext={visit.visitId === nextId} /></button>
          </li>
        ))}
      </ol>
    </aside>
  )
}

/** The arrows go from one visit to the next one while the focus is on the queue. */
function moveBetweenVisits(event: KeyboardEvent<HTMLDivElement>) {
  const step = { ArrowDown: 1, ArrowRight: 1, ArrowUp: -1, ArrowLeft: -1 }[event.key]
  if (!step) return
  const visits = [...event.currentTarget.querySelectorAll<HTMLElement>('[data-visit]')]
  const from = visits.findIndex((visit) => visit === event.target)
  if (from < 0) return
  event.preventDefault()
  visits[from + step]?.focus()
}

const hour = 60 * 60
const shownSoon = 6

/** Who passes the target within the hour if nobody calls them before. It is the target minus the wait, and no other rule. */
function Soon({ items, now, select }: { items: QueueItem[]; now: string; select: (visit: QueueItem) => void }) {
  const coming = items
    .filter((visit) => distance(visit) <= 0 && distance(visit) >= -hour && visit.targetSeconds > 0)
    .sort((one, other) => distance(other) - distance(one))
  return (
    <aside className="soon" aria-labelledby="soon">
      <h3 id="soon">Vencen en la próxima hora</h3>
      {coming.length === 0 ? <p>Nadie más pasa su objetivo en la próxima hora.</p> : (
        <ol className="lines">
          {coming.slice(0, shownSoon).map((visit) => (
            <li key={visit.visitId}>
              <button type="button" className="line" onClick={() => select(visit)}>
                <time>{showTime(after(now, -distance(visit)), now)}</time> <strong>{visit.patientId}</strong>{' '}
                <Category value={visit.category} /> <span className="away">{`en ${showDuration(-distance(visit))}`}</span>
              </button>
            </li>
          ))}
        </ol>
      )}
      {coming.length > shownSoon && <p>{`Y ${coming.length - shownSoon} más.`}</p>}
    </aside>
  )
}

/** A shift without visits says what can be done with it. */
function EmptyShift({ live, go, ask }: { live: boolean } & Pick<QueueViewProps, 'go' | 'ask'>) {
  return (
    <div className="empty">
      <span className="clinical-people"><Icon name="people" /></span>
      <p className="lead">La cola está vacía.</p>
      {live && (
        <>
          <p>Explora la consola con un ejemplo o importa una jornada.</p>
          <div className="actions">
            <button type="button" className="secondary" onClick={() => ask('queue')}><Icon name="play" />Ver un ejemplo</button>
            <button type="button" className="secondary" onClick={() => go('file')}><Icon name="upload" />Importar un archivo</button>
          </div>
        </>
      )}
      <p className="hint"><span>Nadie espera triage.</span> <span>No hay atenciones en curso.</span></p>
    </div>
  )
}

/** Replays may contain multiple visits with the same box identifier. Keep each one visible. */
function CareByBox({ visits, open }: { visits: InCare[]; open: () => void }) {
  const groups = new Map<string, InCare[]>()
  for (const visit of visits) {
    const group = groups.get(visit.box)
    if (group) group.push(visit)
    else groups.set(visit.box, [visit])
  }
  return (
    <section className="care-by-box" aria-label="Atenciones por box">
      <h3>Boxes en uso · {groups.size}</h3>
      {Array.from(groups.keys()).sort((a, b) => a.localeCompare(b, 'es', { numeric: true })).map(box => (
        <div key={box}>
          <strong>{box}</strong>
          {groups.get(box)?.map(visit => (
            <div key={visit.visitId} className={`care-line c${visit.category}`}>
              <Icon name="occupied" /><span>{visit.patientId}</span><Category value={visit.category} />
            </div>
          ))}
        </div>
      ))}
      {groups.size === 0 && <p className="hint">Sin atenciones en curso.</p>}
      <button type="button" className="secondary" onClick={open}>Ver boxes</button>
    </section>
  )
}

function WaitingForTriage({ visits, now, prepare }: { visits: WaitingTriage[]; now: string; prepare: Prepare | undefined }) {
  if (visits.length === 0) return <div className="triage triage-clear"><Icon name="clipboard" /><strong>Pendientes de triaje · 0</strong></div>
  return (
    <section className="triage">
      <h3 id="waiting-triage"><Icon name="clipboard" />Esperando triage</h3>
      <ul aria-labelledby="waiting-triage">
        {visits.map(({ visitId: id, patientId, arrivedAt }) => (
          <li key={id}>
            <strong>{patientId}</strong> <span>{`Llegada ${showTime(arrivedAt, now)}`}</span>
            {prepare && (
              <button type="button" className="secondary" aria-label={`Preparar triage de ${patientId}`} onClick={() => prepare('triage', { paciente: patientId })}>
                Triage
              </button>
            )}
          </li>
        ))}
      </ul>
    </section>
  )
}
