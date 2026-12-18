# Operación de la consola: casos, reservas y recuperación

Este documento describe lo que hace el código de WEB-002. La consola y sus pantallas están en `docs/consola.md`; las órdenes de box, en `docs/asignaciones.md`.

## Los casos (`POST /api/v1/cases/{caseId}`)

La ruta la sirve `CaseApi` y la lógica está en `CaseService`. Cada llamada abre un turno nuevo para la sesión, lo deja como turno activo y devuelve `202` con su `runId`. El turno anterior no se toca: sus visitas, su reloj y sus contadores quedan como estaban.

El orden de las comprobaciones es el de las demás rutas de escritura: sesión (`401`), tipo de contenido (`415`), clave de idempotencia (`400`), tamaño (`413`), cuerpo (`400`), forma (`422`, el cuerpo debe ser `{}`) y caso (`404 not_found` si el nombre no es uno de CA1 a CA6, R7 o jornada). La cuota de turnos por sesión responde `429 run_quota`.

La misma clave con el mismo caso devuelve el mismo turno y no abre otro. La misma clave con otro caso responde `409 idempotency_conflict`.

La apertura del turno, sus eventos y la respuesta guardada bajo la clave van en una sola transacción. El turno de cada caso se registra en la tabla `case_run` (migración `V6__case_runs.sql`), y el evento de `EventProcessor.seed` admite los resultados que el guion del caso espera (`CaseScripts`).

| Caso | Qué carga el guion | Resultado esperado |
| --- | --- | --- |
| CA1 | Cuatro visitas a las 11:05 (la cola aislada) | Orden PAC-103, PAC-104, PAC-101, PAC-102 y categorías 2, 3, 3, 4 |
| CA2 | El mismo guion | PAC-104 sube de C4 a C3 tras 14 700 s, con su motivo |
| CA3 | Una visita y su triage repetido | Un duplicado, una visita, dos transiciones, un aviso `overdue` |
| CA4 | Una llegada y un alta sin triage | Un rechazo, una visita esperando triage, una transición |
| CA5 | Una visita C2 y el modo `fail_twice` | Tres intentos, dos reintentos, una clave, una reserva, sin aviso de pendiente |
| CA6 | La misma visita y el modo `offline` | Tres intentos, dos reintentos, una clave, sin reserva, un aviso, estado `pending` y resolución `uncertain` |
| R7 | Cinco C3 y el reloj en 11:55 | Avisos de saturación a las 10:55 y 11:55 |
| jornada | Nada | Bloqueado con el motivo `Falta el archivo de jornada.` |

Los valores esperados están escritos como literales en `CaseEvidence` y se comparan con lo que muestran la cola, los avisos y el historial del turno. No se copian de lo observado.

### Los casos que piden un box

CA5 y CA6 abren el turno, y después de confirmar esa transacción piden a Camas el modo del simulador y piden el box de la primera visita. Las dos llamadas usan claves derivadas del `runId` (`<runId>-mode` y `<runId>-dispatch`), así que repetir la petición no las repite. No se piden si otra pestaña ya hizo activo otro turno. Si Camas no confirma el modo, no se pide el box y la evidencia queda en `processing`; repetir la petición con la misma clave lo reintenta.

La evidencia de estos dos casos es `processing` mientras la orden no tiene un desenlace (`reserved`, `pending`, `no_capacity` o `conflict`). Con un desenlace que no es el del caso, el resultado es `failed` con un motivo, nunca `passed`.

### La jornada

El paquete de la jornada oficial no está en el repositorio. El caso abre un turno `replay` vacío, que es de solo lectura (`409 replay_read_only` para cualquier acción), y su evidencia es `blocked` con el motivo. Un bloqueo no acredita el caso: no lleva comprobaciones. La rama positiva no está implementada.

## La evidencia de un caso

`GET /api/v1/runs/{runId}/evidence` la devuelve con el mismo recorrido que la de una importación. `SessionApi` pregunta a cada servicio que guarda evidencia (`ReplayService` y `CaseService`) y devuelve la primera respuesta que no es nula; un turno que no es una importación ni un caso sigue devolviendo solo su identidad.

La cola, los avisos y el historial se leen por separado y deben tener la misma revisión. Si el turno cambia durante la lectura se vuelve a leer hasta tres veces; si no se estabiliza, la evidencia es `processing`.

Una evidencia `passed` lleva exactamente las comprobaciones del contrato del caso y, además, el cumplimiento de su forma (cuatro posiciones y tres avisos `overdue` en CA1 y CA2, por ejemplo). Si una comprobación o la forma falla, el estado es `failed` y lleva un motivo.

## Pruebas

- `CaseRunAcceptanceTest` (suite `acceptanceTest`) ejecuta cada caso sobre almacenes en memoria y valida cada documento contra el contrato.
- `CaseSessionHttpTest` (suite `sessionTest`) llama a la ruta por HTTP con varias sesiones: rechazos, repetición de clave, aislamiento de la evidencia entre sesiones y cuota de turnos.

## Límites declarados

- La rama positiva de D1 (cierre `sealed_absent`, `reauthorize`, autorización de un solo uso) no se prueba ni se ofrece, por decisión del propietario. Camas no la implementa: URG-005 responde `409 closure_unavailable` y `409 closure_not_proven`.
- CA5 y CA6 se prueban con un doble de Asignaciones que contesta lo que dice la prueba; la ejecución contra el simulador real de camas es la del e2e de la consola.
- El paquete oficial de la jornada no se usa: ningún archivo suyo ni su ruta entra al repositorio.
