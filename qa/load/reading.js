// What a reader of the queue does under k6, and what makes its answer wrong. Shared by load.js and stress.js.
//
// QA_LOAD_INPUT names a JSON file that qa/isolated/shared.py writes for one run: the address of the proxy and, for each
// of the two shifts, the cookie of its session, its run, its patients and the snapshot of its queue that the runner
// checked against the fictitious events it generated. The proxy serves only the published name, so every request
// carries Host 127.0.0.1:8080, as a browser on the published port does.

import http from 'k6/http'
import exec from 'k6/execution'
import { check } from 'k6'
import { Counter } from 'k6/metrics'

export const input = JSON.parse(open(__ENV.QA_LOAD_INPUT))
export const published = { Host: '127.0.0.1:8080' }

// A read whose body holds the run or a patient of the other shift.
export const crossings = new Counter('crossings')
// A read that is not a 200 with exactly the snapshot of its own shift. A 429 is not one of them: it is counted apart.
export const wrongAnswers = new Counter('wrong_answers')
// Every 429, of a read or a write: the quota answered, so the request was not served and is counted on its own.
export const quotaAnswers = new Counter('quota_answers')
// A read that answered exactly the snapshot of its own shift. A phase is measured on these, not on its iterations,
// which a 429 or an error also completes.
export const rightAnswers = new Counter('right_answers')

const snapshots = input.shifts.map((shift) => JSON.stringify(shift.snapshot))
const queue = `${input.base}/api/v1/queue`

/**
 * The body of an answer as the service wrote it. Response.json() of k6 goes through a map of Go, which sorts the fields
 * of every object, so the body is parsed here to keep their order, as the snapshot keeps it.
 */
const parsed = (answer) => JSON.parse(answer.body)

/** The body of the queue without the instant of the server, the only field a read may change. */
function comparable(answer) {
  try {
    const body = parsed(answer)
    delete body.serverTime
    return JSON.stringify(body)
  } catch (_) {
    return null
  }
}

/** The code that the service gives to an error, or why k6 got no answer: a status alone does not tell who refused. */
function refusal(answer) {
  try {
    return parsed(answer).code || 'without code'
  } catch (_) {
    return answer.error_code ? `error ${answer.error_code}` : 'not json'
  }
}

/** Why an answer is wrong: its status and its code, or the fields of the body that differ from the snapshot. */
function reason(answer, index) {
  if (answer.status !== 200) return `status ${answer.status} ${refusal(answer)}`
  try {
    const body = parsed(answer)
    const snapshot = input.shifts[index].snapshot
    const fields = [...new Set([...Object.keys(body), ...Object.keys(snapshot)])]
      .filter((field) => field !== 'serverTime' && JSON.stringify(body[field]) !== JSON.stringify(snapshot[field]))
    const items = body.items || []
    const first = items.findIndex((item, place) => JSON.stringify(item) !== JSON.stringify(snapshot.items[place]))
    const keys = first < 0 ? [] : [...new Set([...Object.keys(items[first]), ...Object.keys(snapshot.items[first] || {})])]
      .filter((key) => JSON.stringify(items[first][key]) !== JSON.stringify((snapshot.items[first] || {})[key]))
    const detail = first < 0 ? '' : ` (${items.length} items, first at ${first}: ${keys.sort().join(' ')})`
    return `fields ${fields.sort().join(' ')}${detail}`
  } catch (_) {
    return 'not json'
  }
}

/** One read of the queue by a reader. The readers alternate between the two shifts. */
export function read(phase) {
  const index = exec.scenario.iterationInTest % 2
  const shift = input.shifts[index]
  const other = input.shifts[1 - index]
  const params = {
    headers: { ...published, Cookie: `URGENCY_SESSION=${shift.cookie}`, Accept: 'application/json' },
    tags: { name: 'queue', phase },
  }
  const answer = http.get(queue, params)
  if (answer.status === 429) {
    quotaAnswers.add(1, { phase })
    return
  }
  const body = answer.body || ''
  const crossed = body.includes(other.runId) || other.patients.some((patient) => body.includes(`"${patient}"`))
  if (crossed) crossings.add(1, { phase })
  const right = check(answer, {
    'the queue of its own shift, as the snapshot': (r) => r.status === 200 && !crossed && comparable(r) === snapshots[index],
  }, { phase })
  if (right) rightAnswers.add(1, { phase })
  else wrongAnswers.add(1, { phase, reason: crossed ? 'crossed' : reason(answer, index) })
}

/**
 * Puts a zero in every counter, so a counter that nothing added to is still in the summary with its threshold, and in
 * the 429 and the right answers of each phase given, whose thresholds are on that phase.
 */
export function zero(...phases) {
  crossings.add(0)
  wrongAnswers.add(0)
  quotaAnswers.add(0)
  phases.forEach((phase) => {
    quotaAnswers.add(0, { phase })
    rightAnswers.add(0, { phase })
  })
}

/** The summary of a run as JSON, written where the runner reads it. */
export function summary(data) {
  return { [__ENV.QA_SUMMARY]: JSON.stringify(data, null, 1), stdout: '' }
}
