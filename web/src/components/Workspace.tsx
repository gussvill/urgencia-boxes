import { useCallback, useEffect, useRef, useState, type KeyboardEvent as KeyPress, type ReactNode } from 'react'
import { flushSync } from 'react-dom'
import type { QueueItem } from '../api/contract'
import { useOpenShift } from '../state/context'
import { isNarrow, useNarrow } from '../state/useNarrow'
import { ClinicalMetrics, ClinicalTools, QueueSummary, ShiftBanner, ShiftGuide, ShiftTargets } from './ClinicalPanel'
import { SectionBanner } from './SectionBanner'
import { SessionExit } from './SessionExit'
import { ActivityView } from './ActivityView'
import { AlertsView } from './AlertsView'
import { InUse, RequestsView } from './BoxesView'
import { CasesView } from './CasesView'
import { ClockView } from './ClockView'
import { EventsView, type EventFormHandle } from './EventsView'
import { FileView } from './FileView'
import { Icon, type IconName } from './Icon'
import { Choices } from './parts'
import { QueueView, searchId, type Layout, type Prepare } from './QueueView'
import { RecoveryView } from './RecoveryView'
import { RunSwitcher, ShiftFacts, ShiftNotices, type Scenario, type SwitcherHandle } from './ShiftHeader'

/** The four places of the console. Each one has one or more parts, and only one part is visible at a time. */
const places = {
  queue: { label: 'Cola', icon: 'queue', parts: ['queue'] },
  boxes: { label: 'Boxes', icon: 'bed', parts: ['use', 'requests', 'recovery'] },
  news: { label: 'Avisos', icon: 'bell', parts: ['alerts', 'activity'] },
  scenarios: { label: 'Escenarios', icon: 'flask', parts: ['cases', 'shift'] },
} as const satisfies Record<string, { label: string; icon: IconName; parts: readonly string[] }>
type Place = keyof typeof places
type Part = (typeof places)[Place]['parts'][number]
const placeNames = Object.keys(places) as Place[]

const partLabels: Record<Part, string> = {
  queue: 'Cola',
  use: 'En uso',
  requests: 'Solicitudes',
  recovery: 'Recuperación',
  alerts: 'Alertas',
  activity: 'Actividad',
  cases: 'Casos',
  shift: 'Otro turno',
}
const placeOf = (part: Part) => placeNames.find((name) => (places[name].parts as readonly Part[]).includes(part)) ?? 'queue'

/** Tools replace the main view and return to the last operational section. */
const tools = { event: 'Registrar un evento', clock: 'Reloj del turno', file: 'Importar archivo' } as const
type Tool = keyof typeof tools
const toolNames = Object.keys(tools) as Tool[]

const layouts = [['plan', 'Plano'], ['list', 'Lista'], ['horizon', 'Horizonte']] as const

const focusOn = (id: string) => document.getElementById(id)?.focus()
/** The browser takes the focus off a control that was just hidden only when it draws the page again, so both cases count. */
const isFocusLost = () => document.activeElement === document.body || Boolean(document.activeElement?.closest('[hidden]'))
const headingOf = (place: Place) => `view-${place}`
const titleOf = (tool: Tool) => `tool-${tool}`

interface WorkspaceProps {
  openedFromCover: boolean
  goToTitle: () => void
  /** The title of the page, which opens the column of the side. */
  children: ReactNode
}

/** The shift, its places and its tools. All of them stay mounted, so a draft survives a visit to another place. */
export function Workspace({ goToTitle, children, openedFromCover }: WorkspaceProps) {
  const { run: { runId, queue, alerts } } = useOpenShift()
  const narrow = useNarrow()
  const empty = !queue.items.length && !queue.inCare.length && !queue.waitingTriage.length
  const [part, setPart] = useState<Part | 'home'>(openedFromCover || (empty && queue.mode === 'live') ? 'home' : 'queue')
  const [seen, setSeen] = useState<Partial<Record<Place, Part>>>({})
  const [tool, setTool] = useState<Tool>()
  const [layout, setLayout] = useState<Layout>('plan')
  // The search and the chosen visit belong to a run and do not pass to another one.
  const [search, setSearch] = useState({ runId, text: '' })
  const [chosen, setChosen] = useState<{ runId: string; visit: QueueItem }>()
  const [panel, setPanel] = useState<HTMLElement | null>(null)
  const events = useRef<EventFormHandle>(null)
  const switcher = useRef<SwitcherHandle>(null)
  const opener = useRef<Element>(null)
  const viewport = useRef<HTMLDivElement>(null)

  const home = part === 'home'
  const place = home ? 'queue' : placeOf(part)
  const active = tool ?? (home ? 'home' : place)
  const pageHeading = home ? 'shift-home' : headingOf(place)
  const wanted = search.runId === runId ? search.text : ''
  const selected = chosen?.runId === runId ? chosen.visit : undefined
  const showsDetail = part === 'queue' && !tool && queue.items.some(({ visitId }) => visitId === selected?.visitId)
  // On a narrow screen the panel goes over the place, and what is below cannot be reached until it closes.
  const isCovered = narrow && showsDetail

  const select = useCallback((visit: QueueItem | undefined) => {
    setChosen(visit && { runId, visit })
    if (visit) setTool(undefined)
  }, [runId])

  function show(next: Part) {
    setPart(next)
    setSeen((before) => ({ ...before, [placeOf(next)]: next }))
    setTool(undefined)
    if (isNarrow()) setChosen(undefined)
  }

  // Only an explicit navigation resets scroll. Live updates must preserve the reading position.
  function startAtTop(id: string) {
    document.getElementById(id)?.focus({ preventScroll: true })
    if (viewport.current) viewport.current.scrollTop = 0
    if (document.scrollingElement) document.scrollingElement.scrollTop = 0
  }

  function goHome() {
    flushSync(() => {
      setChosen(undefined)
      setTool(undefined)
      setPart('home')
    })
    startAtTop('shift-home')
  }

  function go(next: Part | 'file') {
    if (next === 'file') return open('file')
    flushSync(() => show(next))
    startAtTop(headingOf(placeOf(next)))
  }

  function open(next: Tool) {
    if (!tool) opener.current = document.activeElement
    flushSync(() => {
      setChosen(undefined)
      setTool(next)
    })
    startAtTop(titleOf(next))
  }

  /** Closes the tool and gives the focus back to the control that opened it, if it is still there. */
  function close(from: Tool) {
    flushSync(() => setTool(undefined))
    const { current } = opener
    if (current instanceof HTMLElement && current !== document.body && current.isConnected) current.focus()
    if (isFocusLost()) focusOn(`open-${from}`)
  }

  /** Another shift starts in the queue, and the focus goes with it unless the person has it on something visible. */
  function showStarted() {
    flushSync(() => {
      setTool(undefined)
      setPart('queue')
    })
    startAtTop(headingOf('queue'))
  }

  const prepare: Prepare = (tipo, values) => {
    events.current?.prepare(tipo, values)
    open('event')
  }

  function ask(scenario: Scenario) {
    go('shift')
    switcher.current?.ask(scenario)
  }

  function showInQueue(visit: QueueItem) {
    go('queue')
    select(visit)
  }

  // Control or Command with K goes to the search of the queue from any place.
  const canSearch = queue.items.length > 0
  useEffect(() => {
    function onKey(event: KeyboardEvent) {
      if (!(event.ctrlKey || event.metaKey) || event.altKey || event.shiftKey || event.key.toLowerCase() !== 'k') return
      event.preventDefault()
      flushSync(() => {
        setPart('queue')
        setTool(undefined)
        if (isNarrow()) setChosen(undefined)
      })
      focusOn(canSearch ? searchId : headingOf('queue'))
    }
    document.addEventListener('keydown', onKey)
    return () => document.removeEventListener('keydown', onKey)
  }, [canSearch])
  const goToQueue = useCallback(() => focusOn(headingOf('queue')), [])

  // The control that asked for another run leaves with the previous one, and its focus goes to what is visible.
  const shownRun = useRef(runId)
  useEffect(() => {
    if (shownRun.current === runId) return
    shownRun.current = runId
    if (document.activeElement === document.body) focusOn(tool ? titleOf(tool) : pageHeading)
  }, [runId, pageHeading, tool])

  // A control can leave with the visit it was about. Its focus goes to the place, unless the place gave it to something else.
  const held = useRef<Element>(undefined)
  useEffect(() => {
    if (!held.current || held.current.isConnected) return
    held.current = undefined
    if (document.activeElement === document.body) focusOn(pageHeading)
  })

  // Drafts belong to a run and do not pass to another one.
  const content: Record<Part, ReactNode> = {
    queue: (
      <QueueView
        key={runId}
        layout={layout}
        search={wanted}
        selected={selected}
        select={select}
        panel={showsDetail ? panel : undefined}
        prepare={prepare}
        goToHeading={goToQueue}
        go={go}
        ask={ask}
      />
    ),
    use: <InUse key={runId} prepare={prepare} />,
    requests: <RequestsView key={runId} active={!tool && part === 'requests'} />,
    recovery: <RecoveryView key={runId} />,
    alerts: <AlertsView key={runId} show={showInQueue} />,
    activity: <ActivityView key={runId} />,
    // The cases open runs, so this view belongs to the page and not to one run.
    cases: <CasesView />,
    shift: <RunSwitcher key={runId} ref={switcher} started={showStarted} />,
  }
  const toolContent: Record<Tool, ReactNode> = {
    event: <EventsView key={runId} ref={events} />,
    clock: <ClockView key={runId} />,
    file: <FileView key={runId} />,
  }
  const counts: Record<Place, number> = {
    queue: queue.items.length,
    boxes: queue.inCare.length + queue.items.filter(({ boxStatus }) => boxStatus === 'reserved').length,
    news: alerts.items.length,
    scenarios: 0,
  }

  function goToFirstVisit(event: KeyPress) {
    if (event.key !== 'Enter' && event.key !== 'ArrowDown') return
    event.preventDefault()
    document.querySelector<HTMLElement>('[data-visit]')?.focus()
  }

  return (
    <>
      <header data-place={active}>
        <div className="bar">
          <div className="clinical-title">{children}</div>
          <a className="clinical-brand" href="#shift-home" title="Ir al resumen del turno"
            aria-current={active === 'home' ? 'page' : undefined}
            onClick={event => { event.preventDefault(); goHome() }}>
            <Icon name="mark" />Urgencia Boxes
          </a>
          <div className="clinical-label">Operación</div>
          <nav aria-label="Vistas">
            {placeNames.map((name) => (
              <button key={name} type="button" aria-current={active === name ? 'page' : undefined} onClick={() => go(seen[name] ?? places[name].parts[0])}>
                <Icon name={places[name].icon} />
                <span>{places[name].label}</span>
                {counts[name] > 0 && <em aria-hidden="true">{counts[name]}</em>}
              </button>
            ))}
          </nav>
          <div className="clinical-label">Herramientas</div>
          <div className="tools" inert={isCovered}>
            {toolNames.map(name => (
              <button
                key={name}
                type="button"
                id={`open-${name}`}
                className="secondary"
                aria-label={name === 'file' ? 'Importar archivo' : undefined}
                aria-expanded={tool === name}
                aria-current={tool === name ? 'page' : undefined}
                aria-controls={`page-${name}`}
                onClick={() => open(name)}
              >
                {name === 'event' && <><Icon name="addUser" /><span>Registrar<span className="clinical-long" aria-hidden="true"> evento</span></span></>}
                {name === 'clock' && <><Icon name="clock" /><span>Reloj<span className="clinical-long" aria-hidden="true"> de turno</span></span></>}
                {name === 'file' && <><Icon name="upload" /><span>Importar<span className="clinical-long"> archivo</span></span></>}
              </button>
            ))}
          </div>
        </div>
        <SessionExit inert={isCovered} />
        <div className="clinical-sidebar-footer" inert={isCovered}>
          <ShiftGuide />
          <ShiftFacts inert={isCovered} />
          <p><Icon name="flask" /> Solo datos ficticios</p>
        </div>
      </header>
      <div className="clinical-top" inert={isCovered}>
        <div className="search" inert={isCovered}>
          <label htmlFor={searchId} className="visually-hidden">Buscar en la cola</label>
          <Icon name="search" />
          <input
            id={searchId}
            type="search"
            placeholder="Buscar paciente"
            autoComplete="off"
            spellCheck={false}
            aria-keyshortcuts="Control+K Meta+K"
            value={wanted}
            onChange={({ target }) => {
              setSearch({ runId, text: target.value })
              setTool(undefined)
              setPart('queue')
            }}
            onKeyDown={goToFirstVisit}
          />
          <kbd aria-hidden="true">{/Mac/.test(navigator.platform) ? '⌘ K' : 'Ctrl K'}</kbd>
        </div>
        <ClinicalTools clock={() => open('clock')} notices={() => go('alerts')} />
      </div>
      <div className="content">
        <div
          ref={viewport}
          className="places"
          inert={isCovered}
          onFocus={({ target }) => { held.current = target }}
          onBlur={() => { held.current = undefined }}
        >
          <ShiftNotices goToTitle={goToTitle} />
          {!home && !tool && <SectionBanner name={place} />}
          {!tool && place === 'queue' && <div className="clinical-overview">
            {home && <ShiftBanner empty={empty} arrive={() => prepare('llegada', {})} viewQueue={() => go('queue')} />}
            <ClinicalMetrics />
          </div>}
          {placeNames.map((name) => {
            const { label, parts } = places[name]
            const summary = home && name === 'queue' && !empty
            const withTargets = home && name === 'queue'
            return (
              <div key={name} hidden={!!tool || name !== place} className={withTargets ? 'clinical-pair' : 'clinical-body'}>
                <section className={`place ${name}`} aria-labelledby={headingOf(name)} hidden={!!tool || name !== place || summary}>
                  <header>
                    <div className="clinical-heading">
                      <h2 id={headingOf(name)} tabIndex={-1} aria-label={name === 'scenarios' ? label : undefined}>
                        {name === 'scenarios' ? (part === 'shift' ? 'Cambiar de turno' : 'Casos de prueba') : label}
                      </h2>
                      {name === 'queue' && <span aria-hidden="true"> de espera <span className="clinical-count">{counts.queue}</span></span>}
                    </div>
                    {name === 'queue'
                      ? <Choices label="Ver la cola como" options={layouts} chosen={layout} choose={setLayout} />
                      : (
                        <Choices
                          label={`Partes de ${label}`}
                          options={parts.map((each) => [each, partLabels[each]] as const)}
                          chosen={seen[name] ?? parts[0]}
                          choose={next => { show(next); if (viewport.current) viewport.current.scrollTop = 0 }}
                        />
                      )}
                  </header>
                  {parts.map((each) => <div key={each} className="part" hidden={each !== (seen[name] ?? parts[0])}>{content[each]}</div>)}
                </section>
                {summary && <QueueSummary viewQueue={() => go('queue')} />}
                {withTargets && <ShiftTargets />}
              </div>
            )
          })}
          {toolNames.map(name => (
            <section
              key={name}
              id={`page-${name}`}
              className="tool"
              aria-labelledby={titleOf(name)}
              hidden={name !== tool}
              onKeyDown={event => {
                if (event.key === 'Escape' && !event.defaultPrevented) close(name)
              }}
            >
              {name === tool && <SectionBanner name={name} headingId={titleOf(name)} />}
              <div className="tool-body">
                <div className="tool-actions">
                  <span>Al cerrar vuelves {home ? 'al resumen del turno' : 'a ' + places[place].label}.</span>
                  <button type="button" className="secondary tool-return" aria-label={`Cerrar ${tools[name].toLowerCase()}`} onClick={() => close(name)}>
                    <Icon name="close" />Cerrar
                  </button>
                </div>
                <div className="tool-content">{toolContent[name]}</div>
              </div>
            </section>
          ))}
        </div>
        <div className="panel-side" hidden={!showsDetail}>
          <div ref={setPanel} hidden={!showsDetail} />
        </div>
      </div>
    </>
  )
}
