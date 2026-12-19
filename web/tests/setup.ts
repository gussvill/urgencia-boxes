import { cleanup, configure } from '@testing-library/react'
import { afterEach, beforeEach, expect, vi } from 'vitest'
import { takeProblems } from './support/service'
import { widthOf } from './support/width'

// A busy machine takes longer to answer, and that is not a failure of the console.
configure({ asyncUtilTimeout: 5_000 })

beforeEach(() => {
  sessionStorage.clear()
  // The page of the tests is wide. A test of a narrow screen says so.
  vi.stubGlobal('matchMedia', widthOf('wide'))
})

afterEach(() => {
  cleanup()
  vi.unstubAllGlobals()
  vi.useRealTimers()
  expect(takeProblems(), 'requests and answers outside the contract').toEqual([])
})
