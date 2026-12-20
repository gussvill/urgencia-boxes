import { useState } from 'react'
import { BannerDrawing } from './BannerDrawing'
import { Icon } from './Icon'
import ambulance from '../assets/ambulance-night.webp'
import floor from '../assets/hospital-floor.webp'
import doctor from '../assets/doctor-alerts.webp'
import consoleRoom from '../assets/emergency-room.webp'
import file from '../assets/shift-import.svg?no-inline'
import triage from '../assets/triage-desk.webp'
import dawn from '../assets/dawn-shift.webp'
import { useOpenShift } from '../state/context'
import './SectionBanner.css'

const scenes = { queue: ambulance, boxes: floor, news: doctor, scenarios: consoleRoom, file, event: triage, clock: dawn }

function Scene({ name }: { name: keyof typeof scenes }) {
  return <span className="scene-art" data-scene={name} aria-hidden="true">
    <span className="scene-frame">
      <img src={scenes[name]} alt="" />
      {name === 'queue' ? <>
        <i className="beacon-red" /><i className="beacon-blue" /><i className="headlights" /><i className="fog-lights" />
      </> : <>
        <i className="scene-light" />
        <i className="scene-detail" />
      </>}
    </span>
  </span>
}

export function SectionBanner({ name, headingId }: { name: keyof typeof scenes; headingId?: string }) {
  const [paused, setPaused] = useState(false)
  const { run: { queue, alerts } } = useOpenShift()
  const boxes = new Set(queue.inCare.map(visit => visit.box)).size
  const [title, summary] = ({
    queue: ['Cola de espera', `${queue.items.length} en espera · ${queue.items.filter(visit => visit.excessSeconds > 0).length} fuera de plazo`],
    boxes: ['Boxes', `${queue.inCare.length} en atención · ${boxes} ${boxes === 1 ? 'box en uso' : 'boxes en uso'}`],
    news: ['Avisos', alerts.items.length === 1 ? '1 aviso en el turno' : `${alerts.items.length} avisos en el turno`],
    scenarios: ['Escenarios', 'Casos de prueba y jornada completa'],
    event: ['Registrar un evento', 'Registra una llegada, el triaje, la atención o el egreso.'],
    clock: ['Reloj del turno', 'Avanza la hora simulada para revisar esperas y alertas.'],
    file: ['Importar archivo', 'Reproduce una jornada desde un archivo JSONL'],
  } as const)[name]
  return <div className="section-banner" data-still={paused}>
    <BannerDrawing name={name} />
    <Scene key={name} name={name} />
    <div>
      <small>{headingId ? 'Herramientas' : name === 'scenarios' ? 'Simulación' : queue.mode === 'live' ? 'Turno activo' : 'Reproducción · Solo lectura'}</small>
      {headingId ? <h2 id={headingId} tabIndex={-1}>{title}</h2> : <strong>{title}</strong>}
      <span>{summary}</span>
    </div>
    <button type="button" className="banner-motion" aria-label={paused ? 'Reanudar animación de cabecera' : 'Pausar animación de cabecera'} onClick={() => setPaused(!paused)}>
      <Icon name={paused ? 'play' : 'pause'} />
    </button>
  </div>
}
