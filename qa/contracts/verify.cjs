'use strict';
// contractTest: the four OpenAPI documents of contracts/ are sound on their own (YAML without duplicate keys,
// OpenAPI 3.0, every local reference resolves, every schema compiles, every example validates), and the responses
// that newmanTest observed from the services of this build follow them. Negative proofs show that each check
// rejects a broken input. Gaps found between a document and its service are listed, with their reason, in
// qa/contracts/reviewed.tsv; an unlisted gap or a stale review fails. Writes build/suite-reports/contractTest.xml.
const fs = require('fs');
const path = require('path');
const YAML = require('yaml');
const Ajv = require('ajv');

const ROOT = path.resolve(__dirname, '..', '..');
const CONTRACTS = path.join(ROOT, 'contracts');
const EXCHANGES = path.join(ROOT, 'build', 'qa', 'newman', 'exchanges.json');
const REPORT = path.join(ROOT, 'build', 'suite-reports', 'contractTest.xml');
const REVIEWED = path.join(__dirname, 'reviewed.tsv');
const GAP_KINDS = ['undocumented-body', 'undocumented-route', 'unobserved'];
// Which document describes the responses of each service of the record. Camas serves the official routes in
// both profiles and its private controls under /internal/v1.
const ROUTING = {
  public: () => 'urgencia.openapi.yaml',
  app: () => 'urgencia.openapi.yaml',
  assignments: () => 'assignments.openapi.yaml',
  beds: (p) => (p.startsWith('/internal/') ? 'beds.openapi.yaml' : 'camas-oficial.openapi.yaml'),
  official: () => 'camas-oficial.openapi.yaml',
};
const METHODS = ['get', 'put', 'post', 'delete', 'patch', 'head', 'options'];

function parse(text) {
  const doc = YAML.parseDocument(text, { uniqueKeys: true, prettyErrors: false });
  if (doc.errors.length) throw new Error('YAML: ' + doc.errors.map((e) => e.code || e.name).join(', '));
  const api = doc.toJS({ maxAliasCount: 0 });
  if (!api || !/^3\.0\.\d+$/.test(String(api.openapi))) throw new Error('not an OpenAPI 3.0 document');
  if (!api.paths || typeof api.paths !== 'object') throw new Error('no paths');
  return api;
}

function pointer(api, ref) {
  if (typeof ref !== 'string' || !ref.startsWith('#/')) return undefined;
  return ref
    .slice(2)
    .split('/')
    .map((part) => part.replace(/~1/g, '/').replace(/~0/g, '~'))
    .reduce((node, key) => (node && Object.prototype.hasOwnProperty.call(node, key) ? node[key] : undefined), api);
}

function walk(node, visit, at = '#') {
  if (Array.isArray(node)) node.forEach((child, i) => walk(child, visit, `${at}/${i}`));
  else if (node && typeof node === 'object') {
    visit(node, at);
    for (const [key, child] of Object.entries(node)) walk(child, visit, `${at}/${key.replace(/~/g, '~0').replace(/\//g, '~1')}`);
  }
}

function brokenRefs(api) {
  const broken = [];
  let count = 0;
  walk(api, (node, at) => {
    if (typeof node.$ref === 'string') {
      count += 1;
      if (pointer(api, node.$ref) === undefined) broken.push(`${at}: ${node.$ref}`);
    }
  });
  return { broken, count };
}

// OpenAPI 3.0 schemas are JSON Schema with nullable: express it as a JSON Schema type union.
function jsonSchema(api) {
  const copy = JSON.parse(JSON.stringify(api));
  walk(copy, (node) => {
    if (node.nullable === true) {
      if (typeof node.type === 'string') node.type = [node.type, 'null'];
      if (Array.isArray(node.enum) && !node.enum.includes(null)) node.enum.push(null);
      if (!node.type && !node.enum) {
        const alternatives = ['oneOf', 'anyOf'].find((k) => Array.isArray(node[k]));
        if (alternatives) node[alternatives].push({ type: 'null' });
      }
    }
    delete node.nullable;
  });
  return copy;
}

function validator(api) {
  const ajv = new Ajv({ allErrors: true, format: 'full', unknownFormats: 'ignore', validateSchema: false, schemaId: 'auto', logger: false });
  // OpenAPI numeric formats: integers must fit their width.
  ajv.addFormat('int32', { type: 'number', validate: (n) => Number.isInteger(n) && n >= -2147483648 && n <= 2147483647 });
  ajv.addFormat('int64', { type: 'number', validate: (n) => Number.isSafeInteger(n) });
  ajv.addSchema(jsonSchema(api), 'contract');
  const cache = new Map();
  return (at) => {
    if (!cache.has(at)) cache.set(at, ajv.compile({ $ref: 'contract' + at }));
    return cache.get(at);
  };
}

function resolve(api, node) {
  let current = node;
  for (let i = 0; current && current.$ref && i < 10; i += 1) current = pointer(api, current.$ref);
  return current;
}

function escapePointer(key) {
  return key.replace(/~/g, '~0').replace(/\//g, '~1');
}

// Every schema location of the document, as JSON pointers: components and the inline ones of the operations.
function schemaLocations(api) {
  const found = [];
  walk(api, (node, at) => {
    if (node.schema && typeof node.schema === 'object' && !at.includes('/schema/')) found.push(at + '/schema');
  });
  for (const name of Object.keys((api.components && api.components.schemas) || {})) {
    found.push('#/components/schemas/' + escapePointer(name));
  }
  return [...new Set(found)];
}

// Every example next to a schema: media types and parameters (example and examples), and schema-level examples.
function examples(api) {
  const found = [];
  walk(api, (node, at) => {
    if (node.schema && typeof node.schema === 'object') {
      if (Object.prototype.hasOwnProperty.call(node, 'example')) found.push({ at: at + '/schema', value: node.example, where: at + '/example' });
      for (const [name, entry] of Object.entries(node.examples || {})) {
        const value = resolve(api, entry);
        if (value && Object.prototype.hasOwnProperty.call(value, 'value')) {
          found.push({ at: at + '/schema', value: value.value, where: `${at}/examples/${name}` });
        }
      }
    }
  });
  for (const [name, schema] of Object.entries((api.components && api.components.schemas) || {})) {
    if (Object.prototype.hasOwnProperty.call(schema, 'example')) {
      found.push({ at: '#/components/schemas/' + escapePointer(name), value: schema.example, where: `#/components/schemas/${name}/example` });
    }
  }
  return found;
}

function errorsOf(validate) {
  return (validate.errors || []).slice(0, 5).map((e) => `${e.dataPath || '/'} ${e.message}`).join('; ');
}

function operationOf(api, method, requestPath) {
  const plain = requestPath.split('?')[0];
  for (const [template, item] of Object.entries(api.paths)) {
    const pattern = new RegExp('^' + template.replace(/[.*+?^$()|[\]\\]/g, '\\$&').replace(/\{[^/}]+\}/g, '[^/]+') + '$');
    if (pattern.test(plain) && item[method.toLowerCase()]) {
      return { template, at: `#/paths/${escapePointer(template)}/${method.toLowerCase()}`, operation: item[method.toLowerCase()] };
    }
  }
  return null;
}

// newmanTest withholds the body of the evidence of the official day, which holds the private day: only its status and
// media type can be checked, and no other exchange may come without its body.
const WITHHELD = { collection: 'urgencia-operacion.postman_collection.json', method: 'GET', path: /^\/api\/v1\/runs\/[^/?]+\/evidence$/ };

// The problems of one observed exchange against its document; an empty list means it complies. A gap listed in
// qa/contracts/reviewed.tsv is waived only for its exact kind, method, route and status.
function checkExchange(api, schemaAt, exchange, waived = () => false) {
  if (exchange.withheld && !(exchange.collection === WITHHELD.collection && exchange.method === WITHHELD.method && WITHHELD.path.test(exchange.path))) {
    return ['a withheld body outside the evidence of the official day'];
  }
  const found = operationOf(api, exchange.method, exchange.path);
  if (!found) {
    if ([403, 404, 405].includes(exchange.status)) return [];
    if (waived('undocumented-route', exchange.method, exchange.path.split('?')[0], exchange.status)) return [];
    return [`undocumented route answered ${exchange.status}`];
  }
  const responses = found.operation.responses || {};
  const key = [String(exchange.status), `${String(exchange.status)[0]}XX`, 'default'].find((k) => responses[k]);
  if (!key) return [`status ${exchange.status} is not documented for ${exchange.method} ${found.template}`];
  const response = resolve(api, responses[key]);
  const content = response.content || {};
  const types = Object.keys(content);
  const body = exchange.body || '';
  if (!types.length) {
    if (!body.trim() || waived('undocumented-body', exchange.method, found.template, exchange.status)) return [];
    return [`status ${exchange.status} documents no body but one was sent`];
  }
  const media = (exchange.contentType || '').split(';')[0].trim().toLowerCase();
  const type = types.find((t) => t.toLowerCase() === media);
  if (!type) return [`media type ${media || 'none'} is not documented (${types.join(', ')})`];
  if (!/json/.test(type) || exchange.withheld) return [];
  let value;
  try {
    value = JSON.parse(body);
  } catch (error) {
    return ['body is not JSON'];
  }
  const responseAt = responses[key].$ref ? responses[key].$ref : `${found.at}/responses/${key}`;
  const validate = schemaAt(`${responseAt}/content/${escapePointer(type)}/schema`);
  return validate(value) ? [] : [errorsOf(validate)];
}

// Reviewed gaps between the documents and the services: kind, contract, method, route, status and the reason. A
// contract that nothing in this build can answer yet is listed as unobserved with * in the other three columns.
function readReviewed(text) {
  const lines = text.split('\n').filter((line) => line.trim());
  const header = ['kind', 'contract', 'method', 'route', 'status', 'reason'];
  if (!lines.length || lines[0] !== header.join('\t')) throw new Error('the header must be ' + header.join(' '));
  return lines.slice(1).map((line, index) => {
    const cells = line.split('\t');
    const [kind, contract, method, route, status, reason] = cells;
    const where = `reviewed.tsv line ${index + 2}`;
    if (cells.length !== header.length) throw new Error(`${where}: ${cells.length} columns`);
    if (!GAP_KINDS.includes(kind)) throw new Error(`${where}: unknown kind ${kind}`);
    if (!/\.openapi\.yaml$/.test(contract)) throw new Error(`${where}: unknown contract ${contract}`);
    const whole = kind === 'unobserved';
    if (whole !== (method === '*' && route === '*' && status === '*')) throw new Error(`${where}: method, route and status do not fit ${kind}`);
    if (!whole && !(METHODS.includes(method.toLowerCase()) && route.startsWith('/') && /^[1-5][0-9]{2}$/.test(status))) {
      throw new Error(`${where}: method, route or status is not valid`);
    }
    if (!reason || reason.trim().length < 20) throw new Error(`${where}: the reason is missing`);
    return { key: [kind, contract, method.toUpperCase(), route, status].join(' '), used: false };
  });
}

function waiverFor(entries, contract) {
  return (kind, method, route, status) => {
    const entry = entries.find((e) => e.key === [kind, contract, method.toUpperCase(), route, String(status)].join(' '));
    if (entry) entry.used = true;
    return Boolean(entry);
  };
}

const cases = [];
function record(owner, name, work) {
  const started = process.hrtime.bigint();
  let problems;
  try {
    problems = work();
  } catch (error) {
    problems = [`${error.name}: ${error.message}`];
  }
  cases.push({ owner, name, problems, seconds: Number(process.hrtime.bigint() - started) / 1e9 });
}

const files = fs.readdirSync(CONTRACTS).filter((f) => f.endsWith('.openapi.yaml')).sort();
const documents = {};
for (const file of files) {
  const owner = 'contractTest.' + file.replace('.openapi.yaml', '');
  let api;
  record(owner, 'YAML sin claves duplicadas y documento OpenAPI 3.0', () => {
    api = parse(fs.readFileSync(path.join(CONTRACTS, file), 'utf8'));
    return [];
  });
  if (!api) continue;
  const schemaAt = validator(api);
  documents[file] = { api, schemaAt };
  record(owner, 'Todas las referencias locales resuelven', () => {
    const { broken, count } = brokenRefs(api);
    return count === 0 ? ['no reference found'] : broken;
  });
  record(owner, 'Todos los esquemas compilan', () => {
    const problems = [];
    for (const at of schemaLocations(api)) {
      try {
        schemaAt(at);
      } catch (error) {
        problems.push(`${at}: ${error.message}`);
      }
    }
    return problems;
  });
  record(owner, 'Todos los ejemplos cumplen su esquema', () => {
    const problems = [];
    const all = examples(api);
    for (const example of all) {
      const validate = schemaAt(example.at);
      if (!validate(example.value)) problems.push(`${example.where}: ${errorsOf(validate)}`);
    }
    return all.length ? problems : ['no example found'];
  });
}

// Provider verification against the record of newmanTest.
let reviewed = [];
record('contractTest.proveedor', 'Las brechas revisadas tienen formato y motivo', () => {
  reviewed = readReviewed(fs.readFileSync(REVIEWED, 'utf8'));
  return [];
});
let exchanges = [];
record('contractTest.proveedor', 'Existe el registro de intercambios de newmanTest', () => {
  exchanges = JSON.parse(fs.readFileSync(EXCHANGES, 'utf8'));
  return exchanges.length ? [] : ['empty record'];
});
const groups = new Map();
for (const exchange of exchanges) {
  const route = ROUTING[exchange.service];
  const file = route ? route(exchange.path) : null;
  const doc = file && documents[file];
  const found = doc ? operationOf(doc.api, exchange.method, exchange.path) : null;
  const label = found ? `${exchange.method} ${found.template} → ${exchange.status}` : 'Rutas no documentadas responden cerradas';
  const owner = 'contractTest.proveedor.' + (file ? file.replace('.openapi.yaml', '') : exchange.service);
  const key = `${owner}\u0000${label}`;
  if (!groups.has(key)) groups.set(key, { owner, label, items: [] });
  groups.get(key).items.push({ exchange, doc });
}
for (const { owner, label, items } of groups.values()) {
  record(owner, label, () =>
    items.flatMap(({ exchange, doc }) =>
      doc
        ? checkExchange(doc.api, doc.schemaAt, exchange, waiverFor(reviewed, ROUTING[exchange.service](exchange.path))).map(
            (p) => `${exchange.item}: ${p}`,
          )
        : [`${exchange.item}: no contract for ${exchange.service}`],
    ),
  );
}
for (const file of files) {
  record('contractTest.proveedor', `Se observaron respuestas de ${file}`, () => {
    const seen = [...groups.values()].some(
      (g) => g.owner === 'contractTest.proveedor.' + file.replace('.openapi.yaml', '') && g.label !== 'Rutas no documentadas responden cerradas',
    );
    // A reviewed unobserved contract is waived only while nothing answers it; once observed the review is stale.
    return seen || waiverFor(reviewed, file)('unobserved', '*', '*', '*') ? [] : ['no observed exchange'];
  });
}
record('contractTest.proveedor', 'Cada brecha revisada sigue vigente', () =>
  reviewed.filter((e) => !e.used).map((e) => `stale review: ${e.key}`),
);

// Negative proofs: each check must reject a broken input.
function rejects(work) {
  try {
    const problems = work();
    return problems.length ? [] : ['the broken input was accepted'];
  } catch (error) {
    return [];
  }
}
const base = documents['camas-oficial.openapi.yaml'];
const negative = 'contractTest.negativos';
record(negative, 'Rechaza un YAML con claves duplicadas', () =>
  rejects(() => {
    parse('openapi: 3.0.3\ninfo: {title: t, version: "1"}\npaths: {}\npaths: {}\n');
    return [];
  }),
);
record(negative, 'Rechaza un documento que no es OpenAPI 3.0', () =>
  rejects(() => {
    parse('swagger: "2.0"\npaths: {}\n');
    return [];
  }),
);
record(negative, 'Rechaza una referencia rota', () =>
  rejects(() => brokenRefs({ paths: { '/x': { get: { responses: { 200: { $ref: '#/components/responses/Missing' } } } } } }).broken),
);
record(negative, 'Rechaza un ejemplo que no cumple su esquema', () =>
  rejects(() => {
    const validate = base.schemaAt('#/components/schemas/Asignacion');
    return validate({ paciente_id: 'PAC-1' }) ? [] : ['invalid'];
  }),
);
const assigned = exchanges.find((e) => e.service === 'official' && e.method === 'POST' && e.status === 200);
// The mutations start from a real observed response; without one these proofs fail instead of passing empty.
const observed = (work) => () => (assigned ? rejects(work) : ['no observed assignment']);
record(negative, 'Rechaza una respuesta observada con un campo de más', observed(() => {
  const body = JSON.stringify({ ...JSON.parse(assigned.body), clave: 'leaked' });
  return checkExchange(base.api, base.schemaAt, { ...assigned, body });
}));
record(negative, 'Rechaza un estado HTTP no documentado', observed(() => checkExchange(base.api, base.schemaAt, { ...assigned, status: 201 })));
record(negative, 'Rechaza otro tipo de contenido', observed(() => checkExchange(base.api, base.schemaAt, { ...assigned, contentType: 'text/html' })));
record(negative, 'Rechaza una ruta no documentada que responde 200', () =>
  rejects(() => checkExchange(base.api, base.schemaAt, { method: 'GET', path: '/qa-unknown', status: 200, body: '{}' })),
);
record(negative, 'Rechaza un cuerpo retenido fuera de la evidencia de la jornada', observed(() =>
  checkExchange(base.api, base.schemaAt, { ...assigned, body: null, withheld: true })),
);
record(negative, 'Rechaza un cuerpo en una respuesta documentada sin cuerpo', () =>
  rejects(() => checkExchange(base.api, base.schemaAt, { method: 'GET', path: '/estado', status: 403, body: '{"run":"x"}' })),
);
const HEADER = 'kind\tcontract\tmethod\troute\tstatus\treason\n';
const REASON = 'A body that the document does not declare for this status.';
// 503 and 415 of POST /asignar declare no body, so a body there is a gap unless it is reviewed.
const reviewedBody = () => readReviewed(`${HEADER}undocumented-body\tcamas-oficial.openapi.yaml\tPOST\t/asignar\t503\t${REASON}\n`);
const bodyAt = (status) => ({ method: 'POST', path: '/asignar', status, contentType: 'application/json', body: '{"code":"x"}' });
record(negative, 'Rechaza un código de rechazo que el documento no declara', () =>
  rejects(() => checkExchange(base.api, base.schemaAt, bodyAt(409))),
);
record(negative, 'Una brecha revisada no cubre otro estado', () =>
  rejects(() => checkExchange(base.api, base.schemaAt, bodyAt(415), waiverFor(reviewedBody(), 'camas-oficial.openapi.yaml'))),
);
record(negative, 'Una brecha revisada no cubre otro contrato', () =>
  rejects(() => checkExchange(base.api, base.schemaAt, bodyAt(503), waiverFor(reviewedBody(), 'beds.openapi.yaml'))),
);
record(negative, 'Rechaza una revisión sin motivo', () =>
  rejects(() => readReviewed(`${HEADER}undocumented-body\tcamas-oficial.openapi.yaml\tPOST\t/asignar\t409\t\n`)),
);
record(negative, 'Rechaza una revisión de un tipo desconocido', () =>
  rejects(() => readReviewed(`${HEADER}anything\tcamas-oficial.openapi.yaml\tPOST\t/asignar\t409\t${REASON}\n`)),
);
record(negative, 'Rechaza un contrato no observado con ruta', () =>
  rejects(() => readReviewed(`${HEADER}unobserved\tassignments.openapi.yaml\tGET\t/x\t200\t${REASON}\n`)),
);
record(negative, 'Acepta una brecha revisada en su ruta y estado', () => {
  const entries = reviewedBody();
  const problems = checkExchange(base.api, base.schemaAt, bodyAt(503), waiverFor(entries, 'camas-oficial.openapi.yaml'));
  return problems.length ? problems : entries[0].used ? [] : ['the review was not marked as used'];
});
// The proof needs a valid case too: a negative check that rejects everything proves nothing.
record(negative, 'Acepta la respuesta observada sin cambios', () => (assigned ? checkExchange(base.api, base.schemaAt, assigned) : ['no observed assignment']));

const escape = (text) =>
  String(text).replace(/[&<>"]/g, (c) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;' })[c]).replace(/[\u0000-\u0008\u000b\u000c\u000e-\u001f]/g, '');
const failed = cases.filter((c) => c.problems.length);
const lines = [
  '<?xml version="1.0" encoding="UTF-8"?>',
  `<testsuite name="contractTest" tests="${cases.length}" failures="${failed.length}" errors="0" skipped="0">`,
  ...cases.map((c) => {
    const head = `  <testcase classname="${escape(c.owner)}" name="${escape(c.name)}" time="${c.seconds.toFixed(3)}"`;
    if (!c.problems.length) return head + '/>';
    return `${head}><failure message="${c.problems.length} problem(s)">${escape(c.problems.slice(0, 20).join('\n'))}</failure></testcase>`;
  }),
  '</testsuite>',
  '',
];
fs.mkdirSync(path.dirname(REPORT), { recursive: true });
fs.writeFileSync(REPORT, lines.join('\n'));
for (const c of failed) process.stderr.write(`contractTest: FAILED ${c.owner} :: ${c.name}: ${c.problems.slice(0, 5).join(' | ')}\n`);
process.stdout.write(`contractTest: ${cases.length - failed.length} of ${cases.length} cases passed\n`);
process.exit(failed.length ? 1 : 0);
