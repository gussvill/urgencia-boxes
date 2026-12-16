import { render, screen } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { describe, expect, it } from 'vitest'
import { IdentifierForm } from '../src/components/IdentifierForm'

function openForm() {
  const user = userEvent.setup()
  render(<IdentifierForm />)
  const input = screen.getByRole('textbox', { name: 'Identificador de prueba' })
  const button = screen.getByRole('button', { name: 'Comprobar formato' })
  return { user, input, button }
}

describe('identifier form', () => {
  it('offers a named input, an example and a keyboard-accessible submit button', async () => {
    const { user, input, button } = openForm()
    expect(screen.getByRole('heading', { level: 1 }).textContent).toBe('Comprobar un identificador')
    expect(input.getAttribute('aria-describedby')).toBe('hint')
    expect(screen.getByText('DEMO-0001')).toBeTruthy()
    expect(screen.getByRole('status').textContent).toBe('')
    await user.tab()
    expect(document.activeElement).toBe(input)
    await user.tab()
    expect(document.activeElement).toBe(button)
  })

  it('associates an empty-field error with the input and restores focus', async () => {
    const { user, input, button } = openForm()
    await user.click(button)
    await screen.findByText('Escribe un identificador de prueba.')
    expect(document.activeElement).toBe(input)
    expect(input.getAttribute('aria-invalid')).toBe('true')
    expect(input.getAttribute('aria-describedby')).toBe('hint error')
    expect(screen.getByRole('alert').id).toBe('error')
  })

  it('announces invalid input, accepts a correction and clears stale feedback on edit', async () => {
    const { user, input } = openForm()
    await user.type(input, 'DEMO-300{Enter}')
    await screen.findByText('Escribe DEMO en mayúsculas, un guion y cuatro dígitos.')
    expect(screen.getByRole('status').textContent).toBe('')
    await user.keyboard('8')
    expect(screen.getByRole('alert').textContent).toBe('')
    await user.keyboard('{Enter}')
    await screen.findByText('El formato es válido.')
    expect(screen.getByRole('status').textContent).toBe('El formato es válido.')
    expect(input.getAttribute('aria-invalid')).toBe('false')
    await user.keyboard('{Backspace}')
    expect(screen.getByRole('status').textContent).toBe('')
  })
})
