import { screen, waitFor, within } from '@testing-library/react'
import { describe, expect, it } from 'vitest'
import { limits } from '../../src/api/contract'
import { announced, changeElsewhere, chooseFile, column, goTo, importButton, importChosen, jsonl, openConsole, startShift } from '../support/console'
import { answer, LostAnswer, refusal, type Service } from '../support/service'
import { example, imported, shift } from '../support/shift'

const arrival = { event_id: 'ev-1', paciente_id: 'PAC-901', tipo: 'llegada', fecha_hora: '2026-12-16T10:00' }
const triage = { event_id: 'ev-2', paciente_id: 'PAC-901', tipo: 'triage', fecha_hora: '2026-12-16T10:10', categoria: 3 }
const findings = () => within(screen.getByRole('list', { name: 'Problemas del archivo' })).getAllByRole('listitem').map((item) => item.textContent)
const nothingApplied = 'No se aplicó ninguna línea. El turno visible sigue igual.'

function acceptImport(service: Service) {
  service.on('importEvents', () => {
    service.shift = shift(2, { runId: 'run-2', mode: 'replay' })
    service.evidence.set('run-2', imported('run-2', 2, [
      { line: 1, eventId: 'ev-1', outcome: 'accepted', reason: null },
      { line: 2, eventId: 'ev-2', outcome: 'accepted', reason: null },
    ]))
    return answer(202, { runId: 'run-2' })
  })
}

describe('W3 · files that cannot be imported', () => {
  async function openImport() {
    const opened = await openConsole(example.atTheLimit)
    await goTo(opened.user, 'Archivo')
    return opened
  }

  it('names the malformed line, sends nothing and accepts the corrected file', async () => {
    const { service, user } = await openImport()
    await chooseFile(user, jsonl(arrival, '{"event_id":"ev-2",', triage))
    await user.click(importButton())
    await screen.findByText(nothingApplied)
    expect(findings()).toEqual(['Línea 2: no es un objeto JSON completo.'])
    expect(service.requests('importEvents')).toHaveLength(0)
    await goTo(user, 'Cola')
    expect(column('Cola de espera', 'Paciente')).toHaveLength(4)
    await goTo(user, 'Archivo')

    acceptImport(service)
    await chooseFile(user, jsonl(arrival, triage))
    expect(screen.queryByRole('list', { name: 'Problemas del archivo' })).toBeNull()
    await importChosen(user)
    await screen.findByRole('region', { name: 'Resultado de la reproducción' })
    // The form forgets the imported file, so another click does not open a second run.
    await user.click(importButton())
    await waitFor(() => expect(findings()).toEqual(['Elige un archivo.']))
    expect(service.requests('importEvents')).toHaveLength(1)
  })

  it.each([
    ['an empty file', '', 'El archivo está vacío.'],
    ['a file over the size limit', 'x'.repeat(limits.importFile.maxBytes + 1), 'El archivo mide 2097153 bytes y el límite es 2097152.'],
    ['a file over the line limit', '{}\n'.repeat(limits.importFile.maxLines + 1), 'El archivo tiene 5001 líneas y el límite es 5000.'],
    ['a list instead of an event', '[]\n', 'Línea 1: no es un objeto JSON completo.'],
  ])('explains %s without calling the service', async (_, content, expected) => {
    const { service, user } = await openImport()
    await chooseFile(user, content)
    await user.click(importButton())
    await waitFor(() => expect(findings()).toEqual([expected]))
    expect(service.requests('importEvents')).toHaveLength(0)
  })

  it('names the line that is not UTF-8', async () => {
    const { user } = await openImport()
    const bytes = new TextEncoder().encode(jsonl(arrival, { ...triage, nota: 'x' }))
    bytes[bytes.lastIndexOf('x'.charCodeAt(0))] = 0xff
    await chooseFile(user, bytes)
    await user.click(importButton())
    await waitFor(() => expect(findings()).toEqual(['Línea 2: el texto no está en UTF-8.']))
  })

  it('sends a file with exactly the bytes and the lines of the limits', async () => {
    const { service, user } = await openImport()
    service.on('importEvents', () => refusal(422, 'invalid_event'))
    const { maxBytes, maxLines } = limits.importFile
    const width = Math.floor(maxBytes / maxLines)
    const line = JSON.stringify(arrival)
    const lines = Array.from({ length: maxLines }, () => `${line.padEnd(width - 1)}\n`)
    lines[0] = `${line.padEnd(width - 1 + maxBytes - width * maxLines)}\n`
    await chooseFile(user, lines.join(''))
    await importChosen(user)
    await screen.findByText(nothingApplied)
    const [sent] = service.requests('importEvents')
    expect((sent?.body as Uint8Array).length).toBe(maxBytes)
  })

  it('asks before the visible shift stops being the active one, and Escape keeps it', async () => {
    const { service, user } = await openImport()
    await chooseFile(user, jsonl(arrival, triage))
    await user.click(importButton())
    const question = await screen.findByRole('group', { name: 'Confirmar importación' })
    expect(question.contains(document.activeElement)).toBe(true)
    expect(within(question).getByText('El turno que ves deja de ser el activo. El servicio conserva su evidencia.')).toBeTruthy()
    await user.keyboard('{Escape}')
    expect(screen.queryByRole('group', { name: 'Confirmar importación' })).toBeNull()
    expect(document.activeElement).toBe(importButton())
    expect(service.requests('importEvents')).toHaveLength(0)

    acceptImport(service)
    await importChosen(user)
    await screen.findByRole('region', { name: 'Resultado de la reproducción' })
    expect(document.activeElement?.textContent).toBe('Importar archivo')
  })

  it('forgets the refusal of a file when the visible shift is another one', async () => {
    const { service, user } = await openImport()
    service.on('importEvents', () => refusal(422, 'invalid_event'))
    await chooseFile(user, jsonl({ ...triage, categoria: 6 }))
    await importChosen(user)
    await screen.findByText(nothingApplied)
    await changeElsewhere(user, service, shift(3, { runId: 'run-9' }))
    await user.click(screen.getByRole('button', { name: 'Ver el turno activo' }))
    await waitFor(() => expect(screen.queryByText(nothingApplied)).toBeNull())
    expect(screen.queryByRole('list', { name: 'Problemas del archivo' })).toBeNull()
    expect(screen.queryByText('El servicio rechazó los datos. El turno no cambió.')).toBeNull()
  })

  it('forgets the refusal of a file when the person starts another shift', async () => {
    const { service, user } = await openImport()
    service.on('importEvents', () => refusal(422, 'invalid_event'))
    await chooseFile(user, jsonl({ ...triage, categoria: 6 }))
    await importChosen(user)
    await screen.findByText(nothingApplied)
    expect(findings()).toHaveLength(1)
    expect(screen.getByText('El servicio rechazó los datos. El turno no cambió.')).toBeTruthy()

    service.on('startScenario', () => {
      service.shift = shift(0, { runId: 'run-2' })
      return answer(201, { runId: 'run-2', revision: 0 })
    })
    await startShift(user, 'Turno vacío')
    await screen.findByText('La cola está vacía.')
    expect(screen.queryByText(nothingApplied)).toBeNull()
    expect(screen.queryByLabelText('Problemas del archivo')).toBeNull()
    expect(screen.queryByText('El servicio rechazó los datos. El turno no cambió.')).toBeNull()
  })

  it('leaves the fields to the service and, after its refusal, names the line and the field that break the contract', async () => {
    const { service, user } = await openImport()
    service.on('importEvents', () => refusal(422, 'invalid_event', { traceId: 'trace-9' }))
    const wrong = jsonl(
      { ...triage, categoria: 6 },
      { ...arrival, paciente_id: 'PAC 901' },
      { event_id: 'ev-3', paciente_id: 'PAC-901', tipo: 'inicio_atencion', fecha_hora: '2026-12-16 10:20' },
      { ...arrival, tipo: 'traslado' },
      { ...arrival, nota: 'sobra' },
      { ...arrival, categoria: 3 },
    )
    await chooseFile(user, wrong)
    await importChosen(user)
    await screen.findByText('El servicio rechazó los datos. El turno no cambió.')
    expect(screen.getByText('Código invalid_event · Referencia trace-9')).toBeTruthy()
    expect(findings()).toEqual([
      'Línea 1, campo categoria: debe ser un entero de 1 a 5.',
      'Línea 2, campo paciente_id: usa solo letras sin tilde, números, guion y guion bajo, hasta 128 caracteres.',
      'Línea 3, campo fecha_hora: el archivo del desafío la escribe como AAAA-MM-DDTHH:MM, sin zona.',
      'Línea 3, campo box: falta el box del inicio de atención.',
      'Línea 4, campo tipo: no es uno de los cinco tipos de evento.',
      'Línea 5, campo nota: el contrato no lo admite en este tipo de evento.',
      'Línea 6, campo categoria: el contrato no lo admite en este tipo de evento.',
    ])
    expect(screen.getByText(nothingApplied)).toBeTruthy()

    acceptImport(service)
    await chooseFile(user, jsonl(arrival, triage))
    await importChosen(user)
    await screen.findByRole('region', { name: 'Resultado de la reproducción' })
    const [first, second] = service.requests('importEvents')
    expect(second?.key).not.toBe(first?.key)
  })

  it('says so when the service gives no location and the file follows the contract', async () => {
    const { service, user } = await openImport()
    service.on('importEvents', () => refusal(422, 'invalid_event'))
    await chooseFile(user, jsonl(arrival, triage))
    await importChosen(user)
    expect(await screen.findByText('El servicio no indicó la línea y esta página no encuentra un campo fuera del contrato.')).toBeTruthy()
  })

  it('resends the same bytes with the same key after a lost answer, so the retry opens one run', async () => {
    const { service, user } = await openImport()
    service.on('importEvents', () => { throw new LostAnswer() })
    await chooseFile(user, jsonl(arrival, triage))
    await importChosen(user)
    await user.click(await screen.findByRole('button', { name: 'Consultar antes de reenviar' }))
    acceptImport(service)
    await user.click(await screen.findByRole('button', { name: 'Reenviar la misma acción' }))
    await screen.findByRole('region', { name: 'Resultado de la reproducción' })
    const [first, second] = service.requests('importEvents')
    expect(second).toEqual(first)
  })

  it('asks for a file and explains a refusal by size as a limit of the service', async () => {
    const { service, user } = await openImport()
    await user.click(importButton())
    await waitFor(() => expect(findings()).toEqual(['Elige un archivo.']))
    service.on('importEvents', () => refusal(413, 'payload_too_large'))
    await chooseFile(user, jsonl(arrival))
    await importChosen(user)
    expect(await screen.findByText('El servicio rechazó el envío por su tamaño. El turno no cambió.')).toBeTruthy()
    expect(findings()).toEqual([`El archivo mide ${jsonl(arrival).length} bytes. El contrato admite 2097152 bytes y 5000 líneas.`])
    expect(screen.getByText(nothingApplied)).toBeTruthy()
  })

  it('warns in every view that an import is in progress, and shows the reason of a blocked one', async () => {
    const { service, user } = await openImport()
    const partial = 'El servicio todavía no termina de procesar el archivo. La cola y las alertas pueden estar incompletas.'
    service.on('importEvents', () => {
      service.shift = shift(0, { runId: 'run-2', mode: 'replay' })
      return answer(202, { runId: 'run-2' })
    })
    await chooseFile(user, jsonl(arrival))
    await importChosen(user)
    await screen.findByText('El servicio todavía no entrega la evidencia de este turno.')
    await goTo(user, 'Cola')
    expect(screen.getByText(partial)).toBeTruthy()
    service.evidence.set('run-2', { runId: 'run-2', revision: 0, mode: 'replay', source: 'import', status: 'processing' })
    await user.click(screen.getByRole('button', { name: 'Actualizar' }))
    await screen.findByText('El servicio está procesando el archivo.')
    expect(screen.getByText(partial)).toBeTruthy()
    service.evidence.set('run-2', { runId: 'run-2', revision: 0, mode: 'replay', source: 'import', status: 'blocked', reason: 'Falta la jornada de referencia.' })
    await user.click(screen.getByRole('button', { name: 'Actualizar' }))
    expect(await screen.findByText('Falta la jornada de referencia.')).toBeTruthy()
    expect(screen.queryByText(partial)).toBeNull()
    expect(announced().at(-1)).toBe('El servicio terminó de procesar el archivo.')
  })
})
