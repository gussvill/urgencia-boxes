/**
 * axe-core in a real browser over the console of an isolated stack, on desktop (1440 x 900) and on a phone (390 x 844,
 * touch), in five states a person meets: the empty queue, the active queue, an error, the alerts and the recovery.
 * Each state is analysed with every rule of axe-core; the verdict, serious and critical violations, is taken by
 * qa/isolated/shared.py. A negative control on each device adds a button without a name to the page and analyses it as
 * every state is; the same verdict must fail it with button-name as critical, so an analysis that silently finds
 * nothing cannot pass.
 *
 * Writes a JSON document to QA_AXE_OUTPUT with the rules violated in each state, by impact, the rules axe-core could
 * not decide, which the manual review covers, and the controls. It holds no content of the pages: every patient of the
 * shifts is fictitious anyway.
 */

import { writeFile } from 'node:fs/promises'
import { createRequire } from 'node:module'
import { join, resolve } from 'node:path'
import { launchBrowser } from '../e2e/product.mjs'
import { contextOn, desktop, phone, stacks } from '../e2e/isolated.mjs'
import { button, chooseFile, goTo, openShift, seen, startShift, text } from '../e2e/screen.mjs'

const modules = resolve(process.env.URGENCY_E2E_MODULES || '/opt/qa/node_modules')
const builder = join(modules, '@axe-core/playwright')
const AxeBuilder = createRequire(import.meta.url)(builder).default
const target = resolve(process.env.QA_AXE_OUTPUT)

/** The five states, in the order one session goes through them. Each leaves the page showing what it names. */
const states = [
  ['empty queue', async (page) => {
    await goTo(page, 'Cola', 'Plano')
  }],
  ['active queue', async (page) => {
    await startShift(page, 'Ejemplo aislado de las 11:05')
    await seen(text(page, 'Ejemplo aislado de las 11:05'))
    await goTo(page, 'Cola', 'Plano')
    await seen(page.getByRole('group', { name: 'Plano de la urgencia' }).getByRole('button', { name: /^PAC-104, / }))
  }],
  ['error', async (page) => {
    await chooseFile(page, '{"event_id":"ev-1","paciente_id":"PAC-904","tipo":"llegada","fecha_hora":"2026-12-16T10:00"}\n{"event_id":\n')
    await seen(text(page, 'Línea 2: no es un objeto JSON completo.'))
  }],
  ['alerts', async (page) => {
    await startShift(page, 'Ejemplo de saturación')
    await seen(text(page, 'Ejemplo de saturación'))
    await goTo(page, 'Alertas')
    await seen(page.getByRole('list', { name: 'Alertas del turno' }).getByRole('listitem').first())
  }],
  ['recovery', async (page) => {
    await goTo(page, 'Recuperación')
    await button(page, 'Activar la caída').click()
    await seen(text(page, 'Caída simulada activa. La pausa no está activa.'))
    await button(page, 'Pausar despachos').click()
    await seen(text(page, 'Despachos en pausa. La caída y la protección no cambiaron.'))
    await button(page, 'Restaurar el servicio').click()
    await seen(text(page, 'Servicio restablecido. La protección no se cierra por restaurar. La pausa sigue activa.'))
  }],
]

/** The rules each impact violated, with how many nodes, and the rules axe-core could not decide. */
async function analyse(page) {
  const result = await new AxeBuilder({ page }).analyze()
  const found = {}
  for (const violation of result.violations) {
    const impact = violation.impact || 'unknown'
    found[impact] = [...(found[impact] || []), `${violation.id} (${violation.nodes.length})`]
  }
  const incomplete = result.incomplete.map((rule) => rule.id).sort()
  return { violations: found, incomplete, rules: result.passes.length + result.violations.length + incomplete.length }
}

/**
 * The page of the last state with a button without a name, which a screen reader announces as a bare button, analysed
 * as every state is.
 */
async function control(page) {
  await page.evaluate(() => {
    const missing = document.createElement('button')
    missing.id = 'qa-axe-control'
    document.querySelector('main').append(missing)
  })
  try {
    return await analyse(page)
  } finally {
    await page.evaluate(() => document.getElementById('qa-axe-control')?.remove())
  }
}

const [stack] = Object.values(stacks())
const browser = await launchBrowser()
const report = { states: [], controls: [], errors: [] }
try {
  for (const [device, options] of [['desktop', desktop], ['mobile', phone]]) {
    const context = await contextOn(browser, stack, options)
    try {
      const page = await openShift(context)
      for (const [state, reach] of states) {
        const started = Date.now()
        try {
          await reach(page)
          report.states.push({ device, state, ...(await analyse(page)), seconds: (Date.now() - started) / 1000 })
        } catch (error) {
          report.errors.push({ device, state, error: String(error.message || error).split('\n')[0] })
          break
        }
      }
      report.controls.push({ device, ...(await control(page)) })
    } finally {
      await context.close()
    }
  }
} finally {
  await browser.close()
  await writeFile(target, JSON.stringify(report, null, 2))
}
