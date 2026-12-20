import { render, screen, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { App } from '../../src/App'
import { Service, type Shift } from './service'

type User = ReturnType<typeof userEvent.setup>
type Layout = 'Plano' | 'Lista' | 'Horizonte'

/** Chooses how the queue is drawn. The table has every datum as text, so most of the tests read it. */
export const seeQueueAs = (user: User, layout: Layout) =>
  user.click(within(screen.getByRole('group', { name: 'Ver la cola como' })).getByRole('button', { name: layout }))

/** Opens the console on a session that already has a shift, as after a reload of the page. */
export async function openConsole(shift: Shift, layout: Layout = 'Lista') {
  const service = new Service(shift)
  const user = userEvent.setup()
  render(<App />)
  await screen.findByRole('navigation', { name: 'Vistas' })
  if (layout !== 'Plano') await seeQueueAs(user, layout)
  return { service, user }
}

/** Each part of the console with its place. */
const places = {
  Cola: 'Cola',
  'En uso': 'Boxes',
  Solicitudes: 'Boxes',
  Recuperación: 'Boxes',
  Alertas: 'Avisos',
  Actividad: 'Avisos',
  Casos: 'Escenarios',
  Archivo: 'Escenarios',
  'Otro turno': 'Escenarios',
} as const

/** Goes to a part of the console as a person does: first its place, then the part. */
export async function goTo(user: User, part: keyof typeof places) {
  if (part === 'Archivo') {
    const link = screen.getByRole('button', { name: 'Importar archivo' })
    if (!link.hasAttribute('aria-current')) await user.click(link)
    return
  }
  const place = places[part]
  await user.click(within(screen.getByRole('navigation', { name: 'Vistas' })).getByRole('button', { name: place }))
  if (part === 'Cola') return
  await user.click(within(screen.getByRole('group', { name: `Partes de ${place}` })).getByRole('button', { name: part }))
}

/** Opens a tool of the side, unless it is already open. */
export async function openTool(user: User, tool: 'Registrar' | 'Reloj') {
  const opener = screen.getByRole('button', { name: tool })
  if (opener.getAttribute('aria-expanded') !== 'true') await user.click(opener)
}

/** The visible text of every row of a table, cell by cell. The heading of a group of rows is not one of them. */
export function rows(name: string): string[][] {
  const [, ...body] = within(screen.getByRole('table', { name })).getAllByRole('row')
  return body.filter((row) => within(row).queryAllByRole('cell').length > 0).map((row) => [...row.children].map((cell) => cell.textContent ?? ''))
}

/** The texts of one column, found by its heading. */
export function column(table: string, heading: string): string[] {
  const headings = within(screen.getByRole('table', { name: table })).getAllByRole('columnheader')
  const index = headings.findIndex((cell) => cell.textContent === heading)
  if (index < 0) throw new Error(`No column ${heading}`)
  return rows(table).map((cells) => cells[index] ?? '')
}

export async function fill(user: User, label: string, value: string) {
  const field = screen.getByRole('textbox', { name: label })
  await user.clear(field)
  if (value) await user.type(field, value)
}

export async function pickCategory(user: User, category: string) {
  await user.click(within(screen.getByRole('group', { name: 'Categoría' })).getByRole('radio', { name: new RegExp(`^${category} `) }))
}

/** Everything that the live region has announced so far. */
export const announced = () => [...screen.getByRole('log', { name: 'Novedades' }).children].map((entry) => entry.textContent)

export const jsonl = (...lines: unknown[]) => lines.map((line) => `${typeof line === 'string' ? line : JSON.stringify(line)}\n`).join('')

export async function chooseFile(user: User, content: string | Uint8Array<ArrayBuffer>, name = 'turno.jsonl') {
  await user.upload(screen.getByLabelText('Archivo JSONL'), new File([content], name))
}

export const importButton = () => screen.getByRole('button', { name: 'Importar en un turno nuevo' })

/** Sends the chosen file. The import replaces the visible shift, so the console asks first. */
export async function importChosen(user: User) {
  await user.click(importButton())
  await user.click(await screen.findByRole('button', { name: 'Importar y dejar este turno' }))
}

/** Another page of the session opens a shift, and this page notices it with its next reading. */
export async function changeElsewhere(user: User, service: Service, other: Shift) {
  service.shift = other
  await user.click(screen.getByRole('button', { name: 'Actualizar' }))
  await screen.findByText('El turno activo cambió fuera de esta página.')
}

/** The text that explains a control, such as its error or the reason why it is stopped. */
export const explanationOf = (control: HTMLElement) =>
  document.getElementById(control.getAttribute('aria-describedby')?.split(' ').at(-1) ?? '')?.textContent

/** The alerts from the first one to the last one, whatever place is visible, or none when there is no list. */
export function alerts(): string[] {
  const items = document.querySelectorAll('[aria-label="Alertas del turno"] > li > div')
  return [...items].map((item) => [...item.children].map((part) => part.textContent).join(' · ')).toReversed()
}

/** The terms of a region with the text next to each one. */
export const facts = (region: HTMLElement): Record<string, string> =>
  Object.fromEntries(within(region).queryAllByRole('term').map((term) => [term.textContent, term.nextElementSibling?.textContent ?? '']))

export const lastResult = () => within(screen.getByRole('region', { name: 'Último resultado' }))

/** The kind of the shift, which says whether it is live, an isolated example or a replay. */
export const kindOfShift = () => screen.getByText('Tipo de turno').nextElementSibling?.textContent

export async function startShift(user: User, name: 'Turno vacío' | 'Ejemplo aislado de las 11:05' | 'Ejemplo de saturación') {
  await goTo(user, 'Otro turno')
  await user.click(screen.getByRole('button', { name: 'Iniciar otro turno' }))
  await user.click(screen.getByRole('radio', { name }))
  await user.click(screen.getByRole('button', { name: 'Iniciar este turno' }))
}
