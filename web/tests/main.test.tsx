import { screen } from '@testing-library/react'
import { expect, it } from 'vitest'
import { Service } from './support/service'

it('mounts the console in the page root', async () => {
  const service = new Service(undefined)
  const container = document.createElement('div')
  container.id = 'root'
  document.body.append(container)
  await import('../src/main')
  const open = await screen.findByRole('button', { name: 'Abrir turno' })
  expect(screen.getByRole('main').contains(open)).toBe(true)
  expect(container.contains(screen.getByRole('main'))).toBe(true)
  expect(service.requests('createSession')).toHaveLength(0)
})
