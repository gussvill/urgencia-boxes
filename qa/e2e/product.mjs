/** The whole product in a disposable Compose project, started like the startup suite does, and a browser for it. */

import { spawn } from 'node:child_process'
import { randomBytes } from 'node:crypto'
import { access, mkdtemp, rm } from 'node:fs/promises'
import { createRequire } from 'node:module'
import { tmpdir } from 'node:os'
import { join, resolve } from 'node:path'

export const address = 'http://127.0.0.1:8080'

const modules = resolve(process.env.URGENCY_E2E_MODULES || '/opt/qa/node_modules')
const executable = resolve(process.env.URGENCY_E2E_BROWSER || '/opt/chrome-headless-shell-linux64/chrome-headless-shell')

/** Fails when the driver or the browser is missing, because a suite that skips itself proves nothing. */
export async function launchBrowser() {
  const driver = join(modules, 'playwright-core')
  await access(driver).catch(() => { throw new Error('URGENCY_E2E_MODULES names no folder with playwright-core') })
  await access(executable).catch(() => { throw new Error('URGENCY_E2E_BROWSER names no browser') })
  const { chromium } = createRequire(import.meta.url)(driver)
  return chromium.launch({ executablePath: executable, headless: true })
}

export function createProduct() {
  const project = `e2e${randomBytes(10).toString('hex')}`
  let directory
  let environment

  // The output of a command may hold credentials, so only its exit code reaches the report.
  const command = (timeout, name, ...args) => new Promise((done, fail) => {
    const child = spawn(name, args, { env: environment, stdio: 'ignore', timeout })
    child.once('error', () => fail(new Error(`${name} ${args[0]} could not start`)))
    child.once('close', (code, signal) => {
      if (code === 0) done()
      else fail(new Error(`${name} ${args[0]} failed (${signal ?? `exit ${code}`})`))
    })
  })

  return {
    async start() {
      directory = await mkdtemp(join(tmpdir(), 'e2e-'))
      environment = {
        // As in the startup suite, the settings of the caller for Compose and the simulator do not leak in.
        ...Object.fromEntries(Object.entries(process.env).filter(([name]) => !/^(COMPOSE|BEDS)_/.test(name))),
        COMPOSE_PROJECT_NAME: project,
        URGENCY_SECRETS_DIR: join(directory, 'keys'),
        BEDS_TEST_RUN_ID: 'ops-startup',
        URGENCY_KAFKA_ENABLED: 'false',
        BUILDX_NO_DEFAULT_ATTESTATIONS: '1',
      }
      await command(240_000, './dev', 'up')
    },
    /** Only the random project and the folder created here are removed. */
    async stop() {
      if (!directory) return
      try {
        await command(90_000, 'docker', 'compose', '--project-name', project, '--profile', '*', 'down', '--volumes', '--remove-orphans')
      } finally {
        await rm(directory, { recursive: true, force: true })
      }
    },
  }
}
