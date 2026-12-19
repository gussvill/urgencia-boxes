import { useSyncExternalStore } from 'react'

/** Below this width the views take the whole screen and the panel of the side goes over them, as the styles say. */
const narrow = () => globalThis.matchMedia?.('(max-width: 75rem)')

function subscribe(change: () => void) {
  const query = narrow()
  query?.addEventListener('change', change)
  return () => query?.removeEventListener('change', change)
}

export const isNarrow = () => narrow()?.matches ?? false

export const useNarrow = () => useSyncExternalStore(subscribe, isNarrow)
