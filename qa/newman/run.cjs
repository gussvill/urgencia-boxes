'use strict';
// Runs the Postman collections with Newman as a library and records each exchange and assertion.
// Credentials arrive in the environment of this process (QA_*_TOKEN) and only live in memory: no Newman reporter
// runs, so nothing but the record below is written, and the caller sanitizes the record before it leaves.
const fs = require('fs');
const path = require('path');
const newman = require('newman');

const [, , collectionsDir, output] = process.argv;
const order = [
  'camas-compartido.postman_collection.json',
  'credenciales-servicio.postman_collection.json',
  'camas-oficial.postman_collection.json',
  'urgencia-publica.postman_collection.json',
];
const settings = JSON.parse(process.env.QA_NEWMAN_TARGETS || '{}');
const values = {
  ...settings,
  appToken: process.env.QA_APP_TOKEN || '',
  assignmentsToken: process.env.QA_ASSIGNMENTS_TOKEN || '',
  bedsToken: process.env.QA_BEDS_TOKEN || '',
};
const MAX_BODY = 65536;

function header(response, name) {
  const value = response.headers.get(name);
  return value === undefined ? null : String(value);
}

function runOne(file) {
  return new Promise((resolve) => {
    const record = { collection: file, name: '', exchanges: [], assertions: [], errors: [] };
    const byRef = new Map();
    newman
      .run({
        collection: JSON.parse(fs.readFileSync(path.join(collectionsDir, file), 'utf8')),
        environment: { values: Object.entries(values).map(([key, value]) => ({ key, value, enabled: true })) },
        reporters: [],
        ignoreRedirects: true,
        insecure: false,
        timeout: 240000,
        timeoutRequest: 15000,
        timeoutScript: 10000,
      })
      .on('start', function () {
        record.name = this.summary.collection.name;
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
  const results = [];
  for (const file of order) results.push(await runOne(file));
  fs.writeFileSync(output, JSON.stringify(results), { mode: 0o600 });
})().catch((error) => {
  process.stderr.write('newman runner failed: ' + (error && error.name) + '\n');
  process.exit(2);
});
