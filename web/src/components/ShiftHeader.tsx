import { useId, useImperativeHandle, useRef, useState, type Ref } from 'react'
import { isPartial } from '../lib/news'
import { showInstant } from '../lib/time'
import { useOpenShift, useShift } from '../state/context'
import { originTexts } from '../state/origin'
import { blockOf, checkRun } from '../state/shift'
import { useCommand } from '../state/useCommand'
import { CommandStatus } from './CommandStatus'
import { Icon } from './Icon'
import { Confirmation, Facts } from './parts'

export interface SwitcherHandle {
  /** Asks for another shift with this one already chosen. Nothing changes until the person confirms. */
  ask: (scenario: Scenario) => void
}

/** Which shift is on the screen and how recent it is. */
export function ShiftFacts({ inert }: { inert: boolean }) {
  const shift = useShift()
  const { run: { origin, queue } } = useOpenShift()
  const [day, time] = showInstant(queue.simulatedAt).split(' ')
  return (
    <div className="shift" role="group" aria-labelledby="shift-status" data-origin={origin} inert={inert}>
      <div className="shift-heading">
        <strong id="shift-status">Estado del turno</strong>
        <button type="button" className="quiet" onClick={() => void shift.refresh()}><Icon name="refresh" />Actualizar</button>
      </div>
      <dl className="shift-data">
        <div>
          <dt>Hora simulada del turno</dt>
          <dd><time dateTime={queue.simulatedAt}>{day}{' '}<b>{time}</b></time></dd>
        </div>
        <div>
          <dt className="visually-hidden">Tipo de turno</dt>
          <dd className="shift-mode">{originTexts[origin]}</dd>
        </div>
      </dl>
      <details>
        <summary>Detalles técnicos</summary>
        <Facts entries={[['Revisión', queue.revision]]} />
        {origin === 'unknown' && (
          <p className="hint">Esta pestaña no inició el turno y el servicio no informa si viene de un ejemplo.</p>
        )}
      </details>
    </div>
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

interface RunSwitcherProps {
  ref: Ref<SwitcherHandle>
  /** The service opened the shift that was asked for. */
  started: () => void
}

/** Opens another shift in the place of the visible one. */
export function RunSwitcher({ ref, started }: RunSwitcherProps) {
  const shift = useShift()
  const open = useOpenShift()
  const id = useId()
  const trigger = useRef<HTMLButtonElement>(null)
  const [asking, setAsking] = useState(false)
  const [scenario, setScenario] = useState<Scenario>('empty')
  const command = useCommand<Scenario, void>({
    async send(name, key) {
      await shift.startScenario(name, key)
      started()
    },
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
    <div className="panel">
      <h3>Empezar otro turno</h3>
      <p>Un turno vacío para operar, o un ejemplo con visitas para mirar cómo se ordena la cola.</p>
      <button
        ref={trigger}
        type="button"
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
