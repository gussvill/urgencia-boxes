// loadTest: ten readers, one read per second each, over the queues of two isolated fictitious shifts of 300 events.
// After 15 s of warm-up, 60 s are measured: the p95 of a read must stay under 500 ms, every answer must be the snapshot
// of its own shift, none may cross to the other one or be refused by the quota, and at least 540 must be right. QA_WARM and QA_MEASURE shorten both phases only for the
// negative control, which runs against a server that answers with the other shift and must fail these thresholds.

import { read, summary, zero } from './reading.js'

const warm = __ENV.QA_WARM || '15s'
const measure = __ENV.QA_MEASURE || '60s'
// Ten readers for 60 s make 600 reads; fewer than 540 means the readers could not keep their pace.
const reads = __ENV.QA_MIN_READS || '540'
const readers = { executor: 'constant-arrival-rate', rate: 10, timeUnit: '1s', preAllocatedVUs: 10, maxVUs: 10 }

export const options = {
  scenarios: {
    warm: { ...readers, duration: warm, exec: 'warmRead', tags: { phase: 'warm' } },
    measure: { ...readers, duration: measure, startTime: warm, exec: 'measuredRead', tags: { phase: 'measure' } },
  },
  thresholds: {
    'http_req_duration{phase:measure}': ['p(95)<500'],
    'checks{phase:measure}': ['rate==1'],
    'iterations{phase:measure}': [`count>=${reads}`],
    'quota_answers{phase:measure}': ['count==0'],
    'right_answers{phase:measure}': [`count>=${reads}`],
    crossings: ['count==0'],
    wrong_answers: ['count==0'],
  },
  summaryTrendStats: ['avg', 'min', 'med', 'max', 'p(90)', 'p(95)', 'p(99)', 'count'],
}

export function setup() {
  zero('measure')
}

export function warmRead() {
  read('warm')
}

export function measuredRead() {
  read('measure')
}

export const handleSummary = summary
