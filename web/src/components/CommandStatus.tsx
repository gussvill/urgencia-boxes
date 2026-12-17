import type { ServiceFailure } from '../api/client'
import { refusalText } from '../lib/labels'
import { useShift } from '../state/context'
import type { Command } from '../state/useCommand'

interface CommandStatusProps<Input> {
  command: Command<Input>
  /** The element that explains why the action cannot be sent again, while something prevents it. */
  blockId?: string | undefined
}

/** What happened with the last action of a form. The live region of the page announces it, not this text. */
export function CommandStatus<Input>({ command, blockId }: CommandStatusProps<Input>) {
  const { step } = command
  if (step.name === 'sending') return <p className="notice">Enviando. El servicio todavía no confirma la acción.</p>
  if (step.name === 'refused') return <Refusal failure={step.failure} />
  if (step.name === 'idle') return null
  return (
    <div className="notice warning">
      <p>No sabemos si el servicio aplicó esta acción.</p>
      {step.finding && <p>{step.finding}</p>}
      <div className="actions">
        <button type="button" className="secondary" onClick={() => void command.check()}>Consultar antes de reenviar</button>
        {step.checked && (
          <>
            <button
              type="button"
              className="secondary"
              aria-disabled={Boolean(blockId)}
              aria-describedby={blockId}
              onClick={() => { if (!blockId) void command.resend() }}
            >
              Reenviar la misma acción
            </button>
            <button type="button" className="secondary" onClick={command.dismiss}>Dar por terminada</button>
          </>
        )}
      </div>
    </div>
  )
}

export function Refusal({ failure }: { failure: ServiceFailure }) {
  const shift = useShift()
  return (
    <div className="notice error">
      <p>{refusalText(failure, shift.canConfirm())}</p>
      {failure.detail && <p>Detalle del servicio: {failure.detail}</p>}
      <p>{`Código ${failure.code}${failure.traceId ? ` · Referencia ${failure.traceId}` : ''}`}</p>
    </div>
  )
}
