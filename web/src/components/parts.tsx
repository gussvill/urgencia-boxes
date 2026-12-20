import { useId, useLayoutEffect, useRef, useState, type ReactNode } from 'react'
import type { QueueItem } from '../api/contract'

interface TableProps {
  name: string
  headings: string[]
  children: ReactNode
}

/** A table that scrolls inside its own box, so the page never does it sideways. */
export function Table({ name, headings, children }: TableProps) {
  return (
    <div className="scroll" role="group" aria-label={`${name}, desplazable`} tabIndex={0}>
      <table>
        <caption>{name}</caption>
        <thead>
          <tr>{headings.map((heading) => <th key={heading} scope="col">{heading}</th>)}</tr>
        </thead>
        <tbody>{children}</tbody>
      </table>
    </div>
  )
}

/** The category in force as a mark. Its color never goes alone. */
export const Category = ({ value }: { value: number }) => <span className={`category c${value}`}>{`C${value}`}</span>

interface RingProps {
  visit: Pick<QueueItem, 'category' | 'waitSeconds' | 'targetSeconds' | 'excessSeconds'>
  /** A large ring also says the category. */
  large?: boolean
}

/** It fills up until the target, and stays full and red beyond it. The text next to it says the same. */
export function Ring({ visit: { category, waitSeconds, targetSeconds, excessSeconds }, large = false }: RingProps) {
  const share = targetSeconds === 0 || excessSeconds > 0 ? 100 : Math.min(100, (waitSeconds / targetSeconds) * 100)
  const [size, width] = large ? [46, 4.5] : [20, 3]
  const circle = { cx: size / 2, cy: size / 2, r: (size - width) / 2, strokeWidth: width, pathLength: 100 }
  return (
    <span className={`ring c${category}${excessSeconds > 0 ? ' over' : ''}`}>
      <svg width={size} height={size} viewBox={`0 0 ${size} ${size}`} aria-hidden="true">
        <circle {...circle} />
        <circle {...circle} className="gone" strokeDasharray={`${share} 100`} transform={`rotate(-90 ${size / 2} ${size / 2})`} />
      </svg>
      {large && <span>{`C${category}`}</span>}
    </span>
  )
}

interface ChoicesProps<Name extends string> {
  label: string
  options: readonly (readonly [Name, string, number?])[]
  chosen: Name
  choose: (name: Name) => void
}

/** A few options of which one is always on, such as the parts of a view or the filters of the queue. */
export function Choices<Name extends string>({ label, options, chosen, choose }: ChoicesProps<Name>) {
  return (
    <div role="group" aria-label={label} className="choices">
      {options.map(([name, text, count]) => (
        <button key={name} type="button" aria-pressed={name === chosen} onClick={() => choose(name)}>
          {text}{count !== undefined && <>{' '}<span>{count}</span></>}
        </button>
      ))}
    </div>
  )
}

/** Pairs of a name and its value. Pairs without a value are left out. */
export function Facts({ entries }: { entries: [string, string | number | null | undefined][] }) {
  return (
    <dl className="facts">
      {entries.filter(([, value]) => value !== undefined && value !== null).map(([name, value]) => (
        <div key={name}>
          <dt>{name}</dt>
          <dd>{value}</dd>
        </div>
      ))}
    </dl>
  )
}

interface FieldProps {
  label: string
  hint?: string
  error?: string | undefined
  children: (field: { id: string; 'aria-invalid': boolean; 'aria-describedby': string | undefined }) => ReactNode
}

export function Field({ label, hint, error, children }: FieldProps) {
  const id = useId()
  const described = [hint && `${id}-hint`, error && `${id}-error`].filter(Boolean).join(' ')
  return (
    <div className="field">
      <label htmlFor={id}>{label}</label>
      {children({ id, 'aria-invalid': Boolean(error), 'aria-describedby': described || undefined })}
      {hint && <p id={`${id}-hint`} className="hint">{hint}</p>}
      {error && <p id={`${id}-error`} className="field-error">{error}</p>}
    </div>
  )
}

interface ConfirmationProps {
  title: string
  accept: string
  onAccept: () => void
  /** Returns the focus to the control that asked. Escape and Cancelar end here. */
  onLeave: () => void
  /** What the action changes. By default, that the visible shift stops being the active one. */
  statement?: string
  children?: ReactNode
}

const replacesTheShift = 'El turno que ves deja de ser el activo. El servicio conserva su evidencia.'

/** Asks before an action that cannot be undone, and takes the focus to the question. */
export function Confirmation({ title, accept, onAccept, onLeave, statement = replacesTheShift, children }: ConfirmationProps) {
  const group = useRef<HTMLFieldSetElement>(null)
  useLayoutEffect(() => group.current?.querySelector<HTMLElement>('input:checked, input:not([type="radio"]), button')?.focus(), [])
  return (
    <fieldset ref={group} className="panel" onKeyDown={(event) => { if (event.key === 'Escape') { event.stopPropagation(); onLeave() } }}>
      <legend>{title}</legend>
      <p>{statement}</p>
      {children}
      <div className="actions">
        <button type="button" onClick={onAccept}>{accept}</button>
        <button type="button" className="secondary" onClick={onLeave}>Cancelar</button>
      </div>
    </fieldset>
  )
}

const pageSize = 100

/** Cuts a long list into pages. `noun` names its elements in plural, as in "Líneas 1 a 100 de 250". */
export function usePages<T>(items: T[], noun: string): { page: T[]; pager: ReactNode; restart: () => void } {
  const [asked, setAsked] = useState(0)
  const last = Math.max(0, Math.ceil(items.length / pageSize) - 1)
  const current = Math.min(asked, last)
  const start = current * pageSize
  const page = items.slice(start, start + pageSize)
  const pager = last === 0 ? null : (
    <div className="actions">
      <button type="button" className="secondary" aria-disabled={current === 0} onClick={() => setAsked(Math.max(0, current - 1))}>
        {noun} anteriores
      </button>
      <span>{`${noun} ${start + 1} a ${start + page.length} de ${items.length}`}</span>
      <button type="button" className="secondary" aria-disabled={current === last} onClick={() => setAsked(Math.min(last, current + 1))}>
        {noun} siguientes
      </button>
    </div>
  )
  return { page, pager, restart: () => setAsked(0) }
}
