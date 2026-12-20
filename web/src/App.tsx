import { useEffect, useRef, useState } from 'react'
import { Refusal } from './components/CommandStatus'
import { Icon } from './components/Icon'
import { Workspace } from './components/Workspace'
import { ShiftContext, useShift, useSnapshot } from './state/context'
import { createShift, type State } from './state/shift'

export function App() {
  const [shift] = useState(createShift)
  useEffect(() => shift.start(), [shift])
  return (
    <ShiftContext value={shift}>
      <Console />
    </ShiftContext>
  )
}

function Console() {
  const shift = useShift()
  const { state, news } = useSnapshot()
  const title = useRef<HTMLHeadingElement>(null)
  const asked = useRef(false)

  // The button that asked for the shift disappears with the answer, and the focus cannot stay on it.
  useEffect(() => {
    if (state.phase !== 'open' || !asked.current) return
    asked.current = false
    title.current?.focus()
  }, [state.phase])

  function ask(request: () => void) {
    asked.current = true
    request()
  }

  const heading = (
    <>
      <h1 ref={title} tabIndex={-1}><span><Icon name="mark" /></span>Consola de urgencia</h1>
      <p>Usa solo datos ficticios.</p>
    </>
  )
  return (
    <main className={state.phase === 'open' ? 'console' : 'gate'}>
      {state.phase === 'open' ? <Workspace goToTitle={() => title.current?.focus()}>{heading}</Workspace> : <header>{heading}</header>}
      {state.phase === 'starting' && <p>Cargando el turno.</p>}
      {state.phase === 'unreachable' && (
        <div className="panel">
          <p>El servicio no está disponible.</p>
          <button type="button" onClick={() => ask(shift.retry)}>Reintentar</button>
        </div>
      )}
      {state.phase === 'closed' && <Closed state={state} open={() => ask(shift.openSession)} />}
      <div role="log" aria-label="Novedades" className="visually-hidden">
        {news.map(({ id, text }) => <p key={id}>{text}</p>)}
      </div>
    </main>
  )
}

function Closed({ state, open }: { state: Extract<State, { phase: 'closed' }>; open: () => void }) {
  const { ended, opening, failure } = state
  return (
    <div className="panel">
      <p>
        {ended
          ? 'La sesión terminó. Abre el turno en este navegador para recuperar tu trabajo hasta 12 horas después de la última actividad.'
          : 'Todavía no tienes un turno abierto. Al abrirlo se recuperará el trabajo reciente de este navegador si sigue disponible.'}
      </p>
      <button type="button" aria-disabled={opening} onClick={open}>Abrir turno</button>
      {opening && <p>Abriendo el turno.</p>}
      {failure?.uncertain && <p className="notice error">El servicio no está disponible. Inténtalo de nuevo.</p>}
      {failure && !failure.uncertain && <Refusal failure={failure} />}
    </div>
  )
}
