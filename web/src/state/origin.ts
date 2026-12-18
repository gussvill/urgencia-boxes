/**
 * How this tab opened a run. The service says if a run is live or a replay, but not which scenario started it, so the
 * tab remembers it to tell the isolated examples from the live shift.
 */
export type Origin = 'live' | 'example' | 'saturation' | 'case' | 'replay' | 'unknown'

const prefix = 'origin-of-'
const remembered: readonly string[] = ['live', 'example', 'saturation', 'case'] satisfies Origin[]

export function rememberOrigin(runId: string, origin: Origin): void {
  try {
    sessionStorage.setItem(prefix + runId, origin)
  } catch {
    // Without storage the run is shown as one of unknown origin after a reload.
  }
}

export function recallOrigin(runId: string): Origin {
  try {
    const origin = sessionStorage.getItem(prefix + runId)
    return origin && remembered.includes(origin) ? (origin as Origin) : 'unknown'
  } catch {
    return 'unknown'
  }
}

export const originTexts: Record<Origin, string> = {
  live: 'Operación en vivo',
  unknown: 'No informado por el servicio',
  example: 'Ejemplo aislado de las 11:05',
  saturation: 'Ejemplo de saturación',
  case: 'Caso de los criterios, ejecución aislada',
  replay: 'Reproducción de un archivo, solo lectura',
}
