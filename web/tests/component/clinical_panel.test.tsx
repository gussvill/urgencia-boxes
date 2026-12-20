import { screen, within } from '@testing-library/react'
import { expect, it } from 'vitest'
import { openConsole } from '../support/console'
import { at, example, shift } from '../support/shift'

const totals = () => within(screen.getByLabelText('Resumen del turno')).getAllByRole('definition').map(node => node.textContent)

it('shows the arrival action, five objectives and light controls on an empty shift', async () => {
  const { user } = await openConsole(shift(0))
  expect(totals()).toEqual(['0', '0', '0', '0'])
  const goals = within(screen.getByLabelText('Objetivos por categoría'))
  for (const text of ['Inmediato', '10 min', '60 min', '120 min', '240 min']) expect(goals.getByText(text)).toBeTruthy()
  const welcome = document.querySelector('.clinical-banner')
  expect(screen.getByRole('link', { name: 'Urgencia Boxes' }).getAttribute('aria-current')).toBe('page')
  expect(welcome?.querySelectorAll('.clinical-illustration i')).toHaveLength(4)
  await user.click(screen.getByRole('button', { name: 'Pausar luces' }))
  expect(welcome?.getAttribute('data-still')).toBe('true')
  expect(screen.getByRole('button', { name: 'Reanudar luces' })).toBeTruthy()
  await user.click(screen.getByRole('button', { name: 'Registrar una llegada' }))
  expect(screen.getByRole('heading', { name: 'Registrar un evento' })).toBe(document.activeElement)
})

it('keeps unclassified visits separate and counts overdue people within the waiting group', async () => {
  const { user } = await openConsole(shift(1, {
    time: '11:05:00',
    items: example.atElevenOhFive.queue.items,
    waitingTriage: [{ visitId: 'visit-200', patientId: 'PAC-200', arrivedAt: at('11:04:00') }],
  }))
  expect(totals()).toEqual(['1', '4', '0', '3'])
  expect(screen.queryByRole('button', { name: 'Pausar luces' })).toBeNull()
  await user.click(screen.getByRole('button', { name: 'Importar archivo' }))
  expect(screen.getByRole('button', { name: 'Importar archivo' }).getAttribute('aria-current')).toBe('page')
})


it('keeps the ambulance welcome separate and follows each section and tool', async () => {
  const { user } = await openConsole(shift(0))
  const scene = (selector: string) => document.querySelector(selector + ' [data-scene]')?.getAttribute('data-scene')
  const click = (name: string) => user.click(screen.getByRole('button', { name }))
  expect(scene('.places')).toBeUndefined()
  for (const [label, name] of [['Boxes', 'boxes'], ['Avisos', 'news'], ['Escenarios', 'scenarios'], ['Importar archivo', 'file']] as const) {
    await click(label)
    expect(scene('.places')).toBe(name)
    expect(document.querySelectorAll('main > header [aria-current]')).toHaveLength(1)
    expect(document.querySelector('.clinical-banner')).toBeNull()
  }
  await click('Registrar')
  expect(scene('.tool')).toBe('event')
  await click('Cerrar registrar un evento')
  await click('Reloj')
  expect(scene('.tool')).toBe('clock')
  await click('Cerrar reloj del turno')
  await click('Cola')
  expect(scene('.places')).toBe('queue')
  expect(document.querySelector('.clinical-banner')).toBeNull()
  expect(screen.getByRole('button', { name: 'Cola' }).getAttribute('aria-current')).toBe('page')
  await user.click(screen.getByRole('link', { name: 'Urgencia Boxes' }))
  expect(scene('.places')).toBeUndefined()
  expect(screen.getByRole('button', { name: 'Registrar una llegada' })).toBeTruthy()
})

it('shows just the selected tool and restores the top even on repeated navigation', async () => {
  const { user } = await openConsole(shift(0))
  const viewport = document.querySelector('.places') as HTMLElement
  for (const [label, name] of [['Escenarios', 'scenarios'], ['Registrar', 'event'], ['Reloj', 'clock'], ['Importar archivo', 'file'], ['Importar archivo', 'file'], ['Registrar', 'event'], ['Escenarios', 'scenarios'], ['Avisos', 'news'], ['Boxes', 'boxes']] as const) {
    viewport.scrollTop = 480
    const item = screen.getByRole('button', { name: label })
    await user.click(item)
    expect(viewport.scrollTop).toBe(0)
    expect(item.getAttribute('aria-current')).toBe('page')
    expect(document.querySelectorAll('main > header [aria-current]')).toHaveLength(1)
    expect(viewport.querySelectorAll('[data-scene]')).toHaveLength(1)
    expect(viewport.querySelector('[data-scene]')?.getAttribute('data-scene')).toBe(name)
    expect(viewport.querySelectorAll('.place:not([hidden]), .tool:not([hidden])')).toHaveLength(1)
  }
})

it('pauses and resumes the section illustration without changing the queue', async () => {
  const { user } = await openConsole(shift(1, { items: example.atElevenOhFive.queue.items }))
  const banner = document.querySelector('.section-banner')
  expect(banner?.querySelector('.banner-drawing')?.getAttribute('aria-hidden')).toBe('true')
  expect(banner?.querySelector('[data-scene]')?.getAttribute('data-scene')).toBe('queue')
  const before = totals()
  await user.click(screen.getByRole('button', { name: 'Pausar animación de cabecera' }))
  expect(banner?.getAttribute('data-still')).toBe('true')
  await user.click(screen.getByRole('button', { name: 'Reanudar animación de cabecera' }))
  expect(banner?.getAttribute('data-still')).toBe('false')
  expect(totals()).toEqual(before)
})

it('returns from a replay to its read-only summary and preserves the active queue', async () => {
  const { user } = await openConsole(shift(1, { mode: 'replay', items: example.atElevenOhFive.queue.items }))
  const home = screen.getByRole('link', { name: 'Urgencia Boxes' })
  const before = totals()
  await user.click(home)
  expect(home.getAttribute('aria-current')).toBe('page')
  expect(document.querySelectorAll('main > header [aria-current]')).toHaveLength(1)
  expect(screen.getByText('Reproducción · Solo lectura')).toBeTruthy()
  expect(screen.queryByRole('button', { name: 'Registrar una llegada' })).toBeNull()
  expect(screen.getByLabelText('Objetivos por categoría')).toBeTruthy()
  expect(totals()).toEqual(before)
  await user.click(screen.getByRole('button', { name: 'Ver cola de espera' }))
  expect(screen.getByRole('button', { name: 'Lista' }).getAttribute('aria-pressed')).toBe('true')
  expect(screen.getByRole('button', { name: 'Cola' }).getAttribute('aria-current')).toBe('page')
  expect(screen.queryByLabelText('Objetivos por categoría')).toBeNull()
  expect(totals()).toEqual(before)
})

it('labels the Santiago clock separately from simulated time and groups the revision under technical details', async () => {
  const { user } = await openConsole(shift(0))
  const status = within(screen.getByRole('group', { name: 'Estado del turno' }))
  expect(screen.getByRole('button', { name: /Hora real.*Santiago/ })).toBeTruthy()
  expect(status.getByText('Hora simulada del turno').nextElementSibling?.textContent).toBe('16-12-2026 00:00:00')
  const summary = status.getByText('Detalles técnicos')
  expect(summary.closest('details')?.open).toBe(false)
  await user.click(summary)
  expect(summary.closest('details')?.open).toBe(true)
  expect(status.getByText('Revisión').nextElementSibling?.textContent).toBe('0')
})
