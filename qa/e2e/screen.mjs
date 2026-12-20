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
/** The places and their parts stay mounted, so a text may also be in a hidden one. */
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

/**
 * Hands the first request that the page sends to `url` to `handle`, and lets the browser send the next ones as they
 * are. The route stays while the page lives: when the last route of a page ends, Playwright stops intercepting its
 * requests, and a request that the page sends at that moment gets no answer and raises no event.
 */
export async function routeFirst(page, url, handle) {
  let taken = false
  await page.route(url, (route) => {
    if (taken) return route.continue()
    taken = true
    return handle(route)
  })
}

export async function visit(context) {
  const page = await context.newPage()
  page.setDefaultTimeout(15_000)
  await page.goto('/')
  return page
}

/** What the service answered to the page and what the page shows, for a failure that the locator alone does not explain. */
async function account(page, answers) {
  const bodies = await Promise.all(answers.map(async (answer) =>
    `${answer.request().method()} ${new URL(answer.url()).pathname} ${answer.status()}${answer.ok() ? '' : ` ${await answer.text().catch(() => 'no body')}`}`))
  const shown = await page.locator('body').innerText({ timeout: 1_000 }).catch(() => 'no text')
  return `The service answered: ${bodies.join(' | ') || 'nothing'}. The page shows: ${shown.replace(/\s+/g, ' ').slice(0, 600)}`
}

export async function openShift(context) {
  const page = await visit(context)
  const answers = []
  const keep = (answer) => { if (new URL(answer.url()).pathname.startsWith('/api/')) answers.push(answer) }
  page.on('response', keep)
  await button(page, 'Abrir turno').click()
  try {
    await seen(page.getByRole('heading', { name: 'Cola', exact: true }))
  } catch (reason) {
    throw new Error(`The shift did not open. ${await account(page, answers)}`, { cause: reason })
  } finally {
    page.off('response', keep)
  }
  return page
}

/** Each part of the console with the place where it is. */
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
}
export const parts = Object.keys(places)
/** The tools of the side, with the title that each one shows once it is open. */
export const tools = { Registrar: 'Registrar un evento', Reloj: 'Reloj del turno' }

const click = (target) => target.click()
const isPressed = async (control) => (await control.getAttribute('aria-pressed')) === 'true'

/** Goes to the place of a part and then to the part, with the given way to press a control. */
async function walkTo(page, part, layout, press) {
  if (part === 'Archivo') {
    const link = button(page, 'Importar archivo')
    if (!await link.getAttribute('aria-current')) await press(link, 'Importar archivo')
    await seen(page.getByRole('heading', { name: 'Importar archivo', exact: true, level: 2 }))
    return
  }
  const place = places[part]
  assert.ok(place, `The console has no part ${part}`)
  await press(button(page.getByRole('navigation', { name: 'Vistas' }), place), place)
  await seen(page.getByRole('heading', { name: place, exact: true, level: 2 }))
  const [group, option] = part === 'Cola' ? ['Ver la cola como', layout] : [`Partes de ${place}`, part]
  const choice = button(page.getByRole('group', { name: group, exact: true }), option)
  if (!(await isPressed(choice))) await press(choice, option)
  assert.equal(await isPressed(choice), true, `${option} is not the visible part`)
}

/** Opens a tool of the side unless it is open. On a narrow screen, what covers the side closes before. */
async function openToolWith(page, tool, press) {
  const opener = button(page, tool)
  if ((await opener.getAttribute('aria-expanded')) === 'true') return
  if (await opener.evaluate((control) => control.closest('[inert]') !== null)) {
    const close = page.getByRole('button', { name: /^Cerrar (el detalle|registrar un evento|reloj del turno)$/ })
    await press(close.filter({ visible: true }), 'the button that closes the panel')
  }
  await press(opener, tool)
  await seen(page.getByRole('heading', { name: tools[tool], exact: true, level: 2 }))
}

/** The table has every datum of the queue as text, so it is the layout that the journeys read unless they ask for another. */
export const goTo = (page, part, layout = 'Lista') => walkTo(page, part, layout, click)
export const openTool = (page, tool) => openToolWith(page, tool, click)

export const chooseCategory = (page, category) =>
  page.getByRole('group', { name: 'Categoría', exact: true }).getByRole('radio', { name: new RegExp(`^${category} `) }).check()

/** Fills the form of events. A value that is not given keeps what the form proposes. */
export async function draft(page, { type, patient, category, box, time, id }) {
  await openTool(page, 'Registrar')
  await page.getByLabel('Tipo de evento', { exact: true }).selectOption({ label: type })
  await page.getByLabel('Paciente', { exact: true }).fill(patient)
  if (category) await chooseCategory(page, category)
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
  await openTool(page, 'Reloj')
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
  await goTo(page, 'Otro turno')
  await button(page, 'Iniciar otro turno').click()
  await page.getByRole('radio', { name: scenario, exact: true }).check()
  await button(page, 'Iniciar este turno').click()
}

/** Chooses a case in its part and runs it once the person confirms. */
export async function runCase(page, title) {
  await goTo(page, 'Casos')
  await page.getByRole('radio', { name: title, exact: true }).check()
  await button(page, 'Ejecutar el caso elegido').click()
  await button(page, 'Ejecutar y dejar este turno').click()
}

export const evidenceOf = (page, caseId, number) =>
  page.getByRole('region', { name: `Evidencia de ${caseId}, ejecución ${number}`, exact: true })

/** What the visible part shows next to the name of a fact. */
export const factOf = (page, name) =>
  page.getByText(name, { exact: true }).filter({ visible: true }).locator('xpath=following-sibling::*[1]')

/** The rows of a table with their cells. The title of a group of rows has no cell and is not one of them. */
export const rows = (page, name) =>
  page.getByRole('table', { name, exact: true }).locator('tbody tr:has(td)')
    .evaluateAll((found) => found.map((row) => [...row.cells].map((cell) => cell.textContent.trim())))

/** The alerts as a person reads them, from the first one to the last one. The screen shows the last one first. */
export const alerts = async (page) =>
  (await page.getByRole('list', { name: 'Alertas del turno' }).getByRole('listitem').locator('> div')
    .evaluateAll((found) => found.map((alert) => [...alert.children].map((part) => part.textContent.trim()).join(' · ')))).reverse()

/** The boxes of a list, En atención or Reservados, with who has each one. */
export const boxes = (page, name) =>
  page.getByRole('list', { name, exact: true }).getByRole('listitem')
    .evaluateAll((found) => found.map((box) => [box.querySelector('header strong'), box.querySelector('.who')].map((part) => part.textContent.trim())))

export const factsOf = (scope, nth = 0) =>
  scope.locator('dl').nth(nth).evaluate((list) =>
    Object.fromEntries([...list.querySelectorAll('div')].map((pair) => [...pair.children].map((part) => part.textContent))))

/** Asks the service the same as the page, with the cookie of its session. */
export async function read(context, path) {
  const url = `/api/v1/${path}`
  const answer = await context.request.get(url)
  assert.equal(answer.status(), 200, `GET ${path}`)
  return answer.json()
}

/** Whether a control draws the focus, on itself or on the area around it that it makes pressable. */
const showsFocus = (target) => target.evaluate((control) => {
  const area = getComputedStyle(control, '::after')
  return getComputedStyle(control).outlineStyle !== 'none' || (area.content !== 'none' && area.outlineStyle !== 'none')
})

/** A bar that stays over the page while it scrolls must not cover the control that has the focus. */
const isUncovered = (target) => target.evaluate((control) => {
  const { left, top, width, height } = control.getBoundingClientRect()
  const found = document.elementFromPoint(left + width / 2, top + height / 2)
  return Boolean(found) && (control.contains(found) || found.contains(control))
})
const verifyFocus = async (target, name) => {
  assert.ok(await showsFocus(target), `${name} does not show the focus`)
  assert.ok(await isUncovered(target), `${name} has the focus behind something else`)
}

/** Moves the focus with the keyboard only, and fails when the control cannot be reached or does not show the focus. */
export async function tabTo(page, role, name, key = 'Tab') {
  const target = page.getByRole(role, { name, exact: true })
  for (let pressed = 0; pressed < 60; pressed += 1) {
    if (await target.evaluate((control) => control === document.activeElement)) {
      await verifyFocus(target, name)
      return
    }
    await page.keyboard.press(key)
  }
  assert.fail(`${key} does not reach ${name}`)
}

/**
 * Moves the focus with the keyboard to a control, in the direction where it is, and fails when the keys never get there
 * or the control does not show the focus.
 */
export async function reach(page, target, name) {
  for (let pressed = 0; pressed < 60; pressed += 1) {
    const step = await target.evaluate((control) => {
      const focused = document.activeElement ?? document.body
      if (control === focused) return 'here'
      return focused.compareDocumentPosition(control) & Node.DOCUMENT_POSITION_PRECEDING ? 'Shift+Tab' : 'Tab'
    })
    if (step === 'here') {
      await verifyFocus(target, name)
      return
    }
    await page.keyboard.press(step)
  }
  assert.fail(`The keyboard does not reach ${name}`)
}

const heading = (page, name) => page.getByRole('heading', { name, exact: true, level: 2 })
/** The ways to press a control without a mouse. */
const pressKey = (page) => async (target, name) => {
  await reach(page, target, name)
  await page.keyboard.press('Enter')
}
const tap = (target) => target.tap()

/**
 * Operates the console with the keyboard alone: Tab and Shift+Tab to a control, Enter on it, the arrows in a list and
 * the keys of the text in a field. Nothing here clicks.
 */
export const keyboard = {
  /** Counts the presses of a pointer, so that a journey of the keyboard proves that it never used one. */
  async watch(context) {
    await context.addInitScript(() => {
      window.pointerPresses = 0
      for (const type of ['pointerdown', 'mousedown', 'touchstart']) addEventListener(type, () => { window.pointerPresses += 1 }, true)
    })
  },
  async verify(page) {
    assert.equal(await page.evaluate(() => window.pointerPresses), 0, 'The keyboard journey pressed a pointer')
  },
  /** Brings the control to the hand and presses it. */
  async press(page, role, name) {
    await reach(page, page.getByRole(role, { name, exact: true }), name)
    await page.keyboard.press('Enter')
  },
  async find(page, role, name) {
    await reach(page, page.getByRole(role, { name, exact: true }), name)
  },
  async open(page) {
    await seen(button(page, 'Abrir turno'))
    await this.press(page, 'button', 'Abrir turno')
    await seen(heading(page, 'Cola'))
  },
  goTo: (page, part) => walkTo(page, part, 'Lista', pressKey(page)),
  openTool: (page, tool) => openToolWith(page, tool, pressKey(page)),
  async write(page, label, content) {
    await reach(page, page.getByLabel(label, { exact: true }), label)
    await page.keyboard.press('Control+A')
    await page.keyboard.type(content)
  },
  /** Leaves the list on the option that has this text, with the arrows and without opening it. */
  async choose(page, label, option) {
    const list = page.getByLabel(label, { exact: true })
    await reach(page, list, label)
    const options = await list.evaluate((select) => [...select.options].map(({ label: text }) => text))
    const wanted = options.indexOf(option)
    assert.notEqual(wanted, -1, `${label} offers no ${option}`)
    for (let pressed = 0; pressed <= options.length; pressed += 1) {
      const now = await list.evaluate((select) => select.selectedIndex)
      if (now === wanted) return
      await page.keyboard.press(now < wanted ? 'ArrowDown' : 'ArrowUp')
    }
    assert.fail(`The arrows do not leave ${label} on ${option}`)
  },
  /**
   * A group of radios has one stop for Tab, the chosen one, and the arrows move the choice inside the group. When none
   * is chosen, the stop is the first one and the space bar chooses it.
   */
  async pick(page, label) {
    const radio = page.getByRole('radio', { name: label, exact: true })
    const group = radio.locator('xpath=ancestor::fieldset[1]').locator('input[type="radio"]')
    const chosen = group.and(page.locator(':checked'))
    if (await chosen.count() > 0) {
      await reach(page, chosen, label)
    } else {
      await reach(page, group.first(), label)
      await page.keyboard.press('Space')
    }
    for (let pressed = 0; pressed < 10 && !(await radio.isChecked()); pressed += 1) await page.keyboard.press('ArrowDown')
    assert.equal(await radio.isChecked(), true, `The arrows do not choose ${label}`)
  },
  /** Escape closes the question that a control asked, and the focus goes back to that control. */
  async leave(page) {
    await page.keyboard.press('Escape')
  },
}

/** Operates the console with a finger: every control is tapped, and the fields receive their text as a phone gives it. */
export const touch = {
  /** Counts the touches, so that a journey of taps proves that it touched the screen. */
  async watch(context) {
    await context.addInitScript(() => {
      window.touches = 0
      addEventListener('touchstart', () => { window.touches += 1 }, true)
    })
  },
  async verify(page) {
    assert.ok(await page.evaluate(() => window.touches) > 40, 'The tap journey touched the screen too few times')
  },
  async press(page, role, name) {
    await page.getByRole(role, { name, exact: true }).tap()
  },
  async find(page, role, name) {
    await page.getByRole(role, { name, exact: true }).scrollIntoViewIfNeeded()
  },
  async open(page) {
    await seen(button(page, 'Abrir turno'))
    await this.press(page, 'button', 'Abrir turno')
    await seen(heading(page, 'Cola'))
  },
  goTo: (page, part) => walkTo(page, part, 'Lista', tap),
  openTool: (page, tool) => openToolWith(page, tool, tap),
  async write(page, label, content) {
    const field = page.getByLabel(label, { exact: true })
    await field.tap()
    await field.fill(content)
  },
  async choose(page, label, option) {
    await page.getByLabel(label, { exact: true }).selectOption({ label: option })
  },
  async pick(page, label) {
    const radio = page.getByRole('radio', { name: label, exact: true })
    await radio.tap()
    assert.equal(await radio.isChecked(), true, `Tapping ${label} does not choose it`)
  },
  async leave(page) {
    await button(page.getByRole('group', { name: /^Confirmar / }), 'Cancelar').tap()
  },
}

/**
 * The controls that a person can use now and whose centre belongs to another element, after scrolling to each one. What
 * is under an open panel is inert, and the label of a control is also a way to press it.
 */
export const covered = (page) => page.evaluate(() =>
  [...document.querySelectorAll('main button, main input, main select')]
    .filter((control) => control.checkVisibility() && !control.closest('[inert]'))
    .filter((control) => {
      control.scrollIntoView({ block: 'center', inline: 'center' })
      const { x, y, width, height } = control.getBoundingClientRect()
      const found = document.elementFromPoint(x + width / 2, y + height / 2)
      return ![control, ...(control.labels ?? [])].some((part) => part.contains(found))
    })
    .map((control) => control.textContent || control.id))

export const sidewaysScroll = (page) =>
  page.evaluate(() => document.documentElement.scrollWidth - document.documentElement.clientWidth)
