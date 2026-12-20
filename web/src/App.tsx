import { useEffect, useRef, useState } from 'react'
import { Refusal } from './components/CommandStatus'
import { Icon } from './components/Icon'
import { ShiftScene } from './components/ShiftScene'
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
  const [openedFromCover, setOpenedFromCover] = useState(false)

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
      {state.phase === 'open' ? (
        <Workspace openedFromCover={openedFromCover} goToTitle={() => title.current?.focus()}>{heading}</Workspace>
      ) : (
        <>
          <header><Icon name="mark" /> Urgencia Boxes</header>
          <div className="gate-copy">
            <h1>Consola de <em>urgencia</em></h1>
            {state.phase === 'starting' && <p>Cargando el turno.</p>}
            {state.phase === 'unreachable' && (
              <>
                <p>El servicio no está disponible.</p>
                <button type="button" onClick={() => ask(shift.retry)}>Reintentar</button>
              </>
            )}
            {state.phase === 'closed' && <Closed state={state} open={() => { setOpenedFromCover(true); ask(shift.openSession) }} />}
          </div>
          <p className="gate-note"><Icon name="flask" /> Usa solo datos ficticios.</p>
          <ShiftScene />
        </>
      )}
      <div role="log" aria-label="Novedades" className="visually-hidden">
        {news.map(({ id, text }) => <p key={id}>{text}</p>)}
      </div>
    </main>
  )
}

function Closed({ state, open }: { state: Extract<State, { phase: 'closed' }>; open: () => void }) {
  const { ended, opening, failure } = state
  return (
    <>
      <p>
        {ended
          ? 'La sesión terminó. Abre el turno en este navegador para recuperar tu trabajo hasta 12 horas después de la última actividad.'
          : 'Consulta la cola de espera, revisa las alertas y asigna boxes durante tu turno.'}
      </p>
      <button type="button" aria-disabled={opening} onClick={open}>Abrir turno <Icon name="next" /></button>
      {!ended && !opening && !failure && <small>Si hay un turno reciente en este navegador, se recuperará al abrirlo.</small>}
      {opening && <p>Abriendo el turno.</p>}
      {failure?.uncertain && <p className="notice error">El servicio no está disponible. Inténtalo de nuevo.</p>}
      {failure && !failure.uncertain && <Refusal failure={failure} />}
    </>
  )
}
