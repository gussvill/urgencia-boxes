'use strict';
// Runs Postman collections with Newman as a library and records each exchange and assertion.
// The caller names the collections of this stage, in order, in QA_NEWMAN_ORDER, and may give a collection its own test
// data in QA_NEWMAN_VALUES (the identifiers it prepared for it). Credentials arrive in the environment of this process
// (QA_*_TOKEN) and only live in memory: no Newman reporter runs, so nothing but the record below is written, and the
// caller sanitizes the record before it leaves.
//
// The operation collection of the plan compares the day with the private reference of the challenge, which it reads
// from the environment variable officialReference, as its own runner, run-operation.cjs, gives it. That file is named by
// QA_OFFICIAL_REFERENCE and only ever lives in memory here. Without it, or with another file, the collection does not
// run and its record says that it was blocked, as run-operation.cjs refuses to start (its exit code 2).
//
// QA_NEWMAN_HOLD may stop one collection after one of its items (the restart of Urgencia at 01:30 of SCN-011): the run
// pauses there, writes the marker file and goes on once the resume file exists.
const fs = require('fs');
const path = require('path');
const { createHash } = require('crypto');
const newman = require('newman');

const [, , collectionsDir, output] = process.argv;
const order = JSON.parse(process.env.QA_NEWMAN_ORDER || '[]');
const prepared = JSON.parse(process.env.QA_NEWMAN_VALUES || '{}');
const settings = JSON.parse(process.env.QA_NEWMAN_TARGETS || '{}');
const holds = JSON.parse(process.env.QA_NEWMAN_HOLD || '{}');
const OPERATION = 'urgencia-operacion.postman_collection.json';
const REFERENCE_SHA256 = '96b75c75c430c0f2079fed652e9558d5907a473ff77969c4dfb68ac4bd23657f';
const values = {
  ...settings,
  appToken: process.env.QA_APP_TOKEN || '',
  assignmentsToken: process.env.QA_ASSIGNMENTS_TOKEN || '',
  bedsToken: process.env.QA_BEDS_TOKEN || '',
};
// A collection that polls without a pause of its own (Asignaciones waits for a state in a fixed number of reads)
// gets a short pause between requests, so its reads span the work of the service and not only a few milliseconds.
const DELAYS = { 'asignaciones.postman_collection.json': 100 };
const MAX_BODY = 65536;
// The fields of a JSON answer that the oracles of the suite read even when the body is too large to keep.
const FIELDS = ['status', 'caseId', 'source', 'mode', 'reason', 'code', 'runId', 'operationId'];

/** The private reference of the day, as run-operation.cjs reads it: the original bytes, checked by their digest. */
function reference() {
  const file = process.env.QA_OFFICIAL_REFERENCE || '';
  if (!file) return null;
  try {
    const raw = fs.readFileSync(file);
    return createHash('sha256').update(raw).digest('hex') === REFERENCE_SHA256 ? raw.toString('utf8') : null;
  } catch (error) {
    return null;
  }
}

function fields(text) {
  try {
    const value = JSON.parse(text);
    if (!value || typeof value !== 'object' || Array.isArray(value)) return null;
    return Object.fromEntries(FIELDS.filter((key) => typeof value[key] === 'string').map((key) => [key, value[key]]));
  } catch (error) {
    return null;
  }
}

function sleep(ms) {
  return new Promise((resolve) => setTimeout(resolve, ms));
}

function header(response, name) {
  const value = response.headers.get(name);
  return value === undefined ? null : String(value);
}

function runOne(file) {
  return new Promise((resolve) => {
    const record = { collection: file, name: '', exchanges: [], assertions: [], errors: [], blocked: null, held: null };
    const byRef = new Map();
    const environment = { ...values, ...(prepared[file] || {}) };
    if (file === OPERATION) {
      const raw = reference();
      if (raw === null) {
        record.blocked = 'private reference of the day missing or not the original';
        resolve(record);
        return;
      }
      environment.officialReference = raw;
    }
    const hold = holds[file];
    let run = null;
    newman
      .run({
        collection: JSON.parse(fs.readFileSync(path.join(collectionsDir, file), 'utf8')),
        environment: {
          values: Object.entries(environment).map(([key, value]) => ({ key, value: String(value), enabled: true })),
        },
        reporters: [],
        ignoreRedirects: true,
        insecure: false,
        delayRequest: DELAYS[file] || 0,
        timeout: 300000,
        timeoutRequest: 15000,
        // The reconciliation of Asignaciones waits in its script for the probe of the protection, up to 30 seconds.
        timeoutScript: 35000,
      })
      .on('start', function (error, args) {
        record.name = this.summary.collection.name;
        run = args && args.run;
      })
      .on('item', (error, args) => {
        if (!hold || !run || args.item.name !== hold.after) return;
        run.pause(async () => {
          record.held = { after: hold.after, at: Date.now() };
          fs.writeFileSync(hold.marker, '', { mode: 0o600 });
          const deadline = Date.now() + (hold.seconds || 240) * 1000;
          while (!fs.existsSync(hold.resume) && Date.now() < deadline) await sleep(200);
          record.held.resumed = fs.existsSync(hold.resume) ? Date.now() : null;
          run.resume();
        });
      })
      .on('request', (error, args) => {
        const exchange = {
          item: args.item.name,
          method: args.request.method,
          path: args.request.url.getPathWithQuery(),
          port: Number(args.request.url.port) || null,
          status: args.response ? args.response.code : null,
          contentType: args.response ? header(args.response, 'Content-Type') : null,
          cacheControl: args.response ? header(args.response, 'Cache-Control') : null,
          retryAfter: args.response ? header(args.response, 'Retry-After') : null,
          body: args.response && args.response.stream ? args.response.stream.toString('utf8').slice(0, MAX_BODY) : null,
          oversize: Boolean(args.response && args.response.stream && args.response.stream.length > MAX_BODY),
          fields: args.response && args.response.stream ? fields(args.response.stream.toString('utf8')) : null,
          error: error ? error.code || error.name || 'request_error' : null,
          seconds: args.response ? (args.response.responseTime || 0) / 1000 : 0,
        };
        byRef.set(args.cursor.ref, exchange);
        record.exchanges.push(exchange);
      })
      .on('assertion', (error, args) => {
        record.assertions.push({
          item: args.item.name,
          ref: args.cursor.ref,
          name: args.assertion,
          error: error ? String(error.message || error.name).slice(0, 500) : null,
        });
      })
      .on('exception', (error, args) => {
        record.errors.push({ item: args && args.item ? args.item.name : '', error: String(error && error.message).slice(0, 500) });
      })
      .on('script', (error, args) => {
        if (error) record.errors.push({ item: args.item.name, error: String(error.message || error.name).slice(0, 500) });
      })
      .on('done', (error, summary) => {
        if (error) record.errors.push({ item: '', error: String(error.message || error).slice(0, 500) });
        for (const failure of summary.run.failures) {
          if (failure.error && failure.error.name !== 'AssertionError') {
            record.errors.push({ item: failure.source ? failure.source.name : '', error: String(failure.error.message).slice(0, 500) });
          }
        }
        for (const assertion of record.assertions) {
          const exchange = byRef.get(assertion.ref);
          assertion.seconds = exchange ? exchange.seconds : 0;
          delete assertion.ref;
        }
        resolve(record);
      });
  });
}

(async () => {
  if (!Array.isArray(order) || order.length === 0) throw new Error('no collections to run');
  const results = [];
  for (const file of order) results.push(await runOne(file));
  fs.writeFileSync(output, JSON.stringify(results), { mode: 0o600 });
})().catch((error) => {
  process.stderr.write('newman runner failed: ' + (error && error.name) + '\n');
  process.exit(2);
});
