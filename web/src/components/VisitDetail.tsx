import { useLayoutEffect, useRef } from 'react'
import type { QueueItem } from '../api/contract'
import { boxOf, distance, margin, standing } from '../lib/labels'
import { after, showDuration, showTime } from '../lib/time'
import { isNarrow } from '../state/useNarrow'
import { Icon, type IconName } from './Icon'
import { Category, Facts } from './parts'
import { Raise, type Prepare } from './QueueView'

interface VisitDetailProps {
  visit: QueueItem
  position: number
  now: string
  prepare: Prepare | undefined
  close: () => void
}

/** Who the visit is, why it stands where it does and what can be done with it. */
export function VisitDetail({ visit, position, now, prepare, close }: VisitDetailProps) {
  const heading = useRef<HTMLHeadingElement>(null)
  // On a narrow screen the detail goes over the queue, so the keyboard and the reader go there.
  useLayoutEffect(() => {
    if (isNarrow()) heading.current?.focus()
  }, [])
  const late = visit.excessSeconds > 0
  return (
    <section aria-label={`Detalle de ${visit.patientId}`}>
      <header>
        <h2 ref={heading} tabIndex={-1}>{visit.patientId}</h2>
        <Category value={visit.category} />
        <Raise visit={visit} />
        <button type="button" className="quiet" aria-label="Cerrar el detalle" onClick={close}><Icon name="close" /></button>
      </header>
      <p>{standing(visit)}</p>
      {visit.escalated && <p className="reason">{visit.reason ?? visit.escalationReason}</p>}
      {prepare && (
        <button type="button" onClick={() => prepare('inicio_atencion', { paciente: visit.patientId, box: visit.box ?? '' })}>Preparar inicio de atención</button>
      )}
      <Facts
        entries={[
          ['Espera', showDuration(visit.waitSeconds)],
          ['Objetivo', visit.targetSeconds === 0 ? 'Inmediato' : showDuration(visit.targetSeconds)],
          [late ? 'Exceso' : 'Margen', margin(visit)],
          ['Lugar en la cola', position],
          ['Box', boxOf(visit)],
        ]}
      />
      <h3>Su espera</h3>
      <dl className="timeline">
        <Moment icon="flag" name={`Triage en C${visit.originalCategory}`} at={visit.triageAt} now={now} />
        {visit.targetSeconds > 0 && (
          <Moment icon="clock" name={late ? 'Venció su objetivo' : 'Vence su objetivo'} at={after(now, -distance(visit))} now={now} tone={late ? 'late' : 'ahead'} />
        )}
        {visit.escalatedAt && <Moment icon="up" name="Ascenso detectado" at={visit.escalatedAt} now={now} tone="raised" />}
      </dl>
    </section>
  )
}

function Moment({ icon, name, at, now, tone }: { icon: IconName; name: string; at: string; now: string; tone?: string }) {
  return (
    <div className={tone}>
      <dt><Icon name={icon} />{name}</dt>
      <dd>{showTime(at, now)}</dd>
    </div>
  )
}
