import { screen } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { expect, it } from 'vitest'
import { version } from '../package.json'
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
  expect(screen.getByText(`v${version}`)).toBeTruthy()
  const technologies = screen.getByRole('list', { name: 'Tecnologías' })
  expect(Array.from(technologies.querySelectorAll('img'), image => image.alt)).toEqual([
    'React', 'TypeScript', 'Kotlin', 'Spring Boot', 'PostgreSQL', 'Apache Kafka (opcional)', 'Docker', 'Powered by AWS',
  ])
  const links = Array.from(technologies.querySelectorAll('a'))
  expect(links.map(link => link.host + link.pathname)).toEqual([
    'react.dev/', 'www.typescriptlang.org/', 'kotlinlang.org/', 'spring.io/projects/spring-boot/',
    'www.postgresql.org/', 'kafka.apache.org/', 'www.docker.com/', 'aws.amazon.com/',
  ])
  for (const link of links) {
    expect(link.protocol).toBe('https:')
    expect(link.target).toBe('_blank')
    expect(link.relList.contains('noopener')).toBe(true)
    expect(link.relList.contains('noreferrer')).toBe(true)
    expect(link.querySelector('img')?.alt).toBeTruthy()
  }
  const art = container.querySelector('.shift-art')
  expect(art?.querySelector('svg text')?.textContent).toBe('URGENCIA')
  expect(art?.querySelector('.beacon-rotor')).toBeTruthy()
  expect(art?.querySelector('.santiago .clouds-near')).toBeTruthy()
  expect(art?.querySelectorAll('.santiago .city-lights')).toHaveLength(4)
  expect(art?.querySelector('.walk-away')).toBeNull()
  expect(art?.querySelector('.window-leaves')).toBeTruthy()
  expect(art?.querySelector('.coffee-steam')).toBeTruthy()
  expect(art?.querySelectorAll('.monitor-lights > g')).toHaveLength(2)
  expect(art?.querySelectorAll('.pulse-trace use')).toHaveLength(2)
  expect(art?.querySelector(':scope > img')?.getAttribute('src')).toContain('emergency-room.webp')
  const frames = Array.from(container.querySelectorAll<HTMLImageElement>('.monitor img'))
  expect(frames.map(frame => frame.src.split('/').pop())).toEqual([
    'preview-home.webp', 'preview-plan.webp', 'preview-queue.webp', 'preview-horizon.webp',
    'preview-boxes.webp', 'preview-alerts.webp', 'preview-activity.webp', 'preview-scenarios.webp',
  ])
  const user = userEvent.setup()
  await user.click(screen.getByRole('button', { name: 'Pausar animación' }))
  await user.click(screen.getByRole('button', { name: 'Reanudar animación' }))
  expect(screen.getByRole('button', { name: 'Pausar animación' })).toBeTruthy()
  expect(service.requests('createSession')).toHaveLength(0)
})
