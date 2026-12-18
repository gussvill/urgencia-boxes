import { render, screen, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { App } from '../../src/App'
import { Service, type Shift } from './service'

/** Opens the console on a session that already has a shift, as after a reload of the page. */
export async function openConsole(shift: Shift) {
  const service = new Service(shift)
  const user = userEvent.setup()
  render(<App />)
  await screen.findByRole('table', { name: 'Cola de espera' })
  return { service, user }
}

type User = ReturnType<typeof userEvent.setup>

type View = 'Cola' | 'Eventos' | 'Archivo' | 'Reloj y alertas' | 'Camas' | 'Recuperación' | 'Actividad' | 'Casos'

export async function goTo(user: User, view: View) {
  await user.click(within(screen.getByRole('navigation', { name: 'Vistas' })).getByRole('button', { name: view }))
}

/** The visible text of every row of a table, cell by cell. */
export function rows(name: string): string[][] {
  const [, ...body] = within(screen.getByRole('table', { name })).getAllByRole('row')
  return body.map((row) => [...row.children].map((cell) => cell.textContent ?? ''))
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

/** The alerts in the order of the screen, or none when the list is empty. */
export function alerts(): (string | null)[] {
  const list = screen.queryByRole('list', { name: 'Alertas del turno' })
  return list ? within(list).getAllByRole('listitem').map((item) => item.textContent) : []
}

/** The terms of a region with the text next to each one. */
export const facts = (region: HTMLElement): Record<string, string> =>
  Object.fromEntries(within(region).queryAllByRole('term').map((term) => [term.textContent, term.nextElementSibling?.textContent ?? '']))

export const lastResult = () => within(screen.getByRole('region', { name: 'Último resultado' }))

/** The kind of the shift, which says whether it is live, an isolated example or a replay. */
export const kindOfShift = () => screen.getByText('Tipo de turno').nextElementSibling?.textContent

export async function startShift(user: User, name: 'Turno vacío' | 'Ejemplo aislado de las 11:05' | 'Ejemplo de saturación') {
  await user.click(screen.getByRole('button', { name: 'Iniciar otro turno' }))
  await user.click(screen.getByRole('radio', { name }))
  await user.click(screen.getByRole('button', { name: 'Iniciar este turno' }))
}
