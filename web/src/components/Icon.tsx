const shapes = {
  mark: 'M9.5 4h5v5.5H20v5h-5.5V20h-5v-5.5H4v-5h5.5z',
  queue: 'M4 6h16M4 12h16M4 18h10',
  bed: 'M3 18v-6h18v6M3 15h18M5 12V8a2 2 0 0 1 2-2h10a2 2 0 0 1 2 2v4M3 18v2M21 18v2',
  bell: 'M6 9a6 6 0 0 1 12 0c0 6 2 7 2 7H4s2-1 2-7M10 20a2 2 0 0 0 4 0',
  flask: 'M9 3h6M10 3v6l-5.5 9a2 2 0 0 0 1.7 3h11.6a2 2 0 0 0 1.7-3L14 9V3M7.5 15h9',
  plus: 'M12 5v14M5 12h14',
  search: 'M11 4a7 7 0 1 0 0 14 7 7 0 0 0 0-14M20 20l-4-4',
  clock: 'M12 3a9 9 0 1 0 0 18 9 9 0 0 0 0-18M12 7v5l3 2',
  up: 'M12 19V5M6 11l6-6 6 6',
  next: 'M5 12h14M13 6l6 6-6 6',
  people: 'M9 5a3.5 3.5 0 1 0 0 7 3.5 3.5 0 0 0 0-7M3 20c0-3.5 2.7-5.5 6-5.5s6 2 6 5.5M16 5.3a3.5 3.5 0 0 1 0 6.4M17.5 14.8c2.1.6 3.5 2.3 3.5 5.2',
  close: 'M6 6l12 12M18 6 6 18',
  refresh: 'M20 11a8 8 0 1 0-2.3 6.3M20 5v6h-6',
  flag: 'M5 21V4h13l-3 4.5L18 13H5',
} as const

export type IconName = keyof typeof shapes

/** A drawing next to a text that already says the same, so a reader skips it. */
export const Icon = ({ name }: { name: IconName }) => <svg className="icon" viewBox="0 0 24 24" aria-hidden="true"><path d={shapes[name]} /></svg>
