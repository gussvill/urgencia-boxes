/**
 * A browser on a stack of qa/isolated/stack.py. Its proxy listens on a port that Docker chose, and it serves only the
 * published address, so the browser reaches it through an HTTP proxy setting: the pages and the API calls of a context
 * keep the address 127.0.0.1:8080 that the proxy and the services accept, and only the connection goes to the port.
 */

import assert from 'node:assert/strict'
import { spawn } from 'node:child_process'
import { request } from 'node:http'
import { address } from './product.mjs'

/** The stacks that qa/isolated started for this run, by name. */
export function stacks() {
  const described = JSON.parse(process.env.URGENCY_ISOLATED_STACKS || '{}')
  assert.ok(Object.keys(described).length > 0, 'URGENCY_ISOLATED_STACKS names no stack')
  return described
}

export function contextOn(browser, stack, options = {}) {
  const server = 'http://127.0.0.1:' + stack.port
  return browser.newContext({ baseURL: address, locale: 'es-CL', timezoneId: 'Pacific/Auckland', proxy: { server }, ...options })
}

/** A phone as the matrix of the plan describes it: 390 x 844, touch and the mobile viewport. */
export const phone = {
  viewport: { width: 390, height: 844 },
  isMobile: true,
  hasTouch: true,
  deviceScaleFactor: 3,
  userAgent: 'Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/140.0.0.0 Mobile Safari/537.36',
}

export const desktop = { viewport: { width: 1440, height: 900 } }

/** The settings a stack started with, so that Compose reads its files as they were read at the start. */
function settingsOf(stack) {
  const inherited = Object.entries(process.env).filter(([name]) => !/^(COMPOSE|BEDS)_/.test(name))
  return { ...Object.fromEntries(inherited), COMPOSE_DISABLE_ENV_FILE: '1', ...stack.environment }
}

/** Runs a command on a stack. Only the exit code reaches the report: the output may hold keys. */
function run(stack, name, argv, label) {
  return new Promise((done, fail) => {
    let output = ''
    const child = spawn(name, argv, { env: settingsOf(stack), stdio: ['ignore', 'pipe', 'pipe'], timeout: 480_000 })
    child.stdout.on('data', (chunk) => { output += chunk })
    child.stderr.on('data', () => {})
    child.once('error', () => fail(new Error(`${label} could not start`)))
    child.once('close', (code, signal) => {
      if (code === 0) done(output)
      else fail(new Error(`${label} failed (${signal ?? `exit ${code}`})`))
    })
  })
}

/** Runs docker compose on the project of a stack. */
export function compose(stack, ...args) {
  const files = stack.files.flatMap((file) => ['-f', file])
  const argv = ['compose', '--project-name', stack.project, ...files, ...args]
  return run(stack, 'docker', argv, `docker compose ${args[0]}`)
}

/** Runs docker itself, for what Compose does not report, such as the instant a container started. */
export function docker(stack, ...args) {
  return run(stack, 'docker', args, `docker ${args[0]}`)
}

/** The container of a service and the instant its process started, the evidence of a restart. */
export async function started(stack, service) {
  const container = (await compose(stack, 'ps', '--quiet', service)).trim()
  assert.match(container, /^[0-9a-f]{12,64}$/, `${service} has no container`)
  return (await docker(stack, 'inspect', '--format', '{{.State.StartedAt}}', container)).trim()
}

/** Stops or starts the whole stack again with the launcher of the product, as ./dev down and ./dev up do. */
export function dev(stack, action) {
  return run(stack, 'python3', ['-I', '-B', '-c', stack.launch, action], `./dev ${action}`)
}

/** One HTTP exchange with the proxy of a stack, without a session or with the cookie and token of one. */
export function exchange(stack, method, route, { body, headers = {} } = {}) {
  const payload = body === undefined ? undefined : Buffer.from(typeof body === 'string' ? body : JSON.stringify(body))
  const options = {
    host: '127.0.0.1',
    port: stack.port,
    method,
    path: route,
    headers: {
      host: '127.0.0.1:8080',
      accept: 'application/json',
      ...(payload ? { 'content-type': 'application/json', 'content-length': payload.length } : {}),
      ...headers,
    },
    timeout: 30_000,
  }
  return new Promise((done, fail) => {
    const call = request(options, (answer) => {
      let text = ''
      answer.setEncoding('utf8')
      answer.on('data', (chunk) => { text += chunk })
      answer.on('end', () => {
        let document = null
        try { document = text.trim() ? JSON.parse(text) : null } catch { document = null }
        done({ status: answer.statusCode, document, headers: answer.headers })
      })
    })
    call.once('timeout', () => call.destroy(new Error(`${method} ${route} timed out`)))
    call.once('error', fail)
    if (payload) call.write(payload)
    call.end()
  })
}

/** Waits until the proxy of a stack answers the health of Urgencia again, after a restart. */
export async function healthy(stack, patience = 180_000) {
  const end = Date.now() + patience
  for (;;) {
    const answer = await exchange(stack, 'GET', '/api/v1/health').catch(() => ({ status: 0 }))
    if (answer.status === 200) return
    assert.ok(Date.now() < end, 'Urgencia did not answer again in time')
    await new Promise((done) => setTimeout(done, 200))
  }
}
