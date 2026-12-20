const shapes = {
  help: 'M2 12a10 10 0 1 0 20 0a10 10 0 1 0-20 0 M9 9a3 3 0 1 1 5 2.3Q12 12.3 12 14 M12 17h.01',
  play: 'M6 3L20 12L6 21Z',
  pause: 'M9 5V19M15 5V19',
  upload: 'M14 2H5V22H19V7ZM14 2V8H19M12 18V11M9 14L12 11L15 14',
  addUser: 'M5 8a4 4 0 1 0 8 0a4 4 0 1 0-8 0M2 21V19Q2 15 7 15H11Q16 15 16 19V21M19 7V13M16 10H22',
  exit: 'M10 4H4V20H10M9 12H21M16 7L21 12L16 17',
  mark: 'M9.5 4h5v5.5H20v5h-5.5V20h-5v-5.5H4v-5h5.5z',
  queue: 'M4 6h16M4 12h16M4 18h10',
  bed: 'M3 18v-6h18v6M3 15h18M5 12V8a2 2 0 0 1 2-2h10a2 2 0 0 1 2 2v4M3 18v2M21 18v2',
  bell: 'M6 9a6 6 0 0 1 12 0c0 6 2 7 2 7H4s2-1 2-7M10 20a2 2 0 0 0 4 0',
  flask: 'M9 3h6M10 3v6l-5.5 9a2 2 0 0 0 1.7 3h11.6a2 2 0 0 0 1.7-3L14 9V3M7.5 15h9',
  plus: 'M12 5v14M5 12h14',
  search: 'M11 4a7 7 0 1 0 0 14 7 7 0 0 0 0-14M20 20l-4-4',
  clock: 'M12 3a9 9 0 1 0 0 18 9 9 0 0 0 0-18M12 7v5l3 2',
  next: 'M5 12h14M13 6l6 6-6 6',
  people: 'M9 5a3.5 3.5 0 1 0 0 7 3.5 3.5 0 0 0 0-7M3 20c0-3.5 2.7-5.5 6-5.5s6 2 6 5.5M16 5.3a3.5 3.5 0 0 1 0 6.4M17.5 14.8c2.1.6 3.5 2.3 3.5 5.2',
  close: 'M6 6l12 12M18 6 6 18',
  refresh: 'M20 11a8 8 0 1 0-2.3 6.3M20 5v6h-6',
  flag: 'M5 21V4h13l-3 4.5L18 13H5',
} as const

const solid = { fill: 'currentColor', stroke: 'none' }
const tint = { ...solid, fillOpacity: 0.17 }

/** The equipment stays neutral while the patient inherits the triage color. */
const clinical = {
  clipboard: <>
    <path d="M9 8h30v35H9z" {...tint} />
    <path d="M16 8h-3q-4 0-4 4v27q0 4 4 4h22q4 0 4-4V12q0-4-4-4h-3" />
    <rect x="17" y="4" width="14" height="8" rx="3" fill="white" />
    <circle cx="24" cy="22" r="4" {...solid} />
    <path d="M16 36a8 7 0 0 1 16 0Z" {...solid} />
  </>,
  seated: <>
    <path d="M5 18Q5 11 12 11h24q7 0 7 7v21H5Z" {...tint} />
    <circle cx="24" cy="13" r="7" {...solid} />
    <path d="M12 33q0-11 12-11t12 11v4H12Z" {...solid} />
    <path d="M5 28v10h38V28M10 39v4m28-4v4" stroke="#506485" />
  </>,
  occupied: <>
    <path d="M4 13v23h40V25Q44 20 39 20H22v9H4Z" {...tint} />
    <circle cx="13" cy="22" r="5" {...solid} />
    <path d="M21 29V18h16q7 0 7 7v4Z" {...solid} />
    <path d="M4 12v29m40-12v12M4 34h40M4 29h40" stroke="#506485" />
    <path d="M30 4v10m-5-5h10" />
  </>,
  up: <>
    <circle cx="24" cy="24" r="20" {...tint} />
    <path d="M13 24l11-11 11 11M13 34l11-11 11 11" strokeWidth="3.6" />
  </>,
  alarm: <>
    <circle cx="24" cy="26" r="18" {...tint} />
    <circle cx="24" cy="26" r="15" />
    <path d="M24 17v10l7 4M6 11l7-6m22 0 7 6" />
  </>,
} as const

const accents: Partial<Record<keyof typeof shapes, string>> = {
  queue: 'M2 3H22V9H2ZM2 15H16V21H2Z',
  bed: 'M3 12H21V18H3Z',
  bell: 'M6 9a6 6 0 0 1 12 0c0 6 2 7 2 7H4s2-1 2-7Z',
  flask: 'M8 14H16L20 21H4Z',
  addUser: 'M5 8a4 4 0 1 0 8 0a4 4 0 1 0-8 0M2 21V19Q2 15 7 15H11Q16 15 16 19V21Z',
  clock: 'M12 3a9 9 0 1 0 0 18 9 9 0 0 0 0-18Z',
  upload: 'M5 2H14L19 7V22H5Z',
}

type ClinicalName = keyof typeof clinical
export type IconName = keyof typeof shapes | ClinicalName
const isClinical = (name: IconName): name is ClinicalName => Object.hasOwn(clinical, name)

/** Adjacent text carries each icon's meaning for screen readers. */
export function Icon({ name, className = 'icon' }: { name: IconName; className?: string }) {
  if (!isClinical(name)) return <svg className={className} viewBox="0 0 24 24" aria-hidden="true">
    {accents[name] && <path d={accents[name]} {...tint} />}
    <path d={shapes[name]} />
  </svg>
  return (
    <svg className={className} data-clinical-icon={name} viewBox="0 0 48 48" aria-hidden="true">
      <g fill="none" stroke="currentColor" strokeWidth="3.1" strokeLinecap="round" strokeLinejoin="round">{clinical[name]}</g>
    </svg>
  )
}
