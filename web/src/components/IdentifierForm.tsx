import { zodResolver } from '@hookform/resolvers/zod'
import { useState } from 'react'
import { useForm } from 'react-hook-form'
import { demoIdentifier, type DemoIdentifier } from '../lib/demoIdentifier'

export function IdentifierForm() {
  const [valid, setValid] = useState(false)
  const { register, handleSubmit, clearErrors, formState: { errors } } = useForm<DemoIdentifier>({
    resolver: zodResolver(demoIdentifier),
    defaultValues: { identifier: '' },
    reValidateMode: 'onSubmit',
  })
  const error = errors.identifier?.message

  function clearFeedback() {
    clearErrors('identifier')
    setValid(false)
  }

  return (
    <main>
      <h1>Comprobar un identificador</h1>
      <p>La comprobación se realiza en este navegador. Usa solo datos de prueba.</p>
      <form onSubmit={handleSubmit(() => setValid(true))} noValidate>
        <label htmlFor="identifier">Identificador de prueba</label>
        <p id="hint">Ejemplo <code>DEMO-0001</code></p>
        <input
          id="identifier"
          autoComplete="off"
          spellCheck={false}
          required
          aria-invalid={Boolean(error)}
          aria-describedby={error ? 'hint error' : 'hint'}
          {...register('identifier', { onChange: clearFeedback })}
        />
        <div id="error" role="alert">{error}</div>
        <button type="submit">Comprobar formato</button>
        <div role="status">{valid && 'El formato es válido.'}</div>
      </form>
    </main>
  )
}
