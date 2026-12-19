import type { Alert, QueueItem } from '../api/contract'
import { alertTypes } from '../lib/labels'
import { showTime } from '../lib/time'
import { useOpenShift } from '../state/context'
import { Icon, type IconName } from './Icon'

const icons: Record<Alert['type'], IconName> = { overdue: 'clock', saturation: 'people', pending_box: 'bed', box_conflict: 'bed' }

/** The alerts that the service raised, the most recent one first. The console deduces none. */
export function AlertsView({ show }: { show: (visit: QueueItem) => void }) {
  const { run: { alerts, queue: { items, simulatedAt } } } = useOpenShift()
  if (alerts.items.length === 0) return <p className="nobody">El turno no tiene alertas.</p>
  return (
    <ol className="feed" aria-label="Alertas del turno">
      {alerts.items.toReversed().map(({ type, patientId, visitId, box, at, reason }) => {
        const waiting = items.find((visit) => (visitId ? visit.visitId === visitId : visit.patientId === patientId))
        return (
          <li key={[type, patientId, visitId, box, at].join()} className={type}>
            <Icon name={icons[type]} />
            <div>
              <strong>{alertTypes[type]}</strong>
              {patientId && <span>{patientId}</span>}
              {box && <span>{box}</span>}
              <time>{showTime(at, simulatedAt)}</time>
              {reason && <span>{reason}</span>}
            </div>
            {waiting && (
              <button type="button" className="secondary" onClick={() => show(waiting)}>
                Ver en la cola<span className="visually-hidden">{`: ${waiting.patientId}`}</span>
              </button>
            )}
          </li>
        )
      })}
    </ol>
  )
}
