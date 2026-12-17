import { call, ServiceFailure, type CallOptions } from '../api/client'
import type { Alerts, Evidence, History, Operations, Queue } from '../api/contract'
import { newsBetween, summary } from '../lib/news'
import { recallOrigin, rememberOrigin, type Origin } from './origin'

/** Everything that the service says about the active run. The console shows it and calculates none of it. */
export interface Run {
  runId: string
  origin: Origin
  queue: Queue
  alerts: Alerts
  history: History
  /** Only a replay has it, and the service may still be preparing it. */
  evidence: Evidence | undefined
}

export interface OpenShift {
  phase: 'open'
  run: Run
  /** The failure of the last reading, while the visible data belong to an earlier one. */
  lost: ServiceFailure | undefined
  /** Another page of the same session replaced the run. Nothing moves until the person decides. */
  changedElsewhere: boolean
  /** This page asked for another run and waits for it. */
  changing: boolean
}

export type State =
  | { phase: 'starting' }
  | { phase: 'unreachable' }
  | { phase: 'closed'; ended: boolean; opening: boolean; failure: ServiceFailure | undefined }
  | OpenShift

export interface News {
  id: number
  text: string
}

type Action = 'startScenario' | 'recordEvent' | 'importEvents' | 'advanceClock'
type Snapshot = { state: State; news: News[] }

const pace = 2_000
const slowest = 30_000
const remembered = 50

/**
 * Holds the active run of the session. SCN-032: every reading remembers the run that it was asked for, and its answer
 * is dropped when that run is no longer the active one or when the answer is older than the visible revision.
 */
export function createShift() {
  let snapshot: Snapshot = { state: { phase: 'starting' }, news: [] }
  let csrfToken: string | undefined
  let delay = pace
  let timer: ReturnType<typeof setTimeout> | undefined
  let running = false
  let lastNews = 0
  const listeners = new Set<() => void>()

  function publish(state: State, news: string[] = []) {
    const added = news.map((text) => ({ id: (lastNews += 1), text }))
    snapshot = { state, news: [...snapshot.news, ...added].slice(-remembered) }
    listeners.forEach((listener) => listener())
  }

  /** Changes the open shift, if there is one. */
  function patch(change: Partial<Omit<OpenShift, 'phase'>>, news: string[] = []) {
    if (snapshot.state.phase === 'open') publish({ ...snapshot.state, ...change }, news)
  }

  const open = () => (snapshot.state.phase === 'open' ? snapshot.state : undefined)

  function close(ended: boolean, failure?: ServiceFailure) {
    csrfToken = undefined
    publish({ phase: 'closed', ended, opening: false, failure })
  }

  /** Reads the session again. Without an active run there is nothing to show. */
  async function readSession(): Promise<boolean> {
    const session = await call('getBootstrap')
    csrfToken = session.csrfToken
    return 'runId' in session
  }

  async function readEvidence(runId: string): Promise<Evidence | undefined> {
    try {
      return await call('readEvidence', { params: { runId } })
    } catch (reason) {
      // The service may publish the evidence after the run. Any other failure counts as a lost reading.
      if (reason instanceof ServiceFailure && reason.status === 404) return undefined
      throw reason
    }
  }

  /** Makes the active run of the session the visible one, all of it at once. */
  async function enter(origin?: Origin): Promise<void> {
    const [queue, alerts, history] = await Promise.all([call('readQueue'), call('readAlerts'), call('readHistory')])
    const { runId } = queue
    if (alerts.runId !== runId || history.runId !== runId) throw new ServiceFailure('run_changed')
    if (origin) rememberOrigin(runId, origin)
    const evidence = queue.mode === 'replay' ? await readEvidence(runId) : undefined
    const run: Run = { runId, origin: queue.mode === 'replay' ? 'replay' : recallOrigin(runId), queue, alerts, history, evidence }
    delay = pace
    publish({ phase: 'open', run, lost: undefined, changedElsewhere: false, changing: false }, [summary(run)])
    schedule()
  }

  /** Enters the active run, or leaves a state from which the person can try again. */
  async function enterOrStop(origin?: Origin): Promise<void> {
    try {
      await enter(origin)
    } catch (reason) {
      if (failureOf(reason).status === 401) close(true)
      else publish({ phase: 'unreachable' })
    }
  }

  async function boot(): Promise<void> {
    publish({ phase: 'starting' })
    try {
      if (await readSession()) await enterOrStop()
      else close(false)
    } catch {
      publish({ phase: 'unreachable' })
    }
  }

  async function openSession(): Promise<void> {
    const before = snapshot.state
    if (before.phase !== 'closed' || before.opening) return
    publish({ ...before, opening: true, failure: undefined })
    try {
      // An earlier opening whose answer was lost, or another page, may have left an active run.
      if (await readSession()) return await enterOrStop()
      const session = await call('createSession', { body: {}, csrfToken })
      csrfToken = session.csrfToken
      await enterOrStop('live')
    } catch (reason) {
      close(before.ended, failureOf(reason))
    }
  }

  async function refresh(): Promise<void> {
    const asked = open()?.run
    if (!asked) return
    try {
      const queue = await call('readQueue')
      if (queue.runId !== asked.runId) {
        if (open()?.run.runId === asked.runId && !open()?.changing) {
          patch({ changedElsewhere: true }, open()?.changedElsewhere ? [] : ['El turno activo cambió.'])
        }
      } else {
        await readRest(asked, queue)
      }
      delay = pace
      if (open()?.run.runId === asked.runId && open()?.lost) patch({ lost: undefined }, ['Conexión restablecida.'])
    } catch (reason) {
      const failure = failureOf(reason)
      if (open()?.run.runId !== asked.runId) return
      if (failure.status === 401) return close(true)
      delay = Math.min(Math.max(delay * 2, (failure.retryAfter ?? 0) * 1000), slowest)
      patch({ lost: failure }, open()?.lost ? [] : ['Sin conexión con el servicio.'])
    } finally {
      schedule()
    }
  }

  /** Reads the active run now. It fails when the visible data could not be confirmed. */
  async function readAgain(): Promise<OpenShift> {
    await refresh()
    const now = open()
    if (!now || now.lost) throw now?.lost ?? new ServiceFailure('no_answer')
    return now
  }

  async function readRest(asked: Run, queue: Queue): Promise<void> {
    const { runId, queue: { mode } } = asked
    const current = open()?.run ?? asked
    const isOld = (part: { revision: number }) => part.revision < queue.revision
    const waitsForEvidence = mode === 'replay' && (!current.evidence || current.evidence.status === 'processing')
    const [alerts, history, evidence] = await Promise.all([
      isOld(current.alerts) ? call('readAlerts') : current.alerts,
      isOld(current.history) ? call('readHistory') : current.history,
      waitsForEvidence ? readEvidence(runId) : current.evidence,
    ])
    const visible = open()?.run
    if (visible?.runId !== runId) return
    const newest = <T extends { runId: string; revision: number }>(shown: T, read: T) =>
      read.runId === runId && read.revision >= shown.revision ? read : shown
    const run: Run = {
      ...visible,
      queue: newest(visible.queue, queue),
      alerts: newest(visible.alerts, alerts),
      history: newest(visible.history, history),
      // A late answer does not turn a finished evidence into one in progress.
      evidence: evidence && !(evidence.status === 'processing' && visible.evidence) ? evidence : visible.evidence,
    }
    patch({ run }, newsBetween(visible, run))
  }

  function schedule() {
    clearTimeout(timer)
    if (running && open() && document.visibilityState !== 'hidden') timer = setTimeout(() => void poll(), delay)
  }

  async function poll() {
    if (document.visibilityState !== 'hidden') await refresh()
  }

  function wakeUp() {
    if (document.visibilityState === 'hidden') clearTimeout(timer)
    else void refresh()
  }

  /**
   * Sends an action once. A refusal of the page token renews it, but the person has to confirm the action again.
   */
  async function send<K extends Action>(id: K, body: CallOptions<K>['body'], key: string): Promise<Operations[K]['response']> {
    try {
      return await call(id, { body, csrfToken, key })
    } catch (reason) {
      const failure = failureOf(reason)
      if (failure.status === 401) close(true)
      if (failure.code === 'csrf_rejected') await readSession().catch(() => { csrfToken = undefined })
      throw failure
    }
  }

  /** Sends an action that opens another run, and shows that run when the service confirms it. */
  async function changeRun(request: () => Promise<{ runId: string }>, origin: Origin): Promise<void> {
    patch({ changing: true })
    try {
      await request()
    } catch (reason) {
      patch({ changing: false })
      throw reason
    }
    await enterOrStop(origin)
  }

  return {
    getSnapshot: () => snapshot,
    subscribe(listener: () => void) {
      listeners.add(listener)
      return () => { listeners.delete(listener) }
    },
    start() {
      running = true
      document.addEventListener('visibilitychange', wakeUp)
      void boot()
      return () => {
        running = false
        clearTimeout(timer)
        document.removeEventListener('visibilitychange', wakeUp)
      }
    },
    retry: () => void boot(),
    openSession: () => void openSession(),
    refresh,
    readAgain,
    /** Accepts the run that another page opened. */
    showActiveRun: () => void enterOrStop(),
    announce: (text: string) => publish(snapshot.state, [text]),
    /** False when the page could not renew a refused token. */
    canConfirm: () => csrfToken !== undefined,
    recordEvent: (body: Operations['recordEvent']['body'], key: string) => send('recordEvent', body, key),
    advanceClock: (seconds: number, key: string) => send('advanceClock', { seconds }, key),
    startScenario: (scenario: 'empty' | 'queue' | 'saturation', key: string) =>
      changeRun(() => send('startScenario', { scenario }, key), origins[scenario]),
    importEvents: (bytes: Uint8Array<ArrayBuffer>, key: string) => changeRun(() => send('importEvents', bytes, key), 'replay'),
  }
}

export type Shift = ReturnType<typeof createShift>

const origins = { empty: 'live', queue: 'example', saturation: 'saturation' } as const

export const failureOf = (reason: unknown): ServiceFailure => {
  if (reason instanceof ServiceFailure) return reason
  throw reason
}

/** Why the person cannot change the visible run now, or undefined when nothing prevents it. */
export function blockOf({ run, changedElsewhere, changing }: OpenShift, action: 'change' | 'open'): string | undefined {
  if (changing) return 'Se está abriendo otro turno.'
  if (changedElsewhere) return 'El turno activo es otro. Decide si quieres verlo antes de seguir.'
  if (action === 'change' && run.queue.mode === 'replay') return 'La reproducción es de solo lectura. Inicia otro turno para operar.'
  return undefined
}

/** The check of an action that opens a run. Another active run may be the one that the lost answer announced. */
export async function checkRun(shift: Shift): Promise<{ finding: string }> {
  const { changedElsewhere } = await shift.readAgain()
  return {
    finding: changedElsewhere
      ? 'El turno activo es otro y puede ser el que pidió esta acción. Al reenviarla con su clave, el servicio devuelve el mismo turno.'
      : 'El turno activo sigue siendo el mismo. Puedes reenviar la acción: conserva su clave y no se aplicará dos veces.',
  }
}
