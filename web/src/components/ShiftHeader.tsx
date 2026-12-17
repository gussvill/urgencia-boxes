import { useEffect, useId, useRef, useState } from 'react'
import { showInstant } from '../lib/time'
import { useOpenShift, useShift } from '../state/context'
import { originTexts } from '../state/origin'
import { blockOf, checkRun } from '../state/shift'
import { useCommand } from '../state/useCommand'
import { CommandStatus } from './CommandStatus'
import { Facts } from './parts'

/** Which shift is on the screen, how recent it is and what can replace it. */
export function ShiftHeader({ goToTitle }: { goToTitle: () => void }) {
  const shift = useShift()
  const open = useOpenShift()
  const { run: { origin, queue }, lost, changedElsewhere } = open
  return (
    <>
      <div className="shift">
        <Facts
          entries={[
            ['Hora del turno', showInstant(queue.simulatedAt)],
            ['Tipo de turno', originTexts[origin]],
            ['Revisión', queue.revision],
          ]}
        />
        <button type="button" className="secondary" onClick={() => void shift.refresh()}>Actualizar</button>
        <RunSwitcher />
      </div>
      {origin === 'unknown' && (
        <p className="hint">Esta pestaña no inició el turno y el servicio no informa si viene de un ejemplo.</p>
      )}
      {lost && (
        <p className="notice warning">
          {lost.status === undefined || lost.status >= 500
            ? `Sin conexión con el servicio. Los datos son de la revisión ${queue.revision}.`
            : `El servicio no entregó la última lectura (${lost.code}). Los datos son de la revisión ${queue.revision}.`}
        </p>
      )}
      {changedElsewhere && (
        <div className="notice warning">
          <p>El turno activo cambió fuera de esta página.</p>
          <p>Lo que ves es el turno anterior. Las acciones quedan detenidas hasta que decidas.</p>
          <button
            type="button"
            onClick={() => {
              goToTitle()
              shift.showActiveRun()
            }}
          >
            Ver el turno activo
          </button>
        </div>
      )}
    </>
  )
}

const scenarios = [
  { name: 'empty', label: 'Turno vacío', about: 'Operación en vivo, sin visitas y con el reloj al inicio.' },
  { name: 'queue', label: 'Ejemplo aislado de las 11:05', about: 'Cuatro visitas de ejemplo. No se mezclan con la operación en vivo.' },
  { name: 'saturation', label: 'Ejemplo de saturación', about: 'Un turno de ejemplo para observar las alertas.' },
] as const

type Scenario = (typeof scenarios)[number]['name']

function RunSwitcher() {
  const shift = useShift()
  const block = blockOf(useOpenShift(), 'open')
  const id = useId()
  const trigger = useRef<HTMLButtonElement>(null)
  const first = useRef<HTMLInputElement>(null)
  const [asking, setAsking] = useState(false)
  const [scenario, setScenario] = useState<Scenario>('empty')
  const command = useCommand<Scenario, void>({
    send: (name, key) => shift.startScenario(name, key),
    check: () => checkRun(shift),
    onDone: () => undefined,
    announce: shift.announce,
  })
  const stopped = Boolean(block) || command.busy

  useEffect(() => {
    if (asking) first.current?.focus()
  }, [asking])

  function leave() {
    setAsking(false)
    trigger.current?.focus()
  }

  return (
    <div className="switcher">
      <button
        ref={trigger}
        type="button"
        className="secondary"
        aria-expanded={asking}
        aria-disabled={stopped}
        aria-describedby={block ? `${id}-block` : undefined}
        onClick={() => { if (!stopped) setAsking(!asking) }}
      >
        Iniciar otro turno
      </button>
      {block && <p id={`${id}-block`} className="hint">{block}</p>}
      {asking && (
        <fieldset className="panel" onKeyDown={(event) => { if (event.key === 'Escape') leave() }}>
          <legend>Confirmar otro turno</legend>
          <p>El turno que ves deja de ser el activo. El servicio conserva su evidencia.</p>
          {scenarios.map(({ name, label, about }, index) => (
            <div key={name} className="choice">
              <input
                ref={index === 0 ? first : undefined}
                type="radio"
                id={`${id}-${name}`}
                name={id}
                checked={scenario === name}
                aria-describedby={`${id}-${name}-about`}
                onChange={() => setScenario(name)}
              />
              <div>
                <label htmlFor={`${id}-${name}`}>{label}</label>
                <p id={`${id}-${name}-about`} className="hint">{about}</p>
              </div>
            </div>
          ))}
          <div className="actions">
            <button
              type="button"
              onClick={() => {
                leave()
                void command.run(scenario)
              }}
            >
              Iniciar este turno
            </button>
            <button type="button" className="secondary" onClick={leave}>Cancelar</button>
          </div>
        </fieldset>
      )}
      <CommandStatus command={command} />
    </div>
  )
}
