import { describe, expect, it } from 'vitest'
import { ServiceFailure } from '../src/api/client'
import { refusalText } from '../src/lib/labels'

describe('the explanation of a refusal', () => {
  it.each([
    ['csrf_rejected', 403, 'La autorización de esta página venció y no se pudo renovar. La acción no se aplicó: recarga la página.'],
    ['idempotency_conflict', 409, 'El servicio ya recibió otra acción con esta clave. Confírmala de nuevo para enviarla con una clave nueva.'],
    ['replay_read_only', 409, 'El turno activo es una reproducción de solo lectura y no admite esta acción. Nada cambió.'],
    ['stale_dispatch', 409, 'La cola cambió desde la revisión que ves, o el turno activo es otro. La solicitud no se aplicó ni reservó nada: revisa la cola y vuelve a pedir el siguiente box.'],
    ['a_state_not_listed', 409, 'El servicio rechazó la acción por el estado actual del turno. Nada cambió.'],
    ['payload_too_large', 413, 'El servicio rechazó el envío por su tamaño. El turno no cambió.'],
    ['malformed_body', 400, 'El servicio rechazó los datos. El turno no cambió.'],
    ['origin_rejected', 403, 'El servicio rechazó la acción. El turno no cambió.'],
    ['write_quota', 429, 'Se alcanzó el límite de acciones de la sesión. La acción no se aplicó.'],
  ])('says what %s means for the person', (code, status, expected) => {
    expect(refusalText(new ServiceFailure(code, { status }), false)).toBe(expected)
  })
})
