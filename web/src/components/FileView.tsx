import { useId, useRef, useState } from 'react'
import type { ServiceFailure } from '../api/client'
import { limits, type Evidence, type ReplaySnapshot } from '../api/contract'
import { diagnose, review } from '../lib/importFile'
import { causeWithCode, lineOutcomes } from '../lib/labels'
import { showInstant } from '../lib/time'
import { useOpenShift, useShift } from '../state/context'
import { blockOf, checkRun } from '../state/shift'
import { useCommand } from '../state/useCommand'
import { CommandStatus } from './CommandStatus'
import { Confirmation, Facts, Field, Table, usePages } from './parts'

const { maxBytes, maxLines } = limits.importFile

/** Sends a file to a new run and shows what the service did with each line. */
export function FileView() {
  const { run } = useOpenShift()
  return (
    <>
      <ImportForm />
      {run.queue.mode === 'replay' && <Replay evidence={run.evidence} />}
    </>
  )
}

/** What this page can add to a refusal of the service, which names no line, no field and no limit. */
function explain({ status }: ServiceFailure, bytes: Uint8Array): string[] {
  if (status === 413) return [`El archivo mide ${bytes.length} bytes. El contrato admite ${maxBytes} bytes y ${maxLines} líneas.`]
  if (status !== 400 && status !== 422) return []
  const found = diagnose(bytes)
  return found.length > 0 ? found : ['El servicio no indicó la línea y esta página no encuentra un campo fuera del contrato.']
}

function ImportForm() {
  const shift = useShift()
  const open = useOpenShift()
  const blockId = useId()
  const trigger = useRef<HTMLButtonElement>(null)
  const [file, setFile] = useState<File>()
  const [ready, setReady] = useState<Uint8Array<ArrayBuffer>>()
  const [problems, setProblems] = useState<string[]>([])
  const [failed, setFailed] = useState(false)

  const command = useCommand<Uint8Array<ArrayBuffer>, void>({
    send: (bytes, key) => shift.importEvents(bytes, key),
    check: () => checkRun(shift),
    onRefused(failure, bytes) {
      setFailed(true)
      setProblems(explain(failure, bytes))
    },
  })
  const block = blockOf(open, 'open', command.busy)

  function choose(chosen: File | undefined) {
    setFile(chosen)
    setReady(undefined)
    setProblems([])
    setFailed(false)
    if (command.step.name === 'refused') command.dismiss()
  }

  async function submit() {
    if (block || command.busy) return
    setProblems([])
    setFailed(false)
    const reviewed = file ? await review(file) : { problems: ['Elige un archivo.'] }
    if ('bytes' in reviewed) return setReady(reviewed.bytes)
    setProblems(reviewed.problems)
    setFailed(true)
    shift.announce('El archivo no se envió. Revisa sus problemas junto al formulario.')
  }

  function leave() {
    setReady(undefined)
    trigger.current?.focus()
  }

  return (
    <form className="panel" noValidate onSubmit={(event) => { event.preventDefault(); void submit() }}>
      <p>
        El archivo abre un turno nuevo de solo lectura y reemplaza al que ves. El servicio procesa las líneas en su orden y no pide
        reservas.
      </p>
      <Field label="Archivo JSONL" hint={`Un evento por línea, en UTF-8. Máximo ${maxBytes} bytes y ${maxLines} líneas.`}>
        {(field) => (
          <input {...field} type="file" accept=".jsonl,.ndjson,application/x-ndjson" onChange={(event) => choose(event.target.files?.[0])} />
        )}
      </Field>
      {block && <p id={blockId} className="notice">{block}</p>}
      <button ref={trigger} type="submit" aria-disabled={Boolean(block) || command.busy} aria-describedby={block ? blockId : undefined}>
        Importar en un turno nuevo
      </button>
      {ready && (
        <Confirmation
          title="Confirmar importación"
          accept="Importar y dejar este turno"
          onAccept={() => {
            leave()
            if (!block) void command.run(ready)
          }}
          onLeave={leave}
        />
      )}
      <CommandStatus command={command} />
      {failed && <p>No se aplicó ninguna línea. El turno visible sigue igual.</p>}
      {problems.length > 0 && (
        <ul className="field-error" aria-label="Problemas del archivo">
          {problems.map((problem) => <li key={problem}>{problem}</li>)}
        </ul>
      )}
    </form>
  )
}

function Replay({ evidence }: { evidence: Evidence | undefined }) {
  if (!evidence) return <p className="notice">El servicio todavía no entrega la evidencia de este turno.</p>
  if (evidence.status === 'processing') return <p className="notice">El servicio está procesando el archivo.</p>
  const final = evidence.snapshots?.final
  return (
    <section className="panel" aria-label="Resultado de la reproducción">
      <h3>Resultado de la reproducción</h3>
      {evidence.status !== 'passed' && (
        <div className="notice warning">
          <p>{evidence.status === 'blocked' ? 'El servicio no pudo completar la comprobación.' : 'La comprobación del servicio falló.'}</p>
          {evidence.reason && <p>{evidence.reason}</p>}
        </div>
      )}
      <Facts
        entries={[
          ['Líneas', evidence.lines?.length ?? final?.rows],
          ['Aceptadas', evidence.accepted ?? final?.accepted],
          ['Duplicadas', evidence.duplicates ?? final?.duplicates],
          ['Rechazadas', evidence.rejected ?? final?.rejected],
        ]}
      />
      {evidence.lines ? <Lines lines={evidence.lines} /> : (
        <p>Este resultado no incluye el detalle por línea. Importa el archivo para consultarlo.</p>
      )}
      {evidence.snapshots && <Cuts noon={evidence.snapshots.noon} final={evidence.snapshots.final} />}
      {evidence.checks && (
        <details>
          <summary>Comprobaciones del servicio</summary>
          <ul>
            {evidence.checks.map(({ name, passed, expected, observed }) => (
              <li key={name}>{`${name}: ${passed ? 'correcta' : 'incorrecta'}, esperaba ${expected} y observó ${observed}`}</li>
            ))}
          </ul>
        </details>
      )}
      {evidence.inputSha256 && <p>Huella SHA-256 del archivo <code>{evidence.inputSha256}</code></p>}
    </section>
  )
}

function Lines({ lines }: { lines: NonNullable<Evidence['lines']> }) {
  const [all, setAll] = useState(false)
  const shown = all ? lines : lines.filter((line) => line.outcome !== 'accepted')
  const { page, pager, restart } = usePages(shown, 'Líneas')
  return (
    <>
      <Field label="Líneas visibles">
        {(field) => (
          <select
            {...field}
            value={all ? 'all' : 'incidents'}
            onChange={(event) => {
              setAll(event.target.value === 'all')
              restart()
            }}
          >
            <option value="incidents">Solo incidencias</option>
            <option value="all">Todas</option>
          </select>
        )}
      </Field>
      {shown.length === 0 ? <p>{all ? 'El archivo no tiene líneas.' : 'Ninguna línea tuvo incidencias.'}</p> : (
        <Table name="Resultado por línea" headings={['Línea', 'Evento', 'Resultado', 'Causa']}>
          {page.map(({ line, eventId, outcome, reason }) => (
            <tr key={line}>
              <td>{line}</td>
              <td>{eventId}</td>
              <td>{lineOutcomes[outcome]}</td>
              <td>{causeWithCode(reason)}</td>
            </tr>
          ))}
        </Table>
      )}
      {pager}
    </>
  )
}

/** The two cuts that the service stored. Changing between them reads nothing and moves nothing. */
function Cuts({ noon, final }: { noon: ReplaySnapshot; final: ReplaySnapshot }) {
  const group = useId()
  const [chosen, setChosen] = useState<'noon' | 'final'>('final')
  const options = [
    { value: 'noon', label: `Mediodía · ${showInstant(noon.simulatedAt)}` },
    { value: 'final', label: `Final · ${showInstant(final.simulatedAt)}` },
  ] as const
  const cut = chosen === 'noon' ? noon : final
  return (
    <>
      <fieldset>
        <legend>Corte</legend>
        {options.map(({ value, label }) => (
          <label key={value} className="choice">
            <input type="radio" name={group} checked={chosen === value} onChange={() => setChosen(value)} />
            {label}
          </label>
        ))}
      </fieldset>
      <section aria-label={`Corte de las ${showInstant(cut.simulatedAt)}`}>
        <Facts
          entries={[
            ['Líneas', cut.rows],
            ['Aceptadas', cut.accepted],
            ['Duplicadas', cut.duplicates],
            ['Rechazadas', cut.rejected],
            ['Identificadores rechazados', cut.rejectedIds.join(', ') || 'Ninguno'],
          ]}
        />
        <Table name="Cola en el corte" headings={['N.º', 'Paciente', 'Categoría']}>
          {cut.queue.map(({ patientId, category, escalated }, index) => (
            <tr key={patientId}>
              <td>{index + 1}</td>
              <td>{patientId}</td>
              <td>{`C${category}${escalated ? ' (escalada)' : ''}`}</td>
            </tr>
          ))}
        </Table>
        <h4 id={`${group}-alerts`}>Alertas de saturación del corte</h4>
        {cut.saturationAlerts.length === 0 ? <p>El corte no tiene alertas de saturación.</p> : (
          <ol aria-labelledby={`${group}-alerts`}>
            {cut.saturationAlerts.map((instant) => <li key={instant}>{showInstant(instant)}</li>)}
          </ol>
        )}
      </section>
    </>
  )
}
