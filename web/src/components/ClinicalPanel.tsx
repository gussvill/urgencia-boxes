import { useEffect, useRef, useState } from 'react'
import { useOpenShift } from '../state/context'
import { urgencyOf } from '../lib/labels'
import targets from '../lib/shiftTargets.json'
import { Category } from './parts'
import { Icon } from './Icon'
import { showDuration } from '../lib/time'
import ambulance from '../assets/ambulance-night.webp'

const date = new Intl.DateTimeFormat('es-CL', { day: 'numeric', month: 'short', year: 'numeric', timeZone: 'America/Santiago' })

const time = new Intl.DateTimeFormat('es-CL', { hour: '2-digit', minute: '2-digit', hourCycle: 'h23', timeZone: 'America/Santiago' })

function SantiagoClock({ open }: { open: () => void }) {
  const [instant, setInstant] = useState(() => new Date())
  useEffect(() => {
    let timer: number
    function update() {
      window.clearTimeout(timer)
      const current = new Date()
      setInstant(current)
      timer = window.setTimeout(update, 60000 - current.getTime() % 60000)
    }
    update()
    document.addEventListener('visibilitychange', update)
    return () => {
      window.clearTimeout(timer)
      document.removeEventListener('visibilitychange', update)
    }
  }, [])
  return <button className="quiet santiago-clock" type="button" onClick={open} title="Hora actual de Santiago · Abrir reloj del turno simulado">
    <Icon name="clock" />
    <time dateTime={instant.toISOString()}>
      <small>Hora real<span> · Santiago</span></small>
      <b>{time.format(instant)}</b>
    </time>
    <span className="today">{date.format(instant)}</span>
    <small className="visually-hidden">Abrir reloj del turno simulado.</small>
  </button>
}

export function ClinicalTools({ clock, notices }: { clock: () => void; notices: () => void }) {
  const { run: { alerts } } = useOpenShift()
  return <div className="clinical-tools">
    <SantiagoClock open={clock} />
    <button className="quiet" type="button" onClick={notices} aria-label={`Consultar avisos del turno (${alerts.items.length})`}>
      <Icon name="bell" />{alerts.items.length > 0 && <i />}
    </button>
  </div>
}

export function ShiftBanner({ empty, arrive, viewQueue }: { empty: boolean; arrive: () => void; viewQueue: () => void }) {
  const [paused, setPaused] = useState(false)
  const { lost, changedElsewhere, changing, unresolved, run: { queue } } = useOpenShift()
  const replay = queue.mode === 'replay'
  const ready = !lost && !changedElsewhere && !changing && !unresolved
  return <div className="clinical-banner" data-still={paused} data-ready={ready}>
    <div className="clinical-illustration" aria-hidden="true">
      <img width="1536" height="1024" alt="" src={ambulance}/>
      <i className="beacon-red"/><i className="beacon-blue"/>
      <i className="headlights"/><i className="fog-lights"/>
    </div>
    <span className="clinical-live">{!ready ? 'Revisa el estado del turno' : replay ? 'Reproducción · Solo lectura' : 'Turno activo'}</span>
    <strong id="shift-home" tabIndex={-1}>Consola de urgencia</strong>
    <p>{!ready ? 'Consulta los avisos del turno.' : replay ? 'Consulta la cola y las atenciones de la jornada importada.'
      : empty ? 'Todo listo para registrar la primera llegada.' : 'Revisa la cola, las atenciones y los avisos del turno.'}</p>
    {replay || !empty
      ? <button className="clinical-arrive" type="button" onClick={viewQueue}>Ver cola de espera<Icon name="next" /></button>
      : <button className="clinical-arrive" type="button" onClick={arrive}><Icon name="plus" />Registrar una llegada</button>}
    <button className="clinical-motion" type="button" aria-label={paused ? 'Reanudar luces' : 'Pausar luces'} onClick={() => setPaused(!paused)}>
      <Icon name={paused ? 'play' : 'pause'} />
    </button>
  </div>
}

/** Show a short preview in the order supplied by the service. */
export function QueueSummary({ viewQueue }: { viewQueue: () => void }) {
  const { run: { queue: { items } } } = useOpenShift()
  return <section className="place queue-summary" aria-labelledby="summary-queue">
    <header>
      <h2 id="summary-queue">Cola de espera <span className="clinical-count">{items.length}</span></h2>
      <button type="button" className="secondary" onClick={viewQueue}>Abrir cola <Icon name="next" /></button>
    </header>
    {items.length ? <ol>
      {items.slice(0, 5).map(visit => <li key={visit.visitId}>
        <Category value={visit.category} />
        <strong>{visit.patientId}</strong>
        <span>{showDuration(visit.waitSeconds)} de espera</span>
      </li>)}
    </ol> : <p className="nobody">La cola está vacía.</p>}
  </section>
}

const metrics = [
  ['clipboard', 'Sin triaje', 'Llegadas registradas que aún no tienen una categoría asignada.'],
  ['seated', 'En espera', 'Visitas clasificadas que siguen en la cola, incluidas las que tienen un box pendiente.'],
  ['occupied', 'En atención', 'Visitas que ya iniciaron la atención y todavía no tienen alta ni hospitalización.'],
  ['alarm', 'Fuera de plazo', 'De las visitas en espera, las que ya superaron el tiempo objetivo de su categoría original.'],
] as const

export function ClinicalMetrics() {
  const { run: { queue } } = useOpenShift()
  const values = [queue.waitingTriage.length, queue.items.length, queue.inCare.length, queue.items.filter(visit => visit.excessSeconds > 0).length]
  return <dl className="clinical-metrics" aria-label="Resumen del turno">
    {metrics.map(([icon, label, hint], i) => (
      <div key={icon} title={hint} className={i === 3 && values[i] ? 'has-late' : undefined}>
        <dt><span><Icon name={icon} /></span>{label}</dt>
        <dd>{values[i]}</dd>
      </div>
    ))}
  </dl>
}

export function ShiftGuide({ compact = false }: { compact?: boolean }) {
  const ref = useRef<HTMLDialogElement>(null)
  return <>
    <button className="quiet clinical-help" type="button" onClick={() => ref.current?.showModal()} aria-label={compact ? 'Explicar tiempos objetivo' : 'Guía de turno'}>
      <Icon name="help"/>{!compact && 'Guía de turno'}
    </button>
    <dialog ref={ref} className="clinical-guide" aria-label="Guía del turno">
      <header><h2>Guía del turno</h2><button type="button" className="quiet" onClick={() => ref.current?.close()} aria-label="Cerrar guía"><Icon name="close"/></button></header>
      {metrics.map(([,label,hint]) => <p key={label}><strong>{label}</strong>{hint}</p>)}
      <p>El plazo comienza con el triaje y termina al iniciar la atención. Si la prioridad sube, se conserva el objetivo original.</p>
      <small>Tiempos ficticios para la simulación. No deben usarse como indicación clínica.</small>
    </dialog>
  </>
}

export function ShiftTargets() {
  return <aside className="clinical-targets" aria-label="Objetivos por categoría">
    <header><h3>Tiempos objetivo</h3><ShiftGuide compact /></header>
    {targets.minutesByCategory.map((minutes, i) => <div key={i}>
      <Category value={i + 1}/><span>{urgencyOf(i + 1)}</span><small>{minutes ? minutes + ' min' : 'Inmediato'}</small>
    </div>)}
    <footer>Desde el triaje hasta la atención</footer>
  </aside>
}
