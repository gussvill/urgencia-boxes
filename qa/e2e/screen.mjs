/** What a person does and reads in the console. Nothing here knows a rule of the queue. */

import assert from 'node:assert/strict'
import { setTimeout as pause } from 'node:timers/promises'
import { address } from './product.mjs'

/** Repeats a check until it passes, because the console reads the service every two seconds. */
export async function eventually(check, patience = 10_000) {
  const end = Date.now() + patience
  for (;;) {
    try {
      return await check()
    } catch (reason) {
      if (Date.now() >= end) throw reason
    }
    await pause(100)
  }
}

export const button = (scope, name) => scope.getByRole('button', { name, exact: true })
/** The five views stay mounted, so a text may also be in a hidden one. */
export const text = (scope, content) => scope.getByText(content, { exact: true }).filter({ visible: true })
export const seen = (locator, timeout = 10_000) => locator.waitFor({ state: 'visible', timeout })

/** Collects what no page may do: break the content policy, fail in a script or ask another host for something. */
export async function watch(context) {
  const faults = []
  await context.addInitScript(() => {
    document.addEventListener('securitypolicyviolation', ({ violatedDirective, blockedURI }) => {
      console.error(`policy violation: ${violatedDirective} ${blockedURI}`)
    })
  })
  context.on('console', (message) => {
    if (message.text().startsWith('policy violation')) faults.push(message.text())
  })
  context.on('weberror', (problem) => faults.push(`script error: ${problem.error().message}`))
  context.on('request', (request) => {
    const { origin, protocol } = new URL(request.url())
    if (origin !== address && protocol !== 'data:') faults.push(`request to another host: ${origin}`)
  })
  return faults
}

export async function visit(context) {
  const page = await context.newPage()
  page.setDefaultTimeout(15_000)
  await page.goto('/')
  return page
}

export async function openShift(context) {
  const page = await visit(context)
  await button(page, 'Abrir turno').click()
  await seen(page.getByRole('heading', { name: 'Cola', exact: true }))
  return page
}

export async function goTo(page, view) {
  await button(page.getByRole('navigation', { name: 'Vistas' }), view).click()
  await seen(page.getByRole('heading', { name: view, exact: true, level: 2 }))
}

/** Fills the form of events. A value that is not given keeps what the form proposes. */
export async function draft(page, { type, patient, category, box, time, id }) {
  await goTo(page, 'Eventos')
  await page.getByLabel('Tipo de evento', { exact: true }).selectOption({ label: type })
  await page.getByLabel('Paciente', { exact: true }).fill(patient)
  if (category) await page.getByLabel('Categoría', { exact: true }).selectOption({ label: category })
  if (box) await page.getByLabel('Box', { exact: true }).fill(box)
  if (time) await page.getByLabel('Fecha y hora del turno', { exact: true }).fill(`2026-12-16 ${time}`)
  if (id) await page.getByLabel('Identificador del evento', { exact: true }).fill(id)
}

export const confirm = (page) => page.getByRole('button', { name: /^Confirmar / }).click()
export const lastResult = (page) => page.getByRole('region', { name: 'Último resultado' })

export async function record(page, event, expected = `Aceptado: ${event.type.toLowerCase()} de ${event.patient}.`) {
  await draft(page, event)
  await confirm(page)
  await seen(text(lastResult(page), expected))
}

export async function advanceUntil(page, time) {
  await goTo(page, 'Reloj y alertas')
  await page.getByLabel('Avanzar hasta', { exact: true }).fill(`2026-12-16 ${time}`)
  await button(page, 'Avanzar hasta esa hora').click()
  await seen(text(page, `El reloj del turno marca 16-12-2026 ${time}.`))
}

export async function chooseFile(page, content) {
  await goTo(page, 'Archivo')
  await page.getByLabel('Archivo JSONL', { exact: true })
    .setInputFiles({ name: 'turno.jsonl', mimeType: 'application/x-ndjson', buffer: Buffer.from(content) })
  await button(page, 'Importar en un turno nuevo').click()
}

/** Sends the file and waits for its evidence, which a long file takes a while to have. */
export async function importFile(page, content, patience) {
  await chooseFile(page, content)
  await button(page, 'Importar y dejar este turno').click()
  const report = page.getByRole('region', { name: 'Resultado de la reproducción' })
  await seen(report, patience)
  return report
}

export async function startShift(page, scenario) {
  await button(page, 'Iniciar otro turno').click()
  await page.getByRole('radio', { name: scenario, exact: true }).check()
  await button(page, 'Iniciar este turno').click()
}

/** Chooses a case in the cases view and runs it once the person confirms. */
export async function runCase(page, title) {
  await goTo(page, 'Casos')
  await page.getByRole('radio', { name: title, exact: true }).check()
  await button(page, 'Ejecutar el caso elegido').click()
  await button(page, 'Ejecutar y dejar este turno').click()
}

export const evidenceOf = (page, caseId, number) =>
  page.getByRole('region', { name: `Evidencia de ${caseId}, ejecución ${number}`, exact: true })

/** What the visible view shows next to the name of a fact. */
export const factOf = (page, name) =>
  page.getByText(name, { exact: true }).filter({ visible: true }).locator('xpath=following-sibling::*[1]')

export const rows = (page, name) =>
  page.getByRole('table', { name, exact: true }).locator('tbody tr')
    .evaluateAll((found) => found.map((row) => [...row.cells].map((cell) => cell.textContent.trim())))

export const alerts = (page) =>
  page.getByRole('list', { name: 'Alertas del turno' }).getByRole('listitem').allTextContents()

export const factsOf = (scope) =>
  scope.locator('dl').first().evaluate((list) =>
    Object.fromEntries([...list.querySelectorAll('div')].map((pair) => [...pair.children].map((part) => part.textContent))))

/** Asks the service the same as the page, with the cookie of its session. */
export async function read(context, path) {
  const url = `/api/v1/${path}`
  const answer = await context.request.get(url)
  assert.equal(answer.status(), 200, `GET ${path}`)
  return answer.json()
}

/** Moves the focus with the keyboard only, and fails when the control cannot be reached or does not show the focus. */
export async function tabTo(page, role, name, key = 'Tab') {
  const target = page.getByRole(role, { name, exact: true })
  for (let pressed = 0; pressed < 60; pressed += 1) {
    if (await target.evaluate((control) => control === document.activeElement)) {
      const outline = await target.evaluate((control) => getComputedStyle(control).outlineStyle)
      assert.notEqual(outline, 'none', `${name} does not show the focus`)
      return
    }
    await page.keyboard.press(key)
  }
  assert.fail(`${key} does not reach ${name}`)
}

/** The visible controls whose centre belongs to another element, after scrolling to each one. */
export const covered = (page) => page.evaluate(() =>
  [...document.querySelectorAll('main button, main input, main select')]
    .filter((control) => control.checkVisibility())
    .filter((control) => {
      control.scrollIntoView({ block: 'center', inline: 'center' })
      const { x, y, width, height } = control.getBoundingClientRect()
      return !control.contains(document.elementFromPoint(x + width / 2, y + height / 2))
    })
    .map((control) => control.textContent || control.id))

export const sidewaysScroll = (page) =>
  page.evaluate(() => document.documentElement.scrollWidth - document.documentElement.clientWidth)
