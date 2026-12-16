import { screen } from '@testing-library/react'
import { expect, it } from 'vitest'

it('mounts the application in the page root', async () => {
  const container = document.createElement('div')
  container.id = 'root'
  document.body.append(container)
  await import('../src/main')
  const main = await screen.findByRole('main')
  expect(container.contains(main)).toBe(true)
})
