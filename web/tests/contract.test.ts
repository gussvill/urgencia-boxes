import { readFileSync } from 'node:fs'
import { describe, expect, it } from 'vitest'
import { generatedFile, renderContract, type Schema } from '../scripts/contract.ts'
import { parseYaml } from '../scripts/yaml.ts'
import { contract, violation } from './support/contract'

describe('the types generated from the contract', () => {
  it('are up to date; otherwise run npm run contract', () => {
    expect(readFileSync(generatedFile, 'utf8')).toBe(renderContract(contract))
  })
})

describe('the reader of the contract', () => {
  it('reads nested lists, folded texts, literal blocks and quoted keys', () => {
    const source = [
      'list:', '- name: one', '  values:', '  - 1', '  - true', '  - null', '- name: two', "'200':", '  text: first part', '    second part',
      '  block: |', '    line 1', '    line 2', '  empty: {}', '',
    ].join('\n')
    expect(parseYaml(source)).toEqual({
      list: [{ name: 'one', values: [1, true, null] }, { name: 'two' }],
      200: { text: 'first part second part', block: 'line 1\nline 2\n', empty: {} },
    })
  })

  it.each(['list: [1, 2]', 'name: &anchor one', 'name: "one"'])('stops at a form that it does not read: %s', (source) => {
    expect(() => parseYaml(source)).toThrow('Unsupported YAML at line 1')
  })

  it('keeps every documented example inside its schema', () => {
    const wrong: string[] = []
    let checked = 0
    for (const [path, methods] of Object.entries(contract.paths)) {
      for (const operation of Object.values(methods)) {
        const contents = [operation.requestBody, ...Object.values(operation.responses)].map((part) => part?.content?.['application/json'])
        for (const media of contents) {
          const examples = [media?.example, ...Object.values(media?.examples ?? {}).map(({ value }) => value)].filter((value) => value !== undefined)
          for (const value of examples) {
            checked += 1
            const reason = violation(media?.schema ?? {}, value)
            if (reason) wrong.push(`${path}: ${reason}`)
          }
        }
      }
    }
    expect(wrong).toEqual([])
    expect(checked).toBeGreaterThan(40)
  })
})

describe('the check of requests and answers', () => {
  const event: Schema = { $ref: '#/components/schemas/Event' }
  const valid = { event_id: 'ev-1', paciente_id: 'PAC-901', tipo: 'triage', fecha_hora: '2026-12-16T10:00:00-03:00', categoria: 3 }

  it('accepts a valid event', () => {
    expect(violation(event, valid)).toBeUndefined()
  })

  it.each([
    ['a category out of range', { ...valid, categoria: 6 }],
    ['a category as text', { ...valid, categoria: '3' }],
    ['a triage without category', { ...valid, categoria: undefined }],
    ['a time without zone', { ...valid, fecha_hora: '2026-12-16T10:00:00' }],
    ['an identifier with spaces', { ...valid, paciente_id: 'PAC 901' }],
    ['an unknown type', { ...valid, tipo: 'traslado' }],
    ['an empty event', {}],
  ])('rejects %s', (_, value) => {
    expect(violation(event, JSON.parse(JSON.stringify(value)))).toBeTruthy()
  })

  it('names the field that is missing, unknown or out of its list', () => {
    const run: Schema = { $ref: '#/components/schemas/Run' }
    expect(violation(run, { runId: 'run-1' })).toBe('$.revision is missing')
    expect(violation(run, { runId: 'run-1', revision: 1, owner: 'x' })).toBe('$.owner is not in the contract')
    expect(violation({ $ref: '#/components/schemas/RunMode' }, 'paused')).toBe('$ is not a listed value')
  })
})
