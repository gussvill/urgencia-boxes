/**
 * The cases that the console starts, and the executions that this tab has started. The service keeps the evidence of
 * every run, but it does not say which runs were cases, so the tab remembers them to find them again.
 */
export const cases = [
  { id: 'CA1', title: 'CA1 · Orden de la cola', input: 'Cuatro visitas con triage entre las 07:00 y las 10:20, con el reloj a las 11:05.' },
  { id: 'CA2', title: 'CA2 · Escalada por espera', input: 'Las mismas cuatro visitas a las 11:05: PAC-104 espera 245 min en C4, más del doble de su objetivo.' },
  { id: 'CA3', title: 'CA3 · Evento repetido', input: 'El triage de PAC-101 llega dos veces con el mismo identificador y el mismo contenido.' },
  { id: 'CA4', title: 'CA4 · Alta antes del triage', input: 'La llegada de PAC-104 y su alta diez minutos después, sin triage entre ambas.' },
  { id: 'CA5', title: 'CA5 · Camas con fallos transitorios', input: 'PAC-103 en C2 y el simulador de camas en «falla dos veces». El caso pide el siguiente box.' },
  { id: 'CA6', title: 'CA6 · Camas sin conexión', input: 'PAC-103 en C2 y el simulador de camas sin conexión. El caso pide el siguiente box.' },
  { id: 'R7', title: 'R7 · Saturación', input: 'Cinco visitas C3 con triage entre las 10:30 y las 10:55, y el reloj a las 11:55.' },
  { id: 'jornada', title: 'Jornada completa', input: 'El archivo de la jornada oficial. Esta instalación no lo tiene, así que el caso queda bloqueado.' },
] as const

export type CaseId = (typeof cases)[number]['id']

export const inputOf = (caseId: CaseId): string => cases.find(({ id }) => id === caseId)?.input ?? ''

export interface Execution {
  /** Order of the execution in this tab, from 1. */
  number: number
  caseId: CaseId
  runId: string
}

const storageKey = 'case-executions'
const kept = 50
const known: readonly string[] = cases.map(({ id }) => id)

function isExecution(value: unknown): value is Execution {
  return typeof value === 'object' && value !== null
    && 'number' in value && typeof value.number === 'number'
    && 'runId' in value && typeof value.runId === 'string'
    && 'caseId' in value && typeof value.caseId === 'string' && known.includes(value.caseId)
}

/**
 * The executions of this tab: the ones in the storage and the ones that the page holds in memory. A browser that
 * refuses to read or to save leaves the storage without them, and the page still has what it started.
 */
export function recallExecutions(held: readonly Execution[] = []): Execution[] {
  const stored = recallStored()
  return [...stored, ...held.filter((execution) => !stored.some(({ runId }) => runId === execution.runId))].slice(-kept)
}

function recallStored(): Execution[] {
  try {
    const stored: unknown = JSON.parse(sessionStorage.getItem(storageKey) ?? '[]')
    return Array.isArray(stored) ? stored.filter(isExecution) : []
  } catch {
    return []
  }
}

/**
 * Adds an execution to the ones of this tab and returns all of them, the oldest first. The page keeps the list that
 * it gets back and passes it as [held] the next time, so the executions outlive a storage that refuses to save.
 */
export function rememberExecution(caseId: CaseId, runId: string, held: readonly Execution[] = []): Execution[] {
  const earlier = recallExecutions(held)
  if (earlier.some((execution) => execution.runId === runId)) return earlier
  const number = (earlier.at(-1)?.number ?? 0) + 1
  const all = [...earlier, { number, caseId, runId }].slice(-kept)
  try {
    sessionStorage.setItem(storageKey, JSON.stringify(all))
  } catch {
    // The page still holds them, and a reload leaves the list empty.
  }
  return all
}
