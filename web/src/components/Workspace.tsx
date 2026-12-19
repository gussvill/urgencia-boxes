import { useCallback, useEffect, useRef, useState, type ReactNode } from 'react'
import { flushSync } from 'react-dom'
import { useOpenShift } from '../state/context'
import { ActivityView } from './ActivityView'
import { BoxesView } from './BoxesView'
import { CasesView } from './CasesView'
import { ClockView } from './ClockView'
import { EventsView, type EventFormHandle } from './EventsView'
import { FileView } from './FileView'
import { QueueView, searchId, type Prepare } from './QueueView'
import { RecoveryView } from './RecoveryView'
import { ShiftHeader, ShiftNotices, type SwitcherHandle } from './ShiftHeader'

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
export type View = keyof typeof views

const headingOf = (view: View) => document.getElementById(`view-${view}`)

interface WorkspaceProps {
  goToTitle: () => void
  /** The title of the page, which opens the column of the shift. */
  children: ReactNode
}

/** The shift and its views. The views stay mounted, so a draft survives a visit to another view. */
export function Workspace({ goToTitle, children }: WorkspaceProps) {
  const { run: { runId } } = useOpenShift()
  const [view, setView] = useState<View>('queue')
  const events = useRef<EventFormHandle>(null)
  const switcher = useRef<SwitcherHandle>(null)

  function go(next: View) {
    flushSync(() => setView(next))
    headingOf(next)?.focus()
  }

  const prepare: Prepare = (tipo, values) => {
    events.current?.prepare(tipo, values)
    go('events')
  }
  // Control or Command with K goes to the search of the queue from any view.
  useEffect(() => {
    function search(event: KeyboardEvent) {
      if (!(event.ctrlKey || event.metaKey) || event.altKey || event.shiftKey || event.key.toLowerCase() !== 'k') return
      event.preventDefault()
      flushSync(() => setView('queue'))
      const target = document.getElementById(searchId) ?? headingOf('queue')
      target?.focus()
    }
    document.addEventListener('keydown', search)
    return () => document.removeEventListener('keydown', search)
  }, [])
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
    queue: <QueueView key={runId} prepare={prepare} goToHeading={goToQueue} go={go} ask={(scenario) => switcher.current?.ask(scenario)} />,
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
      <header>
        {children}
        <ShiftHeader switcher={switcher} />
        <nav aria-label="Vistas">
          {names.map((name) => (
            <button key={name} type="button" aria-current={name === view ? 'page' : undefined} onClick={() => go(name)}>{views[name]}</button>
          ))}
        </nav>
      </header>
      <div className="content">
        <ShiftNotices goToTitle={goToTitle} />
        {names.map((name) => (
          <section key={name} className="view" aria-labelledby={`view-${name}`} hidden={name !== view}>
            <h2 id={`view-${name}`} tabIndex={-1}>{views[name]}</h2>
            {content[name]}
          </section>
        ))}
      </div>
    </>
  )
}
