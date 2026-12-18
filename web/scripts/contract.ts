/**
 * Writes src/api/contract.ts from contracts/urgencia.openapi.yaml: the types, the routes and the input limits that
 * the console uses. Run it with `npm run contract` after a change of the contract; a test detects a stale file.
 */
import { readFileSync, realpathSync, writeFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { argv } from 'node:process'
import { parseYaml } from './yaml.ts'

export interface Schema {
  [keyword: string]: unknown
  $ref?: string
  type?: string
  nullable?: boolean
  enum?: unknown[]
  properties?: Record<string, Schema>
  required?: string[]
  items?: Schema
  oneOf?: Schema[]
  anyOf?: Schema[]
  allOf?: Schema[]
  not?: Schema
}

type Content = Record<string, { schema: Schema; example?: unknown; examples?: Record<string, { value: unknown }> }>

export interface Operation {
  operationId: string
  parameters?: { $ref: string }[]
  requestBody?: { content: Content }
  responses: Record<string, { $ref?: string; content?: Content; headers?: Record<string, unknown> }>
}

export interface Contract {
  info: { version: string }
  paths: Record<string, Partial<Record<'get' | 'post', Operation>>>
  components: {
    parameters: Record<string, { name: string; in: string; schema: Schema }>
    responses: Record<string, { content?: Content; headers?: Record<string, unknown> }>
    schemas: Record<string, Schema>
  }
}

/** The public operations that the console calls. */
const used = [
  'getBootstrap', 'createSession', 'startScenario', 'readQueue', 'recordEvent', 'importEvents', 'readHistory',
  'readAlerts', 'advanceClock', 'readEvidence', 'startDispatch', 'readDispatch', 'controlDispatch', 'urgenciaSetSimulation',
  'runCase',
]

export const contractFile = resolve(import.meta.dirname, '../../contracts/urgencia.openapi.yaml')
export const generatedFile = resolve(import.meta.dirname, '../src/api/contract.ts')

export function readContract(): Contract {
  return parseYaml(readFileSync(contractFile, 'utf8')) as Contract
}

const lastSegment = (reference: string) => reference.split('/').at(-1) ?? ''

export function renderContract(contract: Contract): string {
  const pending: string[] = []
  const written = new Map<string, string>()

  function typeOf(schema: Schema, indent: string): string {
    const type = bareType(schema, indent)
    return schema.nullable && !schema.enum?.includes(null) ? `${type} | null` : type
  }

  function bareType(schema: Schema, indent: string): string {
    if (schema.$ref) {
      const name = lastSegment(schema.$ref)
      pending.push(name)
      return name
    }
    if (schema.enum) return schema.enum.map((value) => (typeof value === 'string' ? `'${value}'` : String(value))).join(' | ')
    // Alternatives next to a list of properties only restrict their values, so the properties are the type.
    if (schema.properties) return objectType(schema.properties, schema.required ?? [], indent)
    if (schema.oneOf) return schema.oneOf.map((option) => typeOf(option, indent)).join(' | ')
    if (schema.type === 'array' && schema.items) {
      const item = typeOf(schema.items, indent)
      return / \| /.test(item.replace(/\{[^]*\}/g, '')) ? `(${item})[]` : `${item}[]`
    }
    if (schema.type === 'integer' || schema.type === 'number') return 'number'
    if (schema.type === 'string' || schema.type === 'boolean') return schema.type
    throw new Error(`No type for ${JSON.stringify(schema)}`)
  }

  function objectType(properties: Record<string, Schema>, required: string[], indent: string): string {
    const fields = Object.entries(properties).map(
      ([name, schema]) => `${indent}  ${name}${required.includes(name) ? '' : '?'}: ${typeOf(schema, `${indent}  `)}\n`,
    )
    return fields.length === 0 ? 'Record<string, never>' : `{\n${fields.join('')}${indent}}`
  }

  const shapes: string[] = []
  const routes: string[] = []
  for (const name of used) {
    const { path, method, operation } = find(contract, name)
    const parameters = (operation.parameters ?? []).map(({ $ref }) => lastSegment($ref))
    const inPath = parameters.map((id) => contract.components.parameters[id]).filter((entry) => entry?.in === 'path')
    const params = inPath.length === 0 ? 'undefined' : `{ ${inPath.map((entry) => `${entry?.name}: string`).join('; ')} }`
    const [mediaType, request] = Object.entries(operation.requestBody?.content ?? {})[0] ?? []
    const success = Object.entries(operation.responses).filter(([status]) => status.startsWith('2'))
    const [status, reply] = success[0] ?? []
    const response = reply?.content?.['application/json']?.schema
    if (success.length !== 1 || !response) throw new Error(`${name} needs exactly one successful JSON response`)
    const body = !request ? 'undefined' : mediaType === 'application/json' ? typeOf(request.schema, '    ') : 'Uint8Array<ArrayBuffer>'
    shapes.push(`  ${name}: {\n    params: ${params}\n    body: ${body}\n    response: ${typeOf(response, '    ')}\n  }\n`)
    routes.push(
      `  ${name}: {\n    method: '${method.toUpperCase()}',\n    path: '${path}',\n    success: ${status},\n` +
        `    contentType: ${mediaType ? `'${mediaType}'` : 'undefined'},\n    csrf: ${parameters.includes('Csrf')},\n` +
        `    idempotent: ${parameters.includes('IdempotencyKey')},\n  },\n`,
    )
  }
  pending.push('Error', 'Event')
  for (let name = pending.shift(); name; name = pending.shift()) {
    const schema = contract.components.schemas[name]
    if (!schema) throw new Error(`Unknown schema ${name}`)
    if (!written.has(name)) written.set(name, `export type ${name} = ${typeOf(schema, '')}\n`)
  }
  const types = [...written].sort(([one], [other]) => (one < other ? -1 : 1)).map(([, text]) => text)
  return [
    `// Generated by scripts/contract.ts from contracts/urgencia.openapi.yaml ${contract.info.version}. Do not edit.\n`,
    ...types,
    `/** Input limits of the contract. The service applies them; the console only explains them before sending. */\n` +
      `export const limits = ${limitsOf(contract)} as const\n`,
    `export interface Operations {\n${shapes.join('')}}\n`,
    `export const operations = {\n${routes.join('')}} as const\n`,
  ].join('\n')
}

export function find(contract: Contract, operationId: string): { path: string; method: 'get' | 'post'; operation: Operation } {
  for (const [path, methods] of Object.entries(contract.paths)) {
    for (const method of ['get', 'post'] as const) {
      const operation = methods[method]
      if (operation?.operationId === operationId) return { path, method, operation }
    }
  }
  throw new Error(`Unknown operation ${operationId}`)
}

function limitsOf(contract: Contract): string {
  const body = (operationId: string) => {
    const content = find(contract, operationId).operation.requestBody?.content ?? {}
    return Object.values(content)[0]?.schema ?? {}
  }
  const kinds = contract.components.schemas.Event?.oneOf ?? []
  const property = (name: string) => kinds.map((kind) => kind.properties?.[name]).find(Boolean) ?? {}
  const identifier = property('event_id')
  if (JSON.stringify(identifier) !== JSON.stringify(property('paciente_id'))) throw new Error('The identifiers have different limits')
  const category = property('categoria')
  const seconds = body('advanceClock').properties?.seconds ?? {}
  const file = body('importEvents')
  const entries: [string, Record<string, unknown>][] = [
    ['identifier', { pattern: identifier.pattern, maxLength: identifier.maxLength }],
    ['category', { minimum: category.minimum, maximum: category.maximum }],
    ['box', { maxLength: property('box').maxLength }],
    ['advance', { minimum: seconds.minimum, maximum: seconds.maximum }],
    ['importFile', { maxBytes: file['x-max-bytes'], maxLines: file['x-max-lines'] }],
  ]
  const text = entries.map(([name, values]) => {
    const fields = Object.entries(values).map(([key, value]) => {
      if (value === undefined) throw new Error(`The contract has no ${key} for ${name}`)
      return `${key}: ${typeof value === 'string' ? `'${value}'` : String(value)}`
    })
    return `  ${name}: { ${fields.join(', ')} },\n`
  })
  return `{\n${text.join('')}}`
}

if (argv[1] && import.meta.filename === realpathSync(argv[1])) {
  writeFileSync(generatedFile, renderContract(readContract()))
}
