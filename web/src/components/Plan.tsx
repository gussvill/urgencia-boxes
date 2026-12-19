import type { ReactNode } from 'react'
import type { InCare, QueueItem, WaitingTriage } from '../api/contract'
import { boxOf, distance, margin, urgencies, urgencyOf } from '../lib/labels'
import { secondsBetween, showBriefly, showDuration } from '../lib/time'
import { useNarrow } from '../state/useNarrow'
import { Icon } from './Icon'
import { Category } from './parts'
import { VisitButton, type Drawing, type Prepare } from './QueueView'

interface PlanProps extends Drawing {
  /** Everybody who waits. The ones that a filter hides stay in their chair, without their color and without a control. */
  items: QueueItem[]
  waitingTriage: WaitingTriage[]
  inCare: InCare[]
  now: string
  prepare: Prepare | undefined
  goToBoxes: () => void
}

/** The floor of the emergency room, from its entrance to its boxes. The order inside each room is the one of the service. */
export function Plan({ items, waitingTriage, inCare, now, prepare, goToBoxes, ...drawing }: PlanProps) {
  const narrow = useNarrow()
  const triage = (
    <Triage key="triage" visits={waitingTriage} now={now} prepare={prepare} />
  )
  const hall = (
    <div key="hall" className="hall">
      {urgencies.map((name, index) => <Room key={name} category={index + 1} everybody={items.filter((visit) => visit.category === index + 1)} {...drawing} />)}
    </div>
  )
  const boxes = <Boxes key="boxes" inCare={inCare} reserved={items.filter(({ boxStatus }) => boxStatus === 'reserved')} select={drawing.select} goToBoxes={goToBoxes} />
  // On a narrow screen the rooms go one below the other, and the most urgent one goes first.
  return (
    <div className="plan" role="group" aria-label="Plano de la urgencia">
      {narrow ? [hall, triage, boxes] : [triage, hall, boxes]}
    </div>
  )
}

const Count = ({ of }: { of: unknown[] }) => <span>{of.length === 0 ? 'nadie' : of.length}</span>

function Room({ category, everybody, visits, selected, nextId, select }: { category: number; everybody: QueueItem[] } & Drawing) {
  const title = `room-${category}`
  return (
    <section className={`room c${category}${everybody.length === 0 ? ' vacant' : ''}`} aria-labelledby={title}>
      <h3 id={title}><Category value={category} /> {urgencyOf(category)} <Count of={everybody} /></h3>
      <ol className="people">
        {everybody.map((visit) => {
          const isNext = visit.visitId === nextId
          if (!visits.some((placed) => placed.visit === visit)) {
            return <li key={visit.visitId} className="person faded" aria-hidden="true"><b><Short id={visit.patientId} /></b><Seated /><small>{closeness(visit)}</small></li>
          }
          return (
            <li key={visit.visitId}>
              <VisitButton
                visit={visit}
                selected={selected}
                select={select}
                className={`person${visit.excessSeconds > 0 ? ' over' : ''}${isNext ? ' next' : ''}`}
              >
                <Name>{[visit.patientId, `C${category}`, margin(visit), isNext && 'sigue', visit.boxStatus !== 'unassigned' && boxOf(visit)].filter(Boolean).join(', ')}</Name>
                <b aria-hidden="true"><Short id={visit.patientId} /><Mark visit={visit} isNext={isNext} /></b>
                <Seated />
                <small aria-hidden="true">{closeness(visit)}</small>
              </VisitButton>
            </li>
          )
        })}
      </ol>
    </section>
  )
}

function Mark({ visit, isNext }: { visit: QueueItem; isNext: boolean }) {
  if (isNext) return <Icon name="next" />
  if (visit.boxStatus !== 'unassigned') return <Icon name="bed" />
  return visit.escalated ? <Icon name="up" /> : null
}

/** The time that counts for a person: what is left until the target, or what is late with a plus. */
function closeness(visit: QueueItem): string {
  const away = distance(visit)
  if (away === 0) return 'ahora'
  return `${away > 0 ? '+' : ''}${showBriefly(Math.abs(away))}`
}

/** The number is enough to find a person on the floor. */
const Short = ({ id }: { id: string }) => <span className="number">{id.replace(/^PAC-(?=.)/, '')}</span>

/** What a reader hears for a drawing, in one piece. It has the whole identifier and the whole time. */
const Name = ({ children }: { children: string }) => <span className="visually-hidden">{children}</span>

function Triage({ visits, now, prepare }: Pick<PlanProps, 'now' | 'prepare'> & { visits: WaitingTriage[] }) {
  return (
    <section className={`room entrance${visits.length === 0 ? ' vacant' : ''}`} aria-labelledby="room-triage">
      <h3 id="room-triage">Triage <Count of={visits} /></h3>
      <ol className="people">
        {visits.map(({ visitId, patientId, arrivedAt }) => {
          const wait = Math.max(0, secondsBetween(arrivedAt, now))
          const drawn = (
            <>
              <Name>{`${prepare ? 'Preparar triage de ' : ''}${patientId}, espera hace ${showDuration(wait)}`}</Name>
              <b aria-hidden="true"><Short id={patientId} /></b>
              <Standing />
              <small aria-hidden="true">{showBriefly(wait)}</small>
            </>
          )
          return (
            <li key={visitId}>
              {prepare
                ? <button type="button" className="person" onClick={() => prepare('triage', { paciente: patientId })}>{drawn}</button>
                : <div className="person">{drawn}</div>}
            </li>
          )
        })}
      </ol>
    </section>
  )
}

/** Only the boxes that the shift knows. The service does not say which ones are free, so the floor does not draw them. */
function Boxes({ inCare, reserved, select, goToBoxes }: { inCare: InCare[]; reserved: QueueItem[] } & Pick<PlanProps, 'select' | 'goToBoxes'>) {
  const used = [
    ...inCare.map((visit) => ({
      box: visit.box,
      key: visit.visitId,
      drawn: (
        <BoxButton name={`${visit.patientId}, en atención en ${visit.box}`} box={visit.box} className={`box c${visit.category}`} open={goToBoxes}>
          <b aria-hidden="true"><Short id={visit.patientId} /></b>
          <Lying />
        </BoxButton>
      ),
    })),
    ...reserved.map((visit) => ({
      box: visit.box ?? 'Box',
      key: visit.visitId,
      drawn: (
        <BoxButton name={`${visit.box ?? 'Box'} reservado para ${visit.patientId}`} box={visit.box ?? 'Box'} className="box kept" open={() => select(visit)}>
          <Icon name="bed" />
          <span aria-hidden="true">Reservado para</span>
          <b aria-hidden="true"><Short id={visit.patientId} /></b>
        </BoxButton>
      ),
    })),
  ].sort((one, other) => one.box.localeCompare(other.box, 'es', { numeric: true }))
  return (
    <section className={`room boxes-used${used.length === 0 ? ' vacant' : ''}`} aria-labelledby="room-boxes">
      <h3 id="room-boxes">Boxes en uso <Count of={used} /></h3>
      <ul>{used.map(({ key, drawn }) => <li key={key}>{drawn}</li>)}</ul>
    </section>
  )
}

const BoxButton = ({ name, box, className, open, children }: { name: string; box: string; className: string; open: () => void; children: ReactNode }) => (
  <button type="button" className={className} onClick={open}><Name>{name}</Name>{children}<span className="name" aria-hidden="true">{box}</span></button>
)

const Seated = () => (
  <svg className="figure" viewBox="0 0 40 43" aria-hidden="true">
    <path className="legs" d="M9 37h3v6H9zM28 37h3v6h-3z" />
    <rect className="chair" x="6" y="13" width="28" height="26" rx="7" />
    <circle cx="20" cy="10" r="7" />
    <path d="M7 37c0-11 5-18 13-18s13 7 13 18z" />
    <rect className="legs" x="2" y="25" width="6" height="14" rx="3" />
    <rect className="legs" x="32" y="25" width="6" height="14" rx="3" />
  </svg>
)

const Standing = () => (
  <svg className="figure" viewBox="0 0 40 43" aria-hidden="true">
    <circle cx="20" cy="10" r="7" />
    <path d="M8 43c0-15 4-24 12-24s12 12 12 24z" />
  </svg>
)

const Lying = () => (
  <svg className="figure" viewBox="0 0 58 42" aria-hidden="true">
    <path className="legs" d="M3 12h4v28H3zM51 26h4v14h-4z" />
    <rect className="mattress" x="6" y="27" width="46" height="8" rx="3" />
    <rect className="mattress" x="8" y="18" width="13" height="10" rx="4" />
    <circle cx="18" cy="15" r="6.5" />
    <path d="M22 29c0-7 4-10 10-10 4 0 6 3 7 10z" />
    <path className="sheet" d="M27 18h17c4 0 7 3 7 7v5H27z" />
  </svg>
)
