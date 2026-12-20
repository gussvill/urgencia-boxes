import { call, ServiceFailure, type CallOptions } from '../api/client'
import type { Alerts, Dispatch, Evidence, History, Operations, Queue, SimulationMode } from '../api/contract'
import { newsBetween, summary } from '../lib/news'
import { recallExecutions, rememberExecution, type CaseId, type Execution } from './cases'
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
  /** An action of this page waits for its answer or lost it, and it belongs to the visible run. */
  unresolved: boolean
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

type Action =
  | 'startScenario'
  | 'recordEvent'
  | 'importEvents'
  | 'advanceClock'
  | 'startDispatch'
  | 'controlDispatch'
  | 'urgenciaSetSimulation'
  | 'runCase'
type Control = Operations['controlDispatch']['body']['action']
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
  let unresolved = 0
  // The cases that this page started, for a browser whose storage refuses to keep them.
  let executions: Execution[] = []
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

  /** Makes the active run of the session the visible one, all of it at once. `asked` is the run that this page opened. */
  async function enter(asked?: string): Promise<void> {
    const [queue, alerts, history] = await Promise.all([call('readQueue'), call('readAlerts'), call('readHistory')])
    const { runId } = queue
    if (alerts.runId !== runId || history.runId !== runId) throw new ServiceFailure('run_changed')
    if (asked && asked !== runId && open()) {
      // Another page opened one more run in between, so the person has to decide again.
      patch({ changing: false, changedElsewhere: true }, [changedNews])
      return schedule()
    }
    const evidence = queue.mode === 'replay' ? await readEvidence(runId) : undefined
    const run: Run = { runId, origin: originOf(queue.mode, runId), queue, alerts, history, evidence }
    delay = pace
    publish({ phase: 'open', run, lost: undefined, changedElsewhere: false, changing: false, unresolved: unresolved > 0 }, [summary(run)])
    schedule()
  }

  /** Enters the active run, or leaves a state from which the person can try again. */
  async function enterOrStop(asked?: string): Promise<void> {
    try {
      await enter(asked)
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
      if (session.revision === 0) rememberOrigin(session.runId, 'live')
      await enterOrStop(session.runId)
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
          patch({ changedElsewhere: true }, open()?.changedElsewhere ? [] : [changedNews])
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
  async function send<K extends Action>(
    id: K,
    body: CallOptions<K>['body'],
    key: string,
    params?: CallOptions<K>['params'],
  ): Promise<Operations[K]['response']> {
    try {
      return await call(id, { body, csrfToken, key, params })
    } catch (reason) {
      const failure = failureOf(reason)
      if (failure.status === 401) close(true)
      if (failure.code === 'csrf_rejected') await readSession().catch(() => { csrfToken = undefined })
      // Another page opened a replay, and this one has not noticed it yet.
      if (failure.code === 'replay_read_only') await refresh()
      // This page acted on a queue that moved on. The refusal has no effect, and the page shows the queue as it is now.
      if (failure.code === 'stale_dispatch') await refresh()
      throw failure
    }
  }

  /** Sends an action to the visible run. It ends when the page has read what the action changed. */
  async function act<K extends Action>(id: K, body: CallOptions<K>['body'], key: string): Promise<Operations[K]['response']> {
    const result = await send(id, body, key)
    await refresh()
    // The answer does not say which run took the action, and the visible one may not be it.
    if (open()?.changedElsewhere) throw new ServiceFailure('run_changed')
    return result
  }

  /** Sends an action that opens another run, and shows that run when the service confirms it. */
  async function changeRun(request: () => Promise<{ runId: string }>, origin: Origin): Promise<void> {
    patch({ changing: true })
    let opened: string
    try {
      opened = (await request()).runId
    } catch (reason) {
      patch({ changing: false })
      throw reason
    }
    rememberOrigin(opened, origin)
    await enterOrStop(opened)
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
    /** Keeps the visible run while an action has no known result. The returned function ends the wait. */
    hold() {
      unresolved += 1
      patch({ unresolved: true })
      return () => {
        unresolved -= 1
        patch({ unresolved: unresolved > 0 })
      }
    },
    /** False when confirming again would send no token. Opening a shift always reads a new one first. */
    canConfirm: () => csrfToken !== undefined || snapshot.state.phase === 'closed',
    recordEvent: (body: Operations['recordEvent']['body'], key: string) => act('recordEvent', body, key),
    advanceClock: (seconds: number, key: string) => act('advanceClock', { seconds }, key),
    startScenario: (scenario: 'empty' | 'queue' | 'saturation', key: string) =>
      changeRun(() => send('startScenario', { scenario }, key), origins[scenario]),
    importEvents: (bytes: Uint8Array<ArrayBuffer>, key: string) => changeRun(() => send('importEvents', bytes, key), 'replay'),
    /** Asks for the first eligible visit of the revision that the person sees. The service refuses it when the queue moved. */
    startDispatch: (seen: { runId: string; revision: number }, key: string) =>
      act('startDispatch', { expectedRunId: seen.runId, expectedRevision: seen.revision }, key),
    control: (action: Control, key: string) => act('controlDispatch', { action }, key),
    setSimulation: (mode: SimulationMode, key: string) => act('urgenciaSetSimulation', { mode }, key),
    /** Starts a case in a run of its own, which replaces the active one. This tab remembers the execution. */
    runCase: (caseId: CaseId, key: string) =>
      changeRun(async () => {
        const started = await send('runCase', {}, key, { caseId })
        executions = rememberExecution(caseId, started.runId, executions)
        return started
      }, 'case'),
    /** The executions of this tab, the oldest first. */
    executions: (): Execution[] => recallExecutions(executions),
    /** An operation is read from the active run only: the service answers 404 for one that belongs to an earlier run. */
    readDispatch: (operationId: string): Promise<Dispatch> => call('readDispatch', { params: { operationId } }),
    /** The evidence belongs to the session, so it can be read even when its run is no longer the active one. */
    readEvidenceOf: (runId: string): Promise<Evidence> => call('readEvidence', { params: { runId } }),
  }
}

export type Shift = ReturnType<typeof createShift>

/** A replay is the one of a file, except the day that a case of this tab opened empty because it has no file to import. */
function originOf(mode: Queue['mode'], runId: string): Origin {
  const remembered = recallOrigin(runId)
  return mode === 'replay' && remembered !== 'case' ? 'replay' : remembered
}

const changedNews = 'El turno activo cambió.'
const origins = { empty: 'live', queue: 'example', saturation: 'saturation' } as const

export const failureOf = (reason: unknown): ServiceFailure => {
  if (reason instanceof ServiceFailure) return reason
  throw reason
}

/**
 * Why the person cannot act now, or undefined when nothing prevents it. The service applies an action to its active run
 * and takes no other, so there is one at a time. `own` says that the one without a result is the one that asks.
 */
export function blockOf({ run, changedElsewhere, changing, unresolved }: OpenShift, action: 'change' | 'open', own: boolean): string | undefined {
  if (changing && !own) return 'Se está abriendo otro turno.'
  if (changedElsewhere) return 'El turno activo es otro. Decide si quieres verlo antes de seguir.'
  if (unresolved && !own) return 'Hay una acción sin resultado conocido. Espera su respuesta o resuélvela antes de seguir.'
  if (action === 'change' && run.queue.mode === 'replay') return 'La reproducción es de solo lectura. Inicia otro turno para operar.'
  return undefined
}

/** The finding of a check when the action cannot be repeated, because it would reach a run that is not the visible one. */
export const reachesAnotherRun = 'El turno activo ya es otro. Reenviar la acción desde aquí la aplicaría en un turno que no ves.'

/**
 * The page cannot tell whether a lost opening reached the service. A resend with its key returns the run that it opened,
 * or opens one now and that one replaces the active run.
 */
export const lostOpeningElsewhere =
  'El turno activo es otro y puede ser el que pidió esta acción. Si el envío original llegó, reenviarla con su clave devuelve ese mismo turno. Si no llegó, abre uno nuevo que reemplaza al activo.'

/** The check of an action that opens a run. Another active run may be the one that the lost answer announced. */
export async function checkRun(shift: Shift): Promise<{ finding: string }> {
  const { changedElsewhere } = await shift.readAgain()
  return {
    finding: changedElsewhere
      ? lostOpeningElsewhere
      : 'El turno activo sigue siendo el mismo. Puedes reenviar la acción: conserva su clave y no se aplicará dos veces.',
  }
}
