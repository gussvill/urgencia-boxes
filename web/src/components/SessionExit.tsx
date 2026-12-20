import { useEffect, useRef, useState } from 'react'
import { useOpenShift } from '../state/context'
import { Icon } from './Icon'
import './SessionExit.css'

export async function signOutBrowser() {
  const response = await fetch('/browser-session/close', {
    method: 'POST',
    credentials: 'same-origin',
    mode: 'same-origin',
    // Preserve Origin for same-site POSTs even under the site's no-referrer default.
    referrerPolicy: 'same-origin',
    signal: AbortSignal.timeout(10000),
    redirect: 'error',
    headers: { 'X-Urgency-Action': 'sign-out' },
  })
  if (response.status !== 204) throw new Error('Browser sign-out failed')
  clearShiftStorage()
}

function clearShiftStorage() {
  try {
    sessionStorage.removeItem('urgency-at-gate')
    sessionStorage.removeItem('case-executions')
    for (const key of Object.keys(sessionStorage)) {
      if (key.startsWith('origin-of-')) sessionStorage.removeItem(key)
    }
  } catch { /* Expiring the session cookies does not depend on tab storage. */ }
}

export function SessionExit({ inert }: { inert: boolean }) {
  const { changing, unresolved, run, changedElsewhere, lost } = useOpenShift()
  const hasActivity = run.queue.revision > 0 || run.queue.mode !== 'live' || changedElsewhere || Boolean(lost)
  const channel = useRef<BroadcastChannel | null>(null)
  useEffect(() => {
    if (typeof BroadcastChannel === 'undefined') return
    const current = new BroadcastChannel('urgency-session')
    channel.current = current
    current.onmessage = event => {
      if (event.data !== 'closed') return
      clearShiftStorage()
      window.location.reload()
    }
    return () => { current.close(); channel.current = null }
  }, [])
  const dialog = useRef<HTMLDialogElement>(null)
  const [busy, setBusy] = useState(false)
  const [failed, setFailed] = useState(false)
  const [confirming, setConfirming] = useState(false)
  const blocked = changing || unresolved

  async function signOut() {
    if (busy || blocked) return
    setBusy(true)
    setFailed(false)
    try {
      await signOutBrowser()
      channel.current?.postMessage('closed')
      window.location.reload()
    } catch {
      setFailed(true)
      setBusy(false)
    }
  }

  return (
    <div className="session-exit" inert={inert}>
      <button
        type="button"
        className="exit-trigger"
        aria-haspopup={hasActivity ? 'dialog' : undefined}
        disabled={busy || blocked}
        onClick={() => {
          setFailed(false)
          if (hasActivity) { setConfirming(true); dialog.current?.showModal() }
          else void signOut()
        }}
      >
        <Icon name="exit" />{busy ? 'Cerrando sesión…' : 'Cerrar sesión'}
      </button>
      {blocked && <p role="status">Resuelve la acción pendiente antes de salir.</p>}
      {failed && !confirming && <p role="alert">No se pudo confirmar el cierre. Vuelve a intentarlo.</p>}
      <dialog ref={dialog} aria-labelledby="exit-heading" onCancel={event => { if (busy) event.preventDefault() }} onClose={() => { setFailed(false); setConfirming(false) }}>
        <h2 id="exit-heading">¿Cerrar la sesión?</h2>
        <p>Volverás a la portada y perderás el acceso a este turno en las pestañas de este navegador.</p>
        <button className="exit-confirm" type="button" disabled={busy || blocked} onClick={() => void signOut()}>
          <Icon name="exit" />{busy ? 'Cerrando sesión…' : 'Confirmar cierre'}
        </button>
        {failed && confirming && <p role="alert">No se pudo confirmar el cierre. Vuelve a intentarlo.</p>}
        <button type="button" className="quiet" disabled={busy} onClick={() => dialog.current?.close()}>Cancelar</button>
      </dialog>
    </div>
  )
}
