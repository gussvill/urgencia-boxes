import { useId, useImperativeHandle, useRef, useState, type Ref } from 'react'
import { isPartial } from '../lib/news'
import { showInstant } from '../lib/time'
import { useOpenShift, useShift } from '../state/context'
import { originTexts } from '../state/origin'
import { blockOf, checkRun } from '../state/shift'
import { useCommand } from '../state/useCommand'
import { CommandStatus } from './CommandStatus'
import { Confirmation, Facts } from './parts'

export interface SwitcherHandle {
  /** Asks for another shift with this one already chosen. Nothing changes until the person confirms. */
  ask: (scenario: Scenario) => void
}

/** Which shift is on the screen, how recent it is and what can replace it. */
export function ShiftHeader({ switcher }: { switcher: Ref<SwitcherHandle> }) {
  const shift = useShift()
  const { run: { runId, origin, queue } } = useOpenShift()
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
        <RunSwitcher key={runId} ref={switcher} />
      </div>
      {origin === 'unknown' && (
        <p className="hint">Esta pestaña no inició el turno y el servicio no informa si viene de un ejemplo.</p>
      )}
    </>
  )
}

/** What the person has to know before trusting the view below. */
export function ShiftNotices({ goToTitle }: { goToTitle: () => void }) {
  const shift = useShift()
  const id = useId()
  const { run, lost, changedElsewhere, unresolved } = useOpenShift()
  const { queue } = run
  return (
    <>
      {isPartial(run) && (
        <p className="notice">
          El servicio todavía no termina de procesar el archivo. La cola y las alertas pueden estar incompletas.
        </p>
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
          {/* An action without a result may have reached the active run, and leaving would forget it (SCN-032). */}
          <button
            type="button"
            aria-disabled={unresolved}
            aria-describedby={unresolved ? `${id}-unresolved` : undefined}
            onClick={() => {
              if (unresolved) return
              goToTitle()
              shift.showActiveRun()
            }}
          >
            Ver el turno activo
          </button>
          {unresolved && <p id={`${id}-unresolved`} className="hint">{unresolvedBeforeLeaving}</p>}
        </div>
      )}
    </>
  )
}

const unresolvedBeforeLeaving =
  'Hay una acción sin resultado conocido y puede haberse aplicado al turno activo. Espera su respuesta o resuélvela en su formulario antes de verlo.'

const scenarios = [
  { name: 'empty', label: 'Turno vacío', about: 'Operación en vivo, sin visitas y con el reloj al inicio.' },
  { name: 'queue', label: 'Ejemplo aislado de las 11:05', about: 'Cuatro visitas de ejemplo. No se mezclan con la operación en vivo.' },
  { name: 'saturation', label: 'Ejemplo de saturación', about: 'Un turno de ejemplo para observar las alertas.' },
] as const

export type Scenario = (typeof scenarios)[number]['name']

function RunSwitcher({ ref }: { ref: Ref<SwitcherHandle> }) {
  const shift = useShift()
  const open = useOpenShift()
  const id = useId()
  const trigger = useRef<HTMLButtonElement>(null)
  const [asking, setAsking] = useState(false)
  const [scenario, setScenario] = useState<Scenario>('empty')
  const command = useCommand<Scenario, void>({
    send: (name, key) => shift.startScenario(name, key),
    check: () => checkRun(shift),
  })
  const block = blockOf(open, 'open', command.busy)
  const stopped = Boolean(block) || command.busy

  useImperativeHandle(ref, () => ({
    ask(wanted) {
      if (stopped) return trigger.current?.focus()
      setScenario(wanted)
      setAsking(true)
    },
  }))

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
        <Confirmation
          title="Confirmar otro turno"
          accept="Iniciar este turno"
          onAccept={() => {
            leave()
            if (!stopped) void command.run(scenario)
          }}
          onLeave={leave}
        >
          {scenarios.map(({ name, label, about }) => (
            <div key={name} className="choice">
              <input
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
        </Confirmation>
      )}
      <CommandStatus command={command} />
    </div>
  )
}
