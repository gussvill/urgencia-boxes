import { screen } from '@testing-library/react'
import { expect, it, vi } from 'vitest'
import { signOutBrowser } from '../../src/components/SessionExit'
import { openConsole } from '../support/console'
import { shift } from '../support/shift'

it('protects a shift with activity and leaves it active on cancel', async () => {
  const { service, user } = await openConsole(shift(3))
  const dialog = document.querySelector('dialog')!
  dialog.showModal = () => { dialog.open = true }
  dialog.close = () => { dialog.open = false }
  const leave = screen.getByRole('button', { name: 'Cerrar sesión' })
  await user.click(leave)
  await user.click(screen.getByRole('button', { name: 'Cancelar' }))
  expect(dialog.open).toBe(false)
  expect(screen.getByText('La cola está vacía.')).toBeTruthy()
  expect(service.requests('createSession')).toHaveLength(0)
})

it('uses a single action for an empty shift and stays visible when sign-out fails', async () => {
  const { user } = await openConsole(shift(0))
  const send = vi.fn().mockResolvedValue({ status: 403 })
  vi.stubGlobal('fetch', send)
  await user.click(screen.getByRole('button', { name: 'Cerrar sesión' }))
  expect(await screen.findByText(/No se pudo confirmar el cierre/)).toBeTruthy()
  expect(send).toHaveBeenCalledOnce()
  expect(screen.queryByRole('dialog')).toBeNull()
})

it('only forgets local case history after a confirmed browser sign-out', async () => {
  const send = vi.fn().mockResolvedValueOnce({ status: 403 }).mockResolvedValueOnce({ status: 204 })
  vi.stubGlobal('fetch', send)
  sessionStorage.setItem('case-executions', '[]')
  sessionStorage.setItem('origin-of-demo', 'live')
  sessionStorage.setItem('other', 'kept')
  await expect(signOutBrowser()).rejects.toThrow()
  expect(sessionStorage.getItem('origin-of-demo')).toBe('live')
  await signOutBrowser()
  expect(send).toHaveBeenCalledWith('/browser-session/close', expect.objectContaining({ method: 'POST', mode: 'same-origin', referrerPolicy: 'same-origin' }))
  expect(sessionStorage.getItem('case-executions')).toBeNull()
  expect(sessionStorage.getItem('origin-of-demo')).toBeNull()
  expect(sessionStorage.getItem('other')).toBe('kept')
})
