/**
 * Reads the YAML subset that the contracts use: block maps and lists, plain and single-quoted scalars, empty
 * collections and literal blocks. Anything else is an error, never a guess.
 */
export function parseYaml(source: string): unknown {
  const lines = source.split('\n')
  let at = 0

  const indentOf = (line: string) => line.length - line.trimStart().length
  const fail = (reason: string, line = at): never => {
    throw new SyntaxError(`Unsupported YAML at line ${line + 1}: ${reason}`)
  }
  const skipBlank = () => {
    while (at < lines.length && lines[at]?.trim() === '') at++
  }

  function scalar(text: string, line: number): unknown {
    if (text === '{}') return {}
    if (text === '[]') return []
    if (text === 'null' || text === '~') return null
    if (text === 'true' || text === 'false') return text === 'true'
    if (/^-?(0|[1-9]\d*)(\.\d+)?$/.test(text)) return Number(text)
    if (/^[[{&*!|>%@"`#]/.test(text)) return fail(`cannot read ${text.slice(0, 20)}`, line)
    if (/\s#|:\s/.test(text)) return fail('a comment or a nested map inside a plain text', line)
    return text
  }

  /** Joins the lines of a scalar: one line break is a space and each blank line is a line break. */
  function fold(parts: string[]): string {
    return parts.reduce((text, part) => (part === '' ? `${text}\n` : text === '' || text.endsWith('\n') ? text + part : `${text} ${part}`))
  }

  /** A value that starts on the current line and may continue on deeper ones. */
  function inline(first: string, indent: number): unknown {
    const parts = [first]
    const start = at
    at++
    if (first === '|') return literal(indent)
    const quoted = first.startsWith("'")
    const closed = () => /^'(?:[^']|'')*'$/.test(fold(parts))
    while (at < lines.length) {
      const line = lines[at] ?? ''
      if (quoted ? closed() : line.trim() !== '' && indentOf(line) <= indent) break
      parts.push(line.trim())
      at++
    }
    while (!quoted && parts.at(-1) === '') parts.pop()
    const text = fold(parts)
    if (!quoted) return scalar(text, start)
    if (!closed()) return fail('the quoted text does not end', start)
    return text.slice(1, -1).replaceAll("''", "'")
  }

  function literal(indent: number): string {
    const parts: string[] = []
    while (at < lines.length && (lines[at]?.trim() === '' || indentOf(lines[at] ?? '') > indent)) {
      parts.push(lines[at] ?? '')
      at++
    }
    const margin = indentOf(parts[0] ?? '')
    return `${parts.map((part) => part.slice(margin)).join('\n').trimEnd()}\n`
  }

  function node(indent: number): unknown {
    return /^-(\s|$)/.test((lines[at] ?? '').slice(indent)) ? list(indent) : map(indent)
  }

  function list(indent: number): unknown[] {
    const items: unknown[] = []
    for (skipBlank(); at < lines.length; skipBlank()) {
      const line = lines[at] ?? ''
      if (indentOf(line) !== indent || !/^-\s+\S/.test(line.slice(indent))) break
      const text = line.slice(indent + 1).trimStart()
      const inner = line.length - text.length
      if (entry(text)) {
        lines[at] = ' '.repeat(inner) + text
        items.push(map(inner))
      } else {
        items.push(inline(text, indent))
      }
    }
    return items
  }

  function entry(text: string): RegExpExecArray | null {
    return /^('(?:[^']|'')*'|[^'"\s][^:]*):(?:\s+(.*))?$/.exec(text)
  }

  function map(indent: number): Record<string, unknown> {
    const result: Record<string, unknown> = {}
    for (skipBlank(); at < lines.length; skipBlank()) {
      const line = lines[at] ?? ''
      if (indentOf(line) < indent || /^-\s/.test(line.slice(indent))) break
      const found = indentOf(line) === indent ? entry(line.slice(indent)) : null
      if (!found) return fail('expected a key')
      const key = (found[1] ?? '').replace(/^'(.*)'$/, '$1')
      if (key in result) return fail(`repeated key ${key}`)
      if (found[2]) {
        result[key] = inline(found[2], indent)
        continue
      }
      at++
      skipBlank()
      const next = lines[at] ?? ''
      const nested = indentOf(next) > indent || (indentOf(next) === indent && /^-\s/.test(next.slice(indent)))
      result[key] = at < lines.length && nested ? node(indentOf(next)) : null
    }
    return result
  }

  skipBlank()
  const document = node(0)
  skipBlank()
  return at < lines.length ? fail('content outside the document') : document
}
