import { useId, useState } from 'react'
import { limits, type Clock } from '../api/contract'
import { alertText } from '../lib/labels'
import { instantOf, secondsBetween, showInstant } from '../lib/time'
import { useOpenShift, useShift } from '../state/context'
import { blockOf } from '../state/shift'
import { useCommand } from '../state/useCommand'
import { CommandStatus } from './CommandStatus'
import { Field } from './parts'

const steps = [
  { seconds: 1, label: 'Avanzar 1 segundo' },
  { seconds: 300, label: 'Avanzar 5 minutos' },
  { seconds: 3600, label: 'Avanzar 1 hora' },
  { seconds: 7200, label: 'Avanzar 2 horas' },
]

/** Moves the clock of the shift. The raises and the alerts that follow are the answer of the service. */
export function ClockView() {
  const shift = useShift()
  const open = useOpenShift()
  const { alerts, queue: { simulatedAt } } = open.run
  const blockId = useId()
  const block = blockOf(open, 'change')
  const [seconds, setSeconds] = useState('')
  const [until, setUntil] = useState('')
  const [errors, setErrors] = useState<{ seconds?: string; until?: string }>({})
  const [reached, setReached] = useState<string>()

  const command = useCommand<{ seconds: number; from: string }, Clock>({
    send: (input, key) => shift.advanceClock(input.seconds, key),
    async check({ from }) {
      const now = (await shift.readAgain()).run.queue.simulatedAt
      return {
        finding: secondsBetween(from, now) === 0
          ? `El reloj sigue en ${showInstant(now)}. Puedes reenviar la acción: conserva su clave y no se aplicará dos veces.`
          : `El reloj marcaba ${showInstant(from)} y ahora marca ${showInstant(now)}. Si ese avance es el tuyo, da la acción por terminada.`,
      }
    },
    async onDone({ now }) {
      await shift.refresh()
      setReached(now)
      shift.announce(`Reloj avanzado a ${showInstant(now)}.`)
    },
    announce: shift.announce,
  })

  function advance(amount: number) {
    if (block || command.busy) return
    setErrors({})
    setReached(undefined)
    void command.run({ seconds: amount, from: simulatedAt })
  }

  function advanceSeconds() {
    const amount = /^\d+$/.test(seconds.trim()) ? Number(seconds) : NaN
    if (amount >= limits.advance.minimum && amount <= limits.advance.maximum) return advance(amount)
    setErrors({ seconds: `Escribe un número entero de ${limits.advance.minimum} a ${limits.advance.maximum}.` })
  }

  function advanceUntil() {
    const instant = instantOf(until.trim())
    const amount = instant === undefined ? NaN : secondsBetween(simulatedAt, instant)
    if (amount >= limits.advance.minimum && amount <= limits.advance.maximum) return advance(amount)
    if (Number.isNaN(amount)) return setErrors({ until: 'Escribe una fecha y hora existentes, como 2026-12-16 11:00:01.' })
    setErrors({
      until: amount > 0
        ? `Cada avance admite ${limits.advance.maximum} segundos como máximo. Elige una hora más cercana.`
        : 'Elige una hora posterior a la del turno.',
    })
  }

  const state = { 'aria-disabled': Boolean(block) || command.busy, 'aria-describedby': block ? blockId : undefined }
  return (
    <div className="columns">
      <div className="panel">
        <div className="actions">
          {steps.map((step) => (
            <button key={step.seconds} type="button" {...state} onClick={() => advance(step.seconds)}>{step.label}</button>
          ))}
        </div>
        <form className="inline" noValidate onSubmit={(event) => { event.preventDefault(); advanceSeconds() }}>
          <Field label="Segundos" hint="Por ejemplo 299." error={errors.seconds}>
            {(field) => <input {...field} inputMode="numeric" autoComplete="off" value={seconds} onChange={(event) => setSeconds(event.target.value)} />}
          </Field>
          <button type="submit" {...state}>Avanzar segundos</button>
        </form>
        <form className="inline" noValidate onSubmit={(event) => { event.preventDefault(); advanceUntil() }}>
          <Field label="Avanzar hasta" hint="AAAA-MM-DD HH:MM:SS, hora de Santiago." error={errors.until}>
            {(field) => <input {...field} autoComplete="off" value={until} onChange={(event) => setUntil(event.target.value)} />}
          </Field>
          <button type="submit" {...state}>Avanzar hasta esa hora</button>
        </form>
        {block && <p id={blockId} className="notice">{block}</p>}
        <CommandStatus command={command} />
        {reached && <p className="result">{`El reloj del turno marca ${showInstant(reached)}.`}</p>}
      </div>
      <section className="panel">
        <h3 id="alerts">Alertas del turno</h3>
        {alerts.items.length === 0 ? <p>El turno no tiene alertas.</p> : (
          <ol aria-labelledby="alerts">
            {alerts.items.map((alert) => {
              const text = alertText(alert)
              return <li key={text}>{text}</li>
            })}
          </ol>
        )}
      </section>
    </div>
  )
}
