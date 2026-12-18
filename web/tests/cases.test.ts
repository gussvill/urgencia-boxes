import { beforeEach, describe, expect, it, vi } from 'vitest'
import { cases, inputOf, recallExecutions, rememberExecution } from '../src/state/cases'

const key = 'case-executions'

describe('the executions of the cases that this tab started', () => {
  beforeEach(() => sessionStorage.clear())

  it('has an input text for each case of the criteria', () => {
    expect(cases.map(({ id }) => id)).toEqual(['CA1', 'CA2', 'CA3', 'CA4', 'CA5', 'CA6', 'R7', 'jornada'])
    expect(cases.every(({ input }) => input.length > 0)).toBe(true)
    expect(inputOf('CA5')).toContain('falla dos veces')
  })

  it('starts empty and numbers the executions from one, in the order in which they were started', () => {
    expect(recallExecutions()).toEqual([])
    rememberExecution('CA1', 'run-11')
    expect(rememberExecution('CA5', 'run-12')).toEqual([
      { number: 1, caseId: 'CA1', runId: 'run-11' },
      { number: 2, caseId: 'CA5', runId: 'run-12' },
    ])
    expect(recallExecutions()).toHaveLength(2)
  })

  it('does not count twice a run that it already knows', () => {
    rememberExecution('CA1', 'run-11')
    expect(rememberExecution('CA1', 'run-11')).toEqual([{ number: 1, caseId: 'CA1', runId: 'run-11' }])
  })

  it('keeps the numbers going after the oldest executions leave the list', () => {
    Array.from({ length: 52 }, (_, index) => rememberExecution('CA2', `run-${index}`))
    const all = recallExecutions()
    expect(all).toHaveLength(50)
    expect(all[0]).toEqual({ number: 3, caseId: 'CA2', runId: 'run-2' })
    expect(all.at(-1)).toEqual({ number: 52, caseId: 'CA2', runId: 'run-51' })
  })

  it.each([
    ['text that is not JSON', 'no es json'],
    ['a value that is not a list', '{"number":1}'],
    ['a list of other things', '[1,"x",null,{"number":"1","caseId":"CA1","runId":"run-1"}]'],
    ['a case that does not exist', '[{"number":1,"caseId":"CA9","runId":"run-1"}]'],
    ['an execution without a run', '[{"number":1,"caseId":"CA1"}]'],
  ])('ignores %s', (_name, stored) => {
    sessionStorage.setItem(key, stored)
    expect(recallExecutions()).toEqual([])
  })

  it('keeps the valid executions of a list that has others', () => {
    sessionStorage.setItem(key, '[{"number":4,"caseId":"R7","runId":"run-4"},7,{"number":5,"caseId":"CA9","runId":"run-5"}]')
    expect(recallExecutions()).toEqual([{ number: 4, caseId: 'R7', runId: 'run-4' }])
    expect(rememberExecution('jornada', 'run-6')).toEqual([
      { number: 4, caseId: 'R7', runId: 'run-4' },
      { number: 5, caseId: 'jornada', runId: 'run-6' },
    ])
  })

  it('gives the executions back to the page that holds them when the browser refuses to store', () => {
    const refuse = vi.spyOn(Storage.prototype, 'setItem').mockImplementation(() => {
      throw new Error('quota')
    })
    try {
      const first = rememberExecution('CA3', 'run-3')
      expect(first).toEqual([{ number: 1, caseId: 'CA3', runId: 'run-3' }])
      expect(recallExecutions()).toEqual([])
      expect(recallExecutions(first)).toEqual(first)
      expect(rememberExecution('CA4', 'run-4', first)).toEqual([
        { number: 1, caseId: 'CA3', runId: 'run-3' },
        { number: 2, caseId: 'CA4', runId: 'run-4' },
      ])
    } finally {
      refuse.mockRestore()
    }
  })

  it('does not list twice an execution that the page holds and the storage has', () => {
    const held = rememberExecution('CA1', 'run-1')
    expect(recallExecutions(held)).toEqual(held)
    expect(rememberExecution('CA2', 'run-2', held)).toEqual([
      { number: 1, caseId: 'CA1', runId: 'run-1' },
      { number: 2, caseId: 'CA2', runId: 'run-2' },
    ])
    expect(recallExecutions(held)).toHaveLength(2)
  })

  it('reads nothing when the browser refuses to read', () => {
    const refuse = vi.spyOn(Storage.prototype, 'getItem').mockImplementation(() => {
      throw new Error('blocked')
    })
    try {
      expect(recallExecutions()).toEqual([])
    } finally {
      refuse.mockRestore()
    }
  })
})
