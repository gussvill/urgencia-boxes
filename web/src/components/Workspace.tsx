import { useCallback, useEffect, useRef, useState, type ReactNode } from 'react'
import { flushSync } from 'react-dom'
import { useOpenShift } from '../state/context'
import { ActivityView } from './ActivityView'
import { BoxesView } from './BoxesView'
import { CasesView } from './CasesView'
import { ClockView } from './ClockView'
import { EventsView, type EventFormHandle } from './EventsView'
import { FileView } from './FileView'
import { QueueView, type Prepare } from './QueueView'
import { RecoveryView } from './RecoveryView'

const views = {
  queue: 'Cola',
  events: 'Eventos',
  file: 'Archivo',
  clock: 'Reloj y alertas',
  boxes: 'Camas',
  recovery: 'Recuperación',
  activity: 'Actividad',
  cases: 'Casos',
} as const
type View = keyof typeof views

const headingOf = (view: View) => document.getElementById(`view-${view}`)

/** The views of the shift. They stay mounted, so a draft survives a visit to another view. */
export function Workspace() {
  const { run: { runId } } = useOpenShift()
  const [view, setView] = useState<View>('queue')
  const events = useRef<EventFormHandle>(null)

  function go(next: View) {
    flushSync(() => setView(next))
    headingOf(next)?.focus()
  }

  const prepare: Prepare = (tipo, values) => {
    events.current?.prepare(tipo, values)
    go('events')
  }
  const goToQueue = useCallback(() => headingOf('queue')?.focus(), [])

  // The control that asked for another run leaves with the previous one, and its focus goes to the visible view.
  const shownRun = useRef(runId)
  useEffect(() => {
    if (shownRun.current === runId) return
    shownRun.current = runId
    if (document.activeElement === document.body) headingOf(view)?.focus()
  }, [runId, view])

  // Drafts and selections belong to a run and do not pass to another one.
  const content: Record<View, ReactNode> = {
    queue: <QueueView key={runId} prepare={prepare} goToHeading={goToQueue} />,
    events: <EventsView key={runId} ref={events} />,
    file: <FileView key={runId} />,
    clock: <ClockView key={runId} />,
    boxes: <BoxesView key={runId} active={view === 'boxes'} />,
    recovery: <RecoveryView key={runId} />,
    activity: <ActivityView key={runId} />,
    // The cases open runs, so this view belongs to the page and not to one run.
    cases: <CasesView />,
  }
  const names = Object.keys(views) as View[]
  return (
    <>
      <nav aria-label="Vistas">
        {names.map((name) => (
          <button key={name} type="button" aria-current={name === view ? 'page' : undefined} onClick={() => go(name)}>{views[name]}</button>
        ))}
      </nav>
      {names.map((name) => (
        <section key={name} className="view" aria-labelledby={`view-${name}`} hidden={name !== view}>
          <h2 id={`view-${name}`} tabIndex={-1}>{views[name]}</h2>
          {content[name]}
        </section>
      ))}
    </>
  )
}
