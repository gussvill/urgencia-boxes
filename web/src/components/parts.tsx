import { useEffect, useId, useRef, useState, type ReactNode } from 'react'

/** A table that scrolls inside its own box, so the page never does it sideways. */
export function Table({ name, headings, children }: { name: string; headings: string[]; children: ReactNode }) {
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
  useEffect(() => group.current?.querySelector<HTMLElement>('input, button')?.focus(), [])
  return (
    <fieldset ref={group} className="panel" onKeyDown={(event) => { if (event.key === 'Escape') onLeave() }}>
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
