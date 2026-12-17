import { readContract, type Contract, type Schema } from '../../scripts/contract.ts'

export const contract: Contract = readContract()

const instant = /^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(\.\d+)?(Z|[+-]\d{2}:\d{2})$/

function isType(type: string, value: unknown): boolean {
  if (type === 'array') return Array.isArray(value)
  if (type === 'integer') return Number.isInteger(value)
  if (type === 'object') return typeof value === 'object' && value !== null && !Array.isArray(value)
  return typeof value === type
}

/** The first reason why a value does not follow a schema of the contract, or undefined when it does. */
export function violation(schema: Schema, value: unknown, where = '$'): string | undefined {
  if (schema.$ref) {
    const name = schema.$ref.split('/').at(-1) ?? ''
    const target = contract.components.schemas[name]
    if (!target) throw new Error(`Unknown schema ${name}`)
    return violation(target, value, where)
  }
  if (value === null && schema.nullable && (!schema.enum || schema.enum.includes(null))) return undefined
  if (schema.type && !isType(schema.type, value)) return `${where} is not ${schema.type}`
  if (schema.enum && !schema.enum.some((option) => JSON.stringify(option) === JSON.stringify(value))) return `${where} is not a listed value`
  const problem = typeof value === 'string' ? text(schema, value) : typeof value === 'number' ? number(schema, value) : undefined
  if (problem) return `${where} ${problem}`
  return members(schema, value, where) ?? alternatives(schema, value, where)
}

function text(schema: Schema, value: string): string | undefined {
  if (value.length < Number(schema.minLength ?? 0)) return 'is too short'
  if (value.length > Number(schema.maxLength ?? Infinity)) return 'is too long'
  if (schema.pattern && !new RegExp(String(schema.pattern)).test(value)) return 'does not match its pattern'
  if (schema.format === 'date-time' && !instant.test(value)) return 'is not an instant'
  return undefined
}

function number(schema: Schema, value: number): string | undefined {
  if (value < Number(schema.minimum ?? -Infinity)) return 'is too small'
  if (value > Number(schema.maximum ?? Infinity)) return 'is too large'
  return undefined
}

function members(schema: Schema, value: unknown, where: string): string | undefined {
  if (Array.isArray(value)) {
    if (value.length < Number(schema.minItems ?? 0) || value.length > Number(schema.maxItems ?? Infinity)) return `${where} has a wrong length`
    if (schema.uniqueItems && new Set(value.map((item) => JSON.stringify(item))).size < value.length) return `${where} repeats an item`
    return first(value, (item, index) => schema.items && violation(schema.items, item, `${where}[${index}]`))
  }
  if (typeof value !== 'object' || value === null) return undefined
  const fields = value as Record<string, unknown>
  const missing = schema.required?.find((name) => !(name in fields))
  if (missing) return `${where}.${missing} is missing`
  return first(Object.keys(fields), (name) => {
    const property = schema.properties?.[name]
    if (property) return violation(property, fields[name], `${where}.${name}`)
    return schema.additionalProperties === false ? `${where}.${name} is not in the contract` : undefined
  })
}

function alternatives(schema: Schema, value: unknown, where: string): string | undefined {
  const matches = (options: Schema[]) => options.filter((option) => !violation(option, value, where)).length
  if (schema.oneOf && matches(schema.oneOf) !== 1) return `${where} matches ${matches(schema.oneOf)} of the exclusive forms`
  if (schema.anyOf && matches(schema.anyOf) === 0) return `${where} matches none of the forms`
  if (schema.not && !violation(schema.not, value, where)) return `${where} has a forbidden form`
  return first(schema.allOf ?? [], (option) => violation(option, value, where))
}

function first<T>(values: T[], check: (value: T, index: number) => string | undefined): string | undefined {
  for (const [index, value] of values.entries()) {
    const problem = check(value, index)
    if (problem) return problem
  }
  return undefined
}
