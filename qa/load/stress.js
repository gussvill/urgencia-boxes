// stressTest: after loadTest, the readers of the same two shifts rise to 10, 20 and 30, one read per second each, for
// 30 s per level, and then return to 10 for 60 s. Meanwhile a third session writes one event every 3 s, each one sent
// twice with the same key, which keeps it within the quota of 60 writes a minute. Every 429 is counted apart, and a
// write that gets one waits what Retry-After says and is sent again with the same key. The 60 s of recovery must hold
// the thresholds of loadTest again, with no read refused by the quota and at least 540 right; qa/isolated/shared.py
// then checks that no write was lost or applied twice.

import http from 'k6/http'
import exec from 'k6/execution'
import { check, sleep } from 'k6'
import { Counter } from 'k6/metrics'
import { input, published, quotaAnswers, read, summary, zero } from './reading.js'

// Writes whose two sends were applied once: the first one and its repetition with the same key answered alike.
const written = new Counter('writes_applied')
const level = (rate, startTime, phase) => ({
  executor: 'constant-arrival-rate', rate, timeUnit: '1s', duration: '30s', startTime, preAllocatedVUs: rate, maxVUs: rate,
  exec: 'stressRead', tags: { phase },
})

export const options = {
  scenarios: {
    stress10: level(10, '0s', 'stress10'),
    stress20: level(20, '30s', 'stress20'),
    stress30: level(30, '60s', 'stress30'),
    recovery: {
      executor: 'constant-arrival-rate', rate: 10, timeUnit: '1s', duration: '60s', startTime: '90s', preAllocatedVUs: 10,
      maxVUs: 10, exec: 'recoveryRead', tags: { phase: 'recovery' },
    },
    writer: {
      executor: 'constant-arrival-rate', rate: 1, timeUnit: '3s', duration: '150s', preAllocatedVUs: 1, maxVUs: 1,
      exec: 'write', tags: { phase: 'writer' },
    },
  },
  thresholds: {
    'http_req_duration{phase:recovery}': ['p(95)<500'],
    'checks{phase:recovery}': ['rate==1'],
    'iterations{phase:recovery}': ['count>=540'],
    'quota_answers{phase:recovery}': ['count==0'],
    'right_answers{phase:recovery}': ['count>=540'],
    'checks{phase:writer}': ['rate==1'],
    crossings: ['count==0'],
    wrong_answers: ['count==0'],
  },
  summaryTrendStats: ['avg', 'min', 'med', 'max', 'p(90)', 'p(95)', 'p(99)', 'count'],
}

export function setup() {
  zero('recovery')
  written.add(0)
}

export function stressRead() {
  read(exec.scenario.name)
}

export function recoveryRead() {
  read('recovery')
}

const events = `${input.base}/api/v1/events`

/** Sends one event until it is served, waiting what a 429 asks for. The key stays the same in every send. */
function send(body, key) {
  const params = {
    headers: {
      ...published,
      Cookie: `URGENCY_SESSION=${input.writer.cookie}`,
      Origin: 'http://127.0.0.1:8080',
      'X-CSRF-Token': input.writer.csrf,
      'Idempotency-Key': key,
      'Content-Type': 'application/json',
      Accept: 'application/json',
    },
    tags: { name: 'event', phase: 'writer' },
  }
  for (let tries = 0; tries < 5; tries += 1) {
    const answer = http.post(events, body, params)
    if (answer.status !== 429) return answer
    quotaAnswers.add(1, { phase: 'writer' })
    sleep(Number(answer.headers['Retry-After'] || 1))
  }
  return null
}

/** The arrival and then the triage of one fictitious patient per two iterations, a minute apart in the shift. */
export function write() {
  const index = exec.scenario.iterationInTest
  const patient = Math.floor(index / 2)
  const minute = 1 + patient
  const at = `2026-12-16T${String(Math.floor(minute / 60)).padStart(2, '0')}:${String(minute % 60).padStart(2, '0')}:00-03:00`
  const event = { event_id: `${input.writer.prefix}-${index}`, paciente_id: `PAC-7${String(patient).padStart(3, '0')}`, fecha_hora: at }
  Object.assign(event, index % 2 === 0 ? { tipo: 'llegada' } : { tipo: 'triage', categoria: 5 })
  const body = JSON.stringify(event)
  const key = `${input.writer.prefix}-key-${index}`
  const first = send(body, key)
  const again = send(body, key)
  const applied = check(again, {
    'an event and its repetition with the same key answer alike': (r) =>
      first !== null && r !== null && first.status === 200 && r.status === 200 && r.body === first.body,
  }, { phase: 'writer' })
  if (applied) written.add(1)
}

export const handleSummary = summary
