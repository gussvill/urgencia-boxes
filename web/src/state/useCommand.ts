import { useEffect, useRef, useState } from 'react'
import type { ServiceFailure } from '../api/client'
import { useShift } from './context'
import { failureOf } from './shift'

/** How long an answer takes before the page says that it is still waiting. */
const slow = 2_000

export type Step =
  | { name: 'idle' }
  | { name: 'sending' }
  | { name: 'refused'; failure: ServiceFailure }
  /** Nobody knows if the service applied the action. `finding` is what the check found, if there was one. */
  | { name: 'uncertain'; finding: string | undefined; checked: boolean }

export interface Action<Input, Result> {
  send: (input: Input, key: string) => Promise<Result>
  /** Looks for the effect of an uncertain action without repeating it. */
  check: (input: Input) => Promise<{ result: Result } | { finding: string }>
  onDone?: (result: Result, input: Input) => void
  onRefused?: (failure: ServiceFailure, input: Input) => void
}

export interface Command<Input> {
  step: Step
  /** A new action cannot start while another one waits or has an unknown result. */
  busy: boolean
  run: (input: Input) => Promise<void>
  check: () => Promise<void>
  resend: () => Promise<void>
  dismiss: () => void
}

/**
 * Sends one action at a time. Each new action has its own key. An action without a known result keeps its key and its
 * content, so repeating it cannot apply it twice. Until its result is known, no other action of the page can start.
 */
export function useCommand<Input, Result>(action: Action<Input, Result>): Command<Input> {
  const { announce, hold } = useShift()
  const [step, setStep] = useState<Step>({ name: 'idle' })
  const busy = step.name === 'sending' || step.name === 'uncertain'
  const sent = useRef<{ input: Input; key: string } | undefined>(undefined)
  const waiting = useRef(false)
  // The form of a run leaves with it, and an answer that arrives later says nothing about the visible one (SCN-032).
  const present = useRef(true)
  useEffect(() => {
    present.current = true
    return () => { present.current = false }
  }, [])
  useEffect(() => (busy ? hold() : undefined), [busy, hold])
  useEffect(() => {
    if (step.name !== 'sending') return
    const timer = setTimeout(() => announce('La acción sigue en camino. El servicio todavía no la confirma.'), slow)
    return () => clearTimeout(timer)
  }, [step.name, announce])

  async function attempt(work: () => Promise<void>) {
    if (waiting.current) return
    waiting.current = true
    try {
      await work()
    } finally {
      waiting.current = false
    }
  }

  function finish(result: Result, input: Input) {
    if (!present.current) return
    action.onDone?.(result, input)
    sent.current = undefined
    setStep({ name: 'idle' })
  }

  async function deliver(delivery: { input: Input; key: string }) {
    sent.current = delivery
    setStep({ name: 'sending' })
    let result: Result
    try {
      result = await action.send(delivery.input, delivery.key)
    } catch (reason) {
      const failure = failureOf(reason)
      if (!present.current) return
      if (failure.uncertain) {
        setStep({ name: 'uncertain', finding: undefined, checked: false })
        announce('Falta confirmar la última acción. Revisa el mensaje junto a su formulario.')
      } else {
        sent.current = undefined
        setStep({ name: 'refused', failure })
        announce('La última acción no se aplicó. Revisa el mensaje junto a su formulario.')
        action.onRefused?.(failure, delivery.input)
      }
      return
    }
    finish(result, delivery.input)
  }

  return {
    step,
    busy,
    run: (input) => attempt(async () => {
      if (!sent.current) await deliver({ input, key: crypto.randomUUID() })
    }),
    check: () => attempt(async () => {
      const delivery = sent.current
      if (!delivery) return
      try {
        const answer = await action.check(delivery.input)
        if ('result' in answer) finish(answer.result, delivery.input)
        else setStep({ name: 'uncertain', finding: answer.finding, checked: true })
      } catch (reason) {
        failureOf(reason)
        setStep({ name: 'uncertain', finding: 'El servicio no respondió a la consulta. Inténtalo de nuevo.', checked: false })
      }
    }),
    resend: () => attempt(async () => {
      if (sent.current) await deliver(sent.current)
    }),
    dismiss() {
      if (waiting.current) return
      sent.current = undefined
      setStep({ name: 'idle' })
    },
  }
}
