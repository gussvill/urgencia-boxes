/** What the page answers about its width. The console asks once and then listens for a change. */
export const widthOf = (width: 'narrow' | 'wide') =>
  () => ({ matches: width === 'narrow', addEventListener: () => undefined, removeEventListener: () => undefined })
