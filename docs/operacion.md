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
| jornada | El archivo del día que entrega el despliegue | 311 filas, 25 visitas esperando al mediodía y 11 avisos de saturación; sin archivo, bloqueado con el motivo `Falta el archivo de jornada.` |

Los valores esperados están escritos como literales en `CaseEvidence` y se comparan con lo que muestran la cola, los avisos y el historial del turno. No se copian de lo observado.

### Los casos que piden un box

CA5 y CA6 abren el turno, y después de confirmar esa transacción piden a Camas el modo del simulador, para el turno del caso y nunca para el que otra pestaña haya hecho activo, y piden el box de la primera visita. Las dos llamadas usan claves derivadas del `runId` (`<runId>-mode` y `<runId>-dispatch`), así que repetir la petición no las repite.

La ruta responde `202` solo cuando el pedido quedó registrado. Mientras no lo esté responde `503 assignments_unavailable`, y eso pasa si Camas no confirma el modo, si el despacho se rechaza con un `409` (la pausa, la protección abierta o una revisión desactualizada) y si otra pestaña hizo activo otro turno antes de terminar. El turno ya está abierto y sigue siendo el de la persona, pero sin pedido, así que su evidencia es `processing`. La consola trata el `503` como una acción incierta. Como el turno del caso ya es el activo, la consulta previa lo ve como un turno distinto del que se muestra y lo dice, y aun así «Reenviar la misma acción» sigue disponible: repetir la petición con la misma clave devuelve el mismo turno, no abre otro y sigue desde el paso que no terminó, sin repetir el que sí terminó. Cuando el pedido queda registrado, la ejecución aparece en «Ejecuciones de esta pestaña». «Ver el turno activo» sigue detenido mientras la acción no tenga resultado. Si el turno del caso ya no es el activo, el pedido no se hace en ningún otro turno y la respuesta sigue siendo `503`: la persona da la acción por terminada y ejecuta el caso otra vez.

La evidencia de estos dos casos es `processing` mientras la orden no tiene un desenlace (`reserved`, `pending`, `no_capacity` o `conflict`). Con un desenlace que no es el del caso, el resultado es `failed` con un motivo, nunca `passed`.

### La jornada

El paquete de la jornada oficial no está en el repositorio ni en la imagen. El despliegue entrega el archivo del día con la propiedad `urgency.jornada.file` (`URGENCY_JORNADA_FILE`): un archivo regular de hasta 2 MiB que el servicio lee al abrir el caso. Con él, el caso reproduce el día en un turno `replay` con el mismo proceso y los mismos cortes de una importación (`EventProcessor.replay` con origen `case`), y su evidencia trae `inputSha256`, los cortes `noon` y `final` y la cola, los avisos y el historial de la última revisión. Las tres comprobaciones visibles cuentan 311 filas, 25 visitas al mediodía y 11 saturaciones. Para aprobar, además deben coincidir la huella SHA-256 del archivo original, todos los registros, el recuento y los identificadores de rechazos al mediodía, las 25 posiciones en orden y las horas de saturación en los dos cortes y en los avisos. Un motivo explica las diferencias aunque coincidan los tres totales.

`CaseEvidence` guarda huellas de las listas de `ejemplos_aceptacion.json` en orden. Se unen con coma y se codifican en UTF-8 sin salto final. Cada posición usa `paciente_id|categoria_efectiva|escalada` con booleano en minúsculas. Los rechazos usan sus identificadores y los avisos usan la hora local ISO con segundos y desplazamiento. Cambiar incluso los finales de línea del JSONL cambia su huella. La importación libre sigue admitiendo archivos de prueba. Con otro archivo el resultado es `failed` con lo observado. Sin archivo, o con uno que no es un día de eventos, el caso abre un turno `replay` vacío y su evidencia es `blocked` con el motivo. El turno es de solo lectura (`409 replay_read_only` para cualquier acción). Un bloqueo no acredita el caso: no lleva comprobaciones.

## La evidencia de un caso

`GET /api/v1/runs/{runId}/evidence` la devuelve con el mismo recorrido que la de una importación. `SessionApi` pregunta a cada servicio que guarda evidencia (`ReplayService` y `CaseService`) y devuelve la primera respuesta que no es nula; un turno que no es una importación ni un caso sigue devolviendo solo su identidad.

La migración V7 añade `case_run.evidence`. Los casos en vivo guardan la cola, los avisos y el historial de la primera revisión terminal en la transacción que completa el guion o recibe el resultado de Asignaciones. Una duda no es el desenlace de CA5: se muestra como `failed` sin guardarla, porque una confirmación tardía todavía la termina. Si otra persona llega antes del desenlace, el turno deja de ser el del caso y hay que ejecutarlo otra vez. Una consulta posterior devuelve ese documento incluso si la atención ya comenzó o llegó otra persona. La cola actual tiene su propia revisión. Las ejecuciones anteriores a V7 sin evidencia guardada siguen usando las vistas disponibles. Si cambian durante la lectura se intenta hasta tres veces. La simulación no puede reconstruir una revisión anterior perdida.

Una evidencia `passed` lleva exactamente las comprobaciones del contrato del caso y, además, el cumplimiento de su forma (cuatro posiciones y tres avisos `overdue` en CA1 y CA2, por ejemplo). Si una comprobación o la forma falla, el estado es `failed` y lleva un motivo.

## La consola

Tres partes de la consola operan lo anterior: «Solicitudes» y «Recuperación», en Boxes, y «Casos», en Escenarios. Ninguna calcula un resultado: muestran lo que responde el servicio, y cada acción lleva su propia clave de idempotencia, como las demás (`docs/consola.md`).

### Solicitudes

- **Simulador.** Un selector con Normal, Éxito, «Falla dos veces y luego responde», «Sin conexión», «Respuesta perdida» y «Sin capacidad», y el botón «Aplicar el modo» (`POST /api/v1/simulation`). El modo vale para el turno activo y no pide ningún box. La ausencia definitiva (`sealed_absent`) no se ofrece. Si se pierde la respuesta, la consulta compara el modo de la cola con el pedido.
- **Siguiente box.** «Solicitar el siguiente box» envía `POST /api/v1/dispatches` con el turno y la revisión que la persona ve. Mientras la acción no tiene resultado, otro clic no envía nada. El botón queda detenido, con su razón, si los despachos están en pausa, si la protección de camas está abierta, si el turno es una reproducción o si ninguna visita es elegible. Si el servicio rechaza la solicitud por desactualizada (`409 stale_dispatch`), la consola vuelve a leer la cola y no reserva nada. «Llamar ahora», en la Cola, hace la misma solicitud para la visita que nombra y se detiene por las mismas razones; si ninguna visita es elegible, no muestra el botón.
- **Solicitudes de box.** Una tabla con la solicitud, la visita, los intentos, la respuesta, el titular o el pendiente y el aviso. Cada solicitud se lee con `GET /api/v1/dispatches/{operationId}`, solo mientras la tabla está a la vista y cada vez que cambia la revisión. Sin lectura, la fila usa lo que dice la cola y lo marca. Una reserva confirmada muestra el box y la visita titular; una solicitud en curso, que todavía no hay titular; una duda, la visita pendiente con su aviso `pending_box`; y una capacidad agotada, que no prueba que no exista una reserva anterior ni una caída general.
- **Anuncios.** Una reserva confirmada se anuncia una vez, cuando la visita recibe su box; una duda no se anuncia como reserva.

### Recuperación

- **Indicadores.** La caída simulada de Camas, la pausa de los despachos y la protección de camas son tres indicadores con su propio texto, y las solicitudes con retención o duda se listan con el motivo de cada una. Ninguno depende del color.
- **Acciones.** Activar la caída, pausar, restaurar el servicio, conciliar y reanudar usan `POST /api/v1/control`. Restaurar solo termina la caída que activó «Activar la caída»: si Camas está sin conexión por el modo del simulador (la caída de CA6 o «Sin conexión» elegido en «Solicitudes»), no cambia nada. Por eso la consola compara lo que la página veía al enviar con la cola que lee después, y no anuncia un restablecimiento que no ocurrió: dice que Camas sigue sin conexión y remite a «Solicitudes» para cambiar el modo; sin caída que terminar, lo dice; y si no puede leer la cola, no afirma nada del estado de Camas. Restaurar tampoco cierra la protección ni levanta la pausa; conciliar no reanuda; reanudar pide una confirmación propia, devuelve el foco a su botón y no envía ninguna orden.
- **Sonda.** `409 probe_not_due` dice cuánto esperar y que no se consultó nada. `503 probe_failed` es un resultado: la protección sigue abierta y la siguiente conciliación es una acción nueva, con otra clave.
- **Respuesta perdida.** La consulta compara la pausa, la protección y la caída con lo que la página vio al enviar. Si algo cambió, ofrece dar la acción por terminada; si no, ofrece reenviarla con la misma clave.

### Casos

- **Ejecución.** Se elige uno de CA1 a CA6, R7 o la jornada, con su entrada a la vista, y «Ejecutar el caso elegido» pide confirmación antes de enviar `POST /api/v1/cases/{caseId}`. El turno del caso pasa a ser el activo; el anterior queda como estaba.
- **Evidencia.** Cada ejecución muestra el caso, el turno, la revisión, el resultado (aprobado, no aprobado, en proceso o bloqueado), la entrada, la tabla de lo esperado y lo observado, las diferencias, la cola y los avisos de ese turno. Se lee con `GET /api/v1/runs/{runId}/evidence`, se vuelve a leer cuando cambia la revisión del turno activo y a petición. Un caso bloqueado muestra su motivo y nunca se cuenta como aprobado.
- **Repetición.** Repetir un caso abre otro turno. La pestaña recuerda sus ejecuciones (hasta 50, en `sessionStorage` y también en la memoria de la página, así que un navegador que no deja guardar no las quita de la lista mientras la página siga abierta; si se recarga sin almacenamiento, la lista queda vacía) para volver a leer una anterior con la evidencia que el servicio guardó, sin mezclar visitas, recuentos ni resultados.
- **Comparación y exportación.** «Comparar ejecuciones» lee la evidencia de cada una y muestra su resultado, las comprobaciones correctas y las diferencias. «Exportar la evidencia» descarga un JSON con el caso, el número de ejecución, la entrada y la evidencia tal como la dio el servicio; no lleva claves de sesión ni credenciales.

## Pruebas

- `CaseRunAcceptanceTest` (suite `acceptanceTest`) ejecuta cada caso sobre almacenes en memoria y valida cada documento contra el contrato.
- `CaseSessionHttpTest` (suite `sessionTest`) llama a la ruta por HTTP con varias sesiones: rechazos, repetición de clave, aislamiento de la evidencia entre sesiones y cuota de turnos.
- `w5_boxes`, `w6_recovery` y `w7_cases` (suite `componentTest`, en `web/tests/component`) operan las tres partes contra un servicio simulado en la frontera HTTP, y `dispatch` y `cases` (en `web/tests`) prueban sus funciones de apoyo.
- `qa/e2e/console.test.mjs` (suite `e2eTest`) opera las tres partes en un navegador contra el producto levantado: CA1 a CA4 y R7 desde Casos, CA5 y CA6 contra el simulador de Camas, tres clics sobre una sola solicitud de box y el recorrido de la caída, la pausa, las dos horas, la restauración, la conciliación y la reanudación. Dos recorridos de SCN-010, uno solo con teclado y otro con toques a 320 px, repiten ese recorrido con eventos y reloj y ejecutan CA1 a CA6 desde la consola.

## Límites declarados

- La rama positiva de D1 (cierre `sealed_absent`, `reauthorize`, autorización de un solo uso) no se prueba ni se ofrece, por decisión del propietario. Camas no la implementa: URG-005 responde `409 closure_unavailable` y `409 closure_not_proven`.
- CA5 y CA6 se prueban en Kotlin con un doble de Asignaciones que contesta lo que dice la prueba, y de punta a punta en `e2eTest` con el simulador de Camas. En el modo normal el simulador sortea sus fallos, así que una solicitud puede necesitar más de un intento: la prueba de punta a punta fija el modo «Éxito» cuando cuenta intentos.
- Ningún archivo del paquete oficial de la jornada ni su ruta entra al repositorio: el despliegue entrega el archivo del día y la suite Newman lo monta solo cuando la medición lo entrega. Las demás pruebas que lo usan leen sus dos archivos de `URGENCY_OFFICIAL_EVENTS` y `URGENCY_OFFICIAL_EXAMPLES`: las de Kotlin se omiten si faltan, y `e2eTest`, que reproduce ese día en la consola y comprueba el corte del mediodía y las alertas del final, falla.
- La consola no ofrece el cierre definitivo, la ausencia definitiva ni la reautorización, aunque el contrato las nombre.
- El contrato no permite indicar el turno al que va el modo del simulador ni el control de despachos, así que llegan al turno activo del servicio. Si otra pestaña lo cambió, la consola lo avisa al leer después del envío, pero no lo evita.
- Si se pierde la respuesta de un caso y la persona ve después el turno activo con «Ver el turno activo», esa ejecución no entra en la lista de la pestaña, porque la pestaña no sabe qué caso abrió ese turno. Su evidencia sigue en el servicio.
- Las solicitudes de box se leen una por una, y solo mientras «Solicitudes» está a la vista.
