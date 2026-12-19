import { useLayoutEffect, useRef, useState } from 'react'
import { distance, margin, urgencyOf } from '../lib/labels'
import { Icon } from './Icon'
import { Category } from './parts'
import { VisitButton, type Drawing, type Placed } from './QueueView'

const categories = [1, 2, 3, 4, 5]
const minutes = (count: number) => count * 60

/** Where the target and both ends of the time sit, as parts of the width. The names of the categories go before. */
const [start, target, end] = [0.19, 0.57, 0.94]
const [longestLeft, longestLate] = [minutes(240), minutes(300)]

/** Near the target a minute takes more room than far from it, on both sides. */
const compress = (seconds: number) => Math.log1p(Math.abs(seconds) / 420)

/** The place of a distance to the target: before its line while there is time left, after it once it has passed. */
export function placeOf(away: number): number {
  const [side, longest] = away > 0 ? [end - target, longestLate] : [target - start, longestLeft]
  const share = Math.min(1, compress(away) / compress(longest))
  return target + Math.sign(away) * side * share
}

const marks = [
  [-240, '4 h'], [-120, '2 h'], [-60, '1 h'], [-30, '30 min'], [-10, '10 min'],
  [10, '+10 min'], [30, '+30 min'], [60, '+1 h'], [120, '+2 h'], [240, '+4 h'],
] as const

/** The room that a visit takes, so that two of them never touch. */
const visitWidth = 124

interface Spot extends Placed {
  at: number
  row: number
}

/** Puts each visit of a category in the first row where it fits. */
export function pack(visits: Placed[], width: number): { spots: Spot[]; rows: number } {
  const ends: number[] = []
  const spots = visits
    .map((placed) => ({ ...placed, at: placeOf(distance(placed.visit)) }))
    .sort((one, other) => one.at - other.at)
    .map((placed) => {
      const free = ends.findIndex((last) => placed.at * width - last >= visitWidth)
      const row = free < 0 ? ends.length : free
      ends[row] = placed.at * width
      return { ...placed, row }
    })
  return { spots, rows: Math.max(1, ends.length) }
}

/** The smallest width where the marks of the time can be read. A smaller screen scrolls inside the drawing. */
const leastWidth = 820

function useWidth() {
  const field = useRef<HTMLDivElement>(null)
  const [width, setWidth] = useState(leastWidth)
  useLayoutEffect(() => {
    const { current } = field
    if (!current || !globalThis.ResizeObserver) return
    const observer = new ResizeObserver(() => setWidth(Math.max(leastWidth, current.clientWidth)))
    observer.observe(current)
    return () => observer.disconnect()
  }, [])
  return { field, width }
}

/** The queue against its targets: what is left on one side of the line, and what is late on the other one. */
export function Horizon({ visits, selected, nextId, select }: Drawing) {
  const { field, width } = useWidth()
  const late = visits.filter(({ visit }) => visit.excessSeconds > 0).length
  return (
    <div className="horizon">
      <p className="lead">{late === 1 ? '1 visita pasó su objetivo' : `${late} visitas pasaron su objetivo`}</p>
      <div ref={field} className="field" role="group" aria-label="Horizonte de la cola">
        <div className="time" aria-hidden="true">
          {marks.map(([away, label]) => <span key={label} style={{ left: `${placeOf(minutes(away)) * 100}%` }}>{label}</span>)}
          <strong style={{ left: `${target * 100}%` }}>Objetivo</strong>
        </div>
        <div className="beyond" aria-hidden="true" style={{ left: `${target * 100}%` }} />
        {categories.map((category) => {
          const { spots, rows } = pack(visits.filter(({ visit }) => visit.category === category), width)
          return (
            <section key={category} className="lane" aria-label={`C${category} ${urgencyOf(category)}`} style={{ minHeight: `${rows * 2.375 + 1.5}rem` }}>
              <header>
                <span><Category value={category} /> <strong>{urgencyOf(category)}</strong></span>
                <span>{spots.length === 0 ? 'Nadie en espera' : `${spots.length} en espera`}</span>
              </header>
              {spots.map(({ visit, position, at, row }) => (
                <div key={visit.visitId} className="spot" style={{ left: `${at * 100}%`, top: `${row * 2.375 + 0.75}rem` }}>
                  <VisitButton visit={visit} selected={selected} select={select} className={`visit c${category}${visit.visitId === nextId ? ' next' : ''}`}>
                    <span className="place">{position}</span> {visit.patientId}
                    {visit.boxStatus !== 'unassigned' && <Icon name="bed" />}
                    {visit.escalated && <Icon name="up" />}
                    <span className="visually-hidden">{`, ${margin(visit)}${visit.visitId === nextId ? ', sigue' : ''}`}</span>
                  </VisitButton>
                </div>
              ))}
            </section>
          )
        })}
      </div>
    </div>
  )
}
