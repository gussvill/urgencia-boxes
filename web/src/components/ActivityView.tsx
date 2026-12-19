import { causeWithCode, kindOf, step } from '../lib/labels'
import { showDuration, showInstant } from '../lib/time'
import { useOpenShift } from '../state/context'
import { Facts, Table, usePages } from './parts'

/** The trace of the shift, the most recent entry first. */
export function ActivityView() {
  const { run: { history } } = useOpenShift()
  const transitions = usePages(history.transitions.toReversed(), 'Transiciones')
  const notes = usePages(history.items.toReversed(), 'Anotaciones')
  return (
    <>
      <Facts
        entries={[
          ['Visitas que superaron su objetivo', history.metrics.overdueVisits],
          ['Exceso acumulado', showDuration(history.metrics.excessSeconds)],
          ['Intentos de reserva', history.metrics.attempts],
          ['Reintentos', history.metrics.retries],
        ]}
      />
      <section className="panel">
        {history.transitions.length === 0 ? <p>El turno no tiene transiciones.</p> : (
          <Table name="Transiciones" headings={['N.º', 'Hora', 'Visita', 'Cambio', 'Causa', 'Evento']}>
            {transitions.page.map((entry) => (
              <tr key={`${entry.sequence}-${entry.correlationId}`}>
                <td>{entry.sequence}</td>
                <td className="when">{showInstant(entry.at)}</td>
                <td>{entry.subject === 'operation' ? `Solicitud ${entry.operationId ?? ''} de ${entry.visitId}` : entry.visitId}</td>
                <td>{step(entry)}</td>
                <td>{entry.reason}</td>
                <td>{entry.correlationId}</td>
              </tr>
            ))}
          </Table>
        )}
        {transitions.pager}
      </section>
      <section className="panel">
        {history.items.length === 0 ? <p>El turno no tiene rechazos, duplicados ni observaciones.</p> : (
          <Table name="Otras anotaciones" headings={['Hora', 'Tipo', 'Paciente', 'Evento', 'Causa']}>
            {notes.page.map((note, index) => (
              <tr key={`${note.at}-${note.kind}-${note.eventId}-${index}`}>
                <td className="when">{showInstant(note.at)}</td>
                <td>{kindOf(note.kind)}</td>
                <td>{note.patientId}</td>
                <td>{note.eventId ?? note.operationId}</td>
                <td>{[note.attempt ? `Intento ${note.attempt}` : '', causeWithCode(note.reason)].filter(Boolean).join(' · ')}</td>
              </tr>
            ))}
          </Table>
        )}
        {notes.pager}
      </section>
    </>
  )
}
