import { createContext, useContext, useSyncExternalStore } from 'react'
import type { OpenShift, Shift } from './shift'

export const ShiftContext = createContext<Shift | undefined>(undefined)

export function useShift(): Shift {
  const shift = useContext(ShiftContext)
  if (!shift) throw new Error('The view is outside the console')
  return shift
}

export function useSnapshot() {
  const shift = useShift()
  return useSyncExternalStore(shift.subscribe, shift.getSnapshot)
}

/** The open shift, for the views that only exist while there is one. */
export function useOpenShift(): OpenShift {
  const { state } = useSnapshot()
  if (state.phase !== 'open') throw new Error('There is no open shift')
  return state
}
