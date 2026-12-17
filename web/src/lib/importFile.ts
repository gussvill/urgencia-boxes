import { limits } from '../api/contract'
import { eventTypes } from './labels'
import { instantOf } from './time'

const { identifier, category, box, importFile } = limits
const shown = 20

export type Review = { bytes: Uint8Array<ArrayBuffer> } | { problems: string[] }

/**
 * Finds what makes a file impossible to import for certain: its size, its lines, its encoding and broken JSON. The
 * fields and the order of the events belong to the service.
 */
export async function review(file: File): Promise<Review> {
  if (file.size === 0) return { problems: ['El archivo está vacío.'] }
  if (file.size > importFile.maxBytes) {
    return { problems: [`El archivo mide ${file.size} bytes y el límite es ${importFile.maxBytes}.`] }
  }
  const bytes = await read(file)
  const lines = linesOf(bytes)
  if (lines.length > importFile.maxLines) {
    return { problems: [`El archivo tiene ${lines.length} líneas y el límite es ${importFile.maxLines}.`] }
  }
  const problems = lines.flatMap((line, index) => {
    const text = decode(line)
    if (text === undefined) return [`Línea ${index + 1}: el texto no está en UTF-8.`]
    return text.trim() === '' || parse(text) ? [] : [`Línea ${index + 1}: no es un objeto JSON completo.`]
  })
  return problems.length > 0 ? { problems: firstOnes(problems) } : { bytes }
}

const common = ['event_id', 'paciente_id', 'tipo', 'fecha_hora']
const own: Partial<Record<string, string>> = { triage: 'categoria', inicio_atencion: 'box' }

/** After a refusal without a place, finds the fields that may explain it. It decides nothing. */
export function diagnose(bytes: Uint8Array): string[] {
  return firstOnes(linesOf(bytes).flatMap((line, index) => {
    const event = parse(decode(line) ?? '')
    if (!event) return [`Línea ${index + 1}: no tiene un evento.`]
    return wrongFields(event).map(([name, reason]) => `Línea ${index + 1}, campo ${name}: ${reason}`)
  }))
}

function wrongFields(event: Record<string, unknown>): [string, string][] {
  const { tipo, fecha_hora: time, categoria, box: place } = event
  const isIdentifier = (value: unknown) =>
    typeof value === 'string' && value.length <= identifier.maxLength && new RegExp(identifier.pattern).test(value)
  const isTime = typeof time === 'string' && /T\d{2}:\d{2}$/.test(time) && instantOf(`${time.replace('T', ' ')}:00`) !== undefined
  const kind = typeof tipo === 'string' ? tipo : ''
  const isKnownType = Object.hasOwn(eventTypes, kind)
  const isCategory = Number.isInteger(categoria) && Number(categoria) >= category.minimum && Number(categoria) <= category.maximum
  const checks: [string, boolean, string][] = [
    ...['event_id', 'paciente_id'].map((name): [string, boolean, string] => [
      name, isIdentifier(event[name]), `usa solo letras sin tilde, números, guion y guion bajo, hasta ${identifier.maxLength} caracteres.`,
    ]),
    ['tipo', isKnownType, 'no es uno de los cinco tipos de evento.'],
    ['fecha_hora', isTime, 'el archivo del desafío la escribe como AAAA-MM-DDTHH:MM, sin zona.'],
    ...(tipo === 'triage'
      ? [['categoria', isCategory, `debe ser un entero de ${category.minimum} a ${category.maximum}.`] satisfies [string, boolean, string]]
      : []),
    ...(tipo === 'inicio_atencion'
      ? [
          ['box', typeof place === 'string' && place.trim() !== '', 'falta el box del inicio de atención.'],
          ['box', typeof place !== 'string' || place.length <= box.maxLength, `usa ${box.maxLength} caracteres como máximo.`],
        ] satisfies [string, boolean, string][]
      : []),
    ...(isKnownType ? Object.keys(event).filter((name) => !common.includes(name) && name !== own[kind]) : [])
      .map((name): [string, boolean, string] => [name, false, 'el contrato no lo admite en este tipo de evento.']),
  ]
  return checks.filter(([, valid]) => !valid).map(([name, , reason]) => [name, reason])
}

function firstOnes(problems: string[]): string[] {
  if (problems.length <= shown) return problems
  return [...problems.slice(0, shown), `Hay ${problems.length - shown} problemas más.`]
}

function read(file: File): Promise<Uint8Array<ArrayBuffer>> {
  return new Promise((resolve, reject) => {
    const reader = new FileReader()
    reader.onload = () => resolve(new Uint8Array(reader.result as ArrayBuffer))
    reader.onerror = () => reject(new Error('The browser could not read the file'))
    reader.readAsArrayBuffer(file)
  })
}

/** The physical lines. The line break at the end of the file does not open another one. */
function linesOf(bytes: Uint8Array): Uint8Array[] {
  const lines: Uint8Array[] = []
  let start = 0
  while (start < bytes.length) {
    const end = bytes.indexOf(0x0a, start)
    lines.push(bytes.subarray(start, end < 0 ? bytes.length : end))
    start = end < 0 ? bytes.length : end + 1
  }
  return lines
}

function decode(line: Uint8Array): string | undefined {
  try {
    return new TextDecoder('utf-8', { fatal: true }).decode(line)
  } catch {
    return undefined
  }
}

function parse(text: string): Record<string, unknown> | undefined {
  try {
    const value: unknown = JSON.parse(text)
    return typeof value === 'object' && value !== null && !Array.isArray(value) ? (value as Record<string, unknown>) : undefined
  } catch {
    return undefined
  }
}
