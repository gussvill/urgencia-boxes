# Asignaciones: órdenes, reintentos y conciliación

Este documento describe cómo Urgencia despacha la primera visita elegible, cómo Asignaciones lleva cada orden hasta un box del sistema de camas con un presupuesto de tres envíos, qué ocurre cuando no hay respuesta, cómo se protege un turno cuando camas cae y qué puede hacer una persona con una duda. Las reglas de la cola están en `docs/cola.md` y las del simulador en `docs/beds-simulator.md`.

## Reglas

- Una orden es una operación con clave propia (`operationId`), creada por Urgencia para la primera visita elegible de la cola. El paciente sale de la visita guardada en el servidor; el navegador solo dice qué turno y qué revisión vio.
- Cada orden tiene como máximo tres envíos a camas, siempre con la misma clave y el mismo paciente, y cada uno espera la respuesta completa 3 segundos. El consumo de un envío se guarda antes de enviarlo: un proceso que se detiene puede perder presupuesto, nunca repetirlo. No existe un cuarto envío.
- Sin respuesta dentro del plazo, el resultado es una duda: puede que camas haya reservado un box. Antes de gastar otro envío, Asignaciones lee lo que camas tiene. Una lectura fallida impide reenviar. Tras dos esperas de 250 y 500 ms, la tercera lectura consecutiva fallida deja la orden pendiente y cuenta como agotamiento para el circuito. El contador se guarda en PostgreSQL incluso si el proceso reinicia. Una lectura válida lo reinicia y las consultas nunca consumen envíos. Solo un titular inequívoco de esa clave termina la duda. Una lista vacía, un 404 o una falta de capacidad posterior no la terminan.
- Un 403 o un 503 de camas a un envío no reservó nada y se puede reparar: gasta ese envío, la orden sigue con la misma clave y cuenta para el circuito como un fallo. Solo un rechazo de la propia petición (400, 415, 422 o un 409 distinto de `no_capacity`) es un error definitivo. Lo mismo vale para una devolución o un cambio del simulador: un 403 o un 5xx de camas no cambió nada y Asignaciones responde 503 `beds_unavailable`. Urgencia repite la devolución hasta que camas la acepte, y el cambio del simulador responde ese 503 a la consola, que puede volver a pedirlo.
- Agotados los tres envíos sin titular o las tres lecturas de verificación, la orden queda `pending` con resolución `uncertain`, la visita sigue en la cola pero bloqueada para otra orden y se emite una alerta `pending_box`. La alerta se cierra con la confirmación del box o con el inicio manual de la atención.
- Una falta de capacidad sin duda previa no es una duda: la orden queda `pending` con `no_capacity`, sin alerta, y la visita puede pedir otra orden. Un error definitivo (`permanent_error`) bloquea la visita hasta que una persona registre el inicio de la atención.
- Un box tiene un solo titular vivo. La base de datos lo impide en los dos servicios y Urgencia rechaza un resultado que daría el box a una segunda orden. Si coinciden una atención manual y una reserva para otra visita, en cualquier orden, se emite `box_conflict`. La cola y `GET /api/v1/dispatches/{operationId}` muestran `conflict`. La resolución `confirmed` acredita la reserva en Camas. El box sigue ocupado y la consola lo marca como tal. Al terminar la ocupación, la reserva vuelve a mostrarse como `reserved`.
- Si la visita empieza su atención mientras la orden sigue viva, Asignaciones deja de enviar. Un box confirmado después de que la atención empezara en otro se devuelve a camas una sola vez.
- Una confirmación tardía inequívoca del mismo turno, visita, paciente y operación se reconoce una sola vez, también dos horas después.

## Cierre definitivo

El contrato admite un cierre definitivo por clave (`sealed_absent`) solo si el sistema de camas puede garantizar que esa clave nunca obtendrá un box (descripción de `sealed_absent` en `contracts/beds.openapi.yaml`). El simulador no da esa garantía y no la va a dar, así que en esta entrega:

- `POST /api/v1/simulation` con `sealed_absent` responde 409 `closure_unavailable` sin llamar a Asignaciones, y Asignaciones responde igual en su propia ruta sin llamar a camas.
- `POST /api/v1/control` con `reauthorize` responde 409 `closure_not_proven`. No hay código de reautorización que se pueda activar con configuración.
- Un resultado con resolución `sealed_absent` se rechaza con 409 `result_conflict`.

La rama positiva (cierre probado, permiso de un solo uso y orden nueva con otra clave) queda declarada como no ejercitable. Una duda termina con un titular o con el inicio manual de la atención; nunca con una orden nueva para la misma visita.

## Protección del turno

Cada turno tiene su propio circuito, guardado en la base de Asignaciones con una revisión que solo crece:

- En modo normal se abre con dos órdenes seguidas agotadas por fallos de transporte o errores recuperables. Con la caída simulada (`offline` o `outage`) basta una. Un fallo aislado dentro de una orden, la falta de capacidad y la pausa no cuentan.
- Abierto el circuito no se envía nada y no se admiten despachos (409 `circuit_open`). La primera sonda se admite 30 segundos reales después de la apertura. El proceso que abrió el circuito mide el plazo con el reloj monotónico, así que cambiar la hora del equipo no lo acorta. El vencimiento se guarda: tras un reinicio, o en otra réplica, el plazo se recupera con la hora del equipo y nunca supera 30 segundos, pero una hora adelantada mientras el servicio estaba parado lo acorta.
- Hay una sola sonda por turno entre réplicas, de 3 segundos como máximo y sin reservar nada. Antes del plazo, `reconcile` responde 409 `probe_not_due` con `retryAfterSeconds` redondeado hacia arriba; con otra sonda en curso, 409 `probe_in_progress`; y si el circuito se abrió durante una lectura ordinaria, 409 `circuit_open` sin usar esa lectura. Una sonda que falla responde 503 `probe_failed` y vuelve a esperar 30 segundos. Solo una lectura válida de camas cierra el circuito; cambiar de modo o restaurar la red no lo cierra. La sonda que lo cierra publica una versión nueva del resultado con el circuito cerrado y la entrega a Urgencia antes de responder, sin esperar la vuelta siguiente del trabajador: el `resume` que llega justo después de la respuesta ya encuentra el circuito cerrado. Si Urgencia no la recibe, el trabajador la entrega después como cualquier otro resultado, y una segunda entrega de la misma versión no cambia nada.
- Asignaciones comunica cada cambio del circuito a Urgencia junto con el resultado de una orden del turno. Un aviso atrasado no revierte uno más reciente y una misma revisión con valores distintos es conflicto.
- Resilience4j cuenta la fila de órdenes agotadas contra el umbral del modo y decide si el resultado de la sonda cierra el circuito. Su interruptor vive en memoria y mide la espera con la hora del equipo, así que cada llamada lo reconstruye desde la fila guardada y no conserva nada de él. La espera real, la sonda única y la revisión quedan en el servicio (`RealWait` y `bed_circuit`).

## Pausa, reanudación y controles

- `pause` detiene los despachos nuevos. Una orden ya admitida que se detiene antes del próximo envío queda `processing` con su motivo (`manual_pause`) y no envía hasta un `resume` posterior a la retención.
- `resume` levanta la pausa. Con el circuito abierto no devuelve el permiso a las órdenes retenidas, y un circuito que vuelve a abrirse retira los permisos dados antes.
- `outage` y `restore` cambian el simulador del turno a través de Asignaciones. `restore` no cierra el circuito ni reanuda. Un `outage` sobre un turno ya caído, por otro `outage` o porque `simulation` lo dejó `offline`, no pregunta nada ni cambia el modo guardado: una caída que vino de `simulation` solo la termina `simulation`.
- `reconcile` consulta las dudas por turnos, primero la menos consultada, o hace la sonda si el circuito está abierto. Decide con la orden tal como está bajo el candado del turno. No envía nada ni reanuda a nadie.
- Repetir una acción con la misma `Idempotency-Key` devuelve su primera respuesta; otro contenido con la misma clave da 409 `idempotency_conflict`. En una reproducción toda acción nueva da 409 `replay_read_only`.
- Cada acción actúa sobre el turno activo de la sesión, y su clave es de la sesión: la comparte con los eventos, las importaciones y los escenarios, y la repetición responde lo mismo aunque la sesión ya haya empezado otro turno. Una acción que primero pregunta a Asignaciones (`outage`, `restore`, `reconcile`, `simulation`) guarda su respuesta en el turno por el que preguntó, aunque entretanto la sesión haya cambiado de turno.

## Rutas

| Ruta | Servicio | Respuesta |
| --- | --- | --- |
| `POST /api/v1/dispatches` | Urgencia | 202 con `operationId`; 409 `stale_dispatch`, `run_paused`, `circuit_open` o `no_eligible_visit` sin efectos |
| `GET /api/v1/dispatches/{operationId}` | Urgencia | La orden del turno de la sesión (`Dispatch`); 404 para una orden ajena o desconocida |
| `POST /api/v1/control` | Urgencia | `pause`, `resume`, `outage`, `restore`, `reconcile` y `reauthorize` |
| `POST /api/v1/simulation` | Urgencia | Cambia el simulador del turno a través de Asignaciones |
| `GET /internal/v1/operations/{operationId}/eligibility?runId=` | Urgencia, privada | Si Asignaciones puede enviar esa orden ahora |
| `POST /internal/v1/operations/{operationId}/results` | Urgencia, privada | 204 al aplicar o repetir un resultado; 409 si no encaja |
| `POST /internal/v1/assignments` | Asignaciones, privada | Admite una orden con la misma clave como `Idempotency-Key` |
| `GET /internal/v1/assignments/{operationId}` | Asignaciones, privada | El estado de una orden |
| `POST /internal/v1/assignments/{operationId}/reconcile` | Asignaciones, privada | Lee camas para una orden o hace la sonda del circuito |
| `POST /internal/v1/assignments/{operationId}/release` | Asignaciones, privada | Devuelve el box de su titular |
| `POST /internal/v1/simulation` | Asignaciones, privada | Cambia el simulador de un turno |

Las escrituras públicas comprueban, en este orden, sesión (401 `session_required`), tipo de contenido (415), clave de idempotencia (400), tamaño (413 sobre 16 KiB), forma del JSON (400 `malformed_body`) y campos del contrato (422 `invalid_request`). Las rutas privadas exigen la credencial del servicio antes de resolver la ruta (403). Un fallo de la base responde 503 `storage_unavailable` sin detalle, y el registro guarda solo el tipo de la excepción.

## Entrega entre servicios

Urgencia guarda la orden y su clave antes de enviarla. Un ciclo propio (`OrderRelay`) envía cada orden que Asignaciones aún no conoce y cada devolución pendiente hasta recibir respuesta, siempre con la misma clave, esperando 1, 2 y luego 5 segundos entre silencios. Asignaciones, a su vez, guarda cada resultado antes de comunicarlo y lo reintenta hasta que Urgencia confirma la recepción. Un resultado repetido o más antiguo no cambia nada; uno con el mismo número y otro contenido da 409.

Cada vuelta del ciclo lee hasta 256 órdenes, las más antiguas primero, y envía ocho a la vez; con las ocho en curso espera la primera respuesta en lugar de la vuelta siguiente. Si Asignaciones rechaza la orden o la devolución por la propia petición (400, 409, 413, 415 o 422), repetirla daría la misma respuesta: la orden conserva su estado, guarda el código del rechazo y sale del ciclo, y el registro anota `order_refused` con el estado HTTP y el código. Vuelve al ciclo solo cuando algo la cambia, por ejemplo un resultado que Asignaciones comunique igualmente. Cualquier otra respuesta (401, 403, 404, 429 o 5xx) o un silencio no dice nada de la orden y se repite.

La dirección de Asignaciones sale de `ASSIGNMENTS_BASE_URL` y su credencial del secreto `service.assignments-token`. Sin dirección no sale nada: las órdenes esperan en `transport_pending` y los controles que necesitan a Asignaciones responden 503 `assignments_unavailable`. Una dirección mal formada impide el arranque.

Asignaciones encuentra a Urgencia y a camas con `URGENCY_BASE_URL` y `BEDS_BASE_URL`, y usa las credenciales de los secretos `service.app-token` y `service.beds-token`. `BEDS_SCOPE` (`shared` o `isolated`) dice si camas es el perfil compartido, el único que tiene las extensiones internas (devolución y cambio del simulador) y sirve los turnos de sesión. `BEDS_INTERFACE` (propiedad `beds.interface`) elige cómo se lee una duda: `official`, el valor por defecto, lee la lista completa de `GET /estado` del paquete oficial; `extension` lee la clave con `GET /internal/v1/reservations/{operationId}` y exige `BEDS_SCOPE=shared`. Los envíos usan siempre `POST /asignar`. Otro valor en cualquiera de las dos variables, o `extension` con `BEDS_SCOPE=isolated`, impide el arranque. `compose.yaml` pasa `BEDS_SCOPE=shared` y `BEDS_INTERFACE`, con `official` si no se define.

## Almacenamiento

En Urgencia, `V5__orders_of_a_run.sql` crea `run_control` (pausa, modo y circuito del turno), `bed_order`, `order_transition`, `order_activity` y `box_conflict`. Los índices únicos impiden una segunda orden viva por visita y un segundo titular por box. En Asignaciones, `V2__operations_and_protection.sql` crea `bed_circuit`, `bed_operation`, `bed_attempt` y `bed_notice`; impide un cuarto intento y un segundo titular. En los dos servicios cada decisión lee bajo el candado de la fila del turno todo lo que permite o detiene un envío, y ninguna llamada a otro servicio ocurre dentro de una transacción.

## Pruebas

```sh
./gradlew assignmentTest recoveryTest
```

`assignmentTest` ejecuta las clases con la etiqueta `assignment` de `app` y `assignments` con almacenes en memoria y servidores HTTP locales. `recoveryTest` ejecuta las clases con la etiqueta `recovery` de `app`, `assignments` y `beds` sobre PostgreSQL: repite los escenarios, prueba carreras reales, reinicia los servicios sobre las filas guardadas y, en camas, lista los turnos guardados con el reloj de la base (`PostgresRunStoreTest`). Ninguna de las dos forma parte de `test`; `assignmentTest` cuenta para la cobertura y `recoveryTest`, que necesita Docker, no.

Los contratos se comprueban contra las respuestas, dentro de `test`: `AssignmentsContractTest` recorre las cinco rutas de Asignaciones y `OrderRoutesContractTest` las seis de órdenes de Urgencia, provocan cada código que pueden responder (credencial o sesión, tipo, tamaño, cuerpo, conflicto, ausencia, base caída y, en Asignaciones, servicio vecino caído) y exigen que las rutas privadas declaren en `contracts/assignments.openapi.yaml` y `contracts/urgencia.openapi.yaml` exactamente los códigos que responden, y que ninguna respuesta pública quede sin declarar.

Las pruebas se identifican por escenario con el prefijo `scnNNN_` del nombre del método:

- SCN-005 (CA5): `scn005_*` en `AssignmentScenariosTest`, `OrderScenariosTest`, `PostgresServiceTest` y `PostgresOrdersTest` (dos fallos y un éxito, una reserva, métricas e historial una vez).
- SCN-006 (CA6): `scn006_*` en `OrderScenariosTest` (orden agotada, visita en la cola y una alerta).
- SCN-009: `scn009_*` en `RecoveryScenariosTest` (un resultado no entregado sobrevive al reinicio).
- SCN-011 (D1): `scn011_*` en `OrderScenariosTest` (dos horas de caída mueven el reloj y conservan la duda y su alerta).
- SCN-022 (B3): `scn022_*` en `AssignmentScenariosTest`, `HttpGatewaysTest` y `OrderScenariosTest` (respuesta tardía, límite de 3 segundos incluido, la duda termina solo con un titular).
- SCN-023 (B4): `scn023_*` en `AssignmentScenariosTest`, `OrdersApiTest`, `OrderScenariosTest`, `PostgresAssignmentsTest` y `PostgresOrdersTest` (un titular por box, también con dos respuestas simultáneas que nombran el mismo box, en memoria y en PostgreSQL; pestañas desactualizadas y simultáneas).
- SCN-024 (B5): `scn024_*` en `AssignmentScenariosTest`, `OrderScenariosTest` y `OrdersApiTest` (atención iniciada, sin más envíos, box devuelto una vez).
- SCN-025 (B6): `scn025_*` en `RecoveryScenariosTest`, `PostgresAssignmentsTest` y `PostgresOrdersTest` (parada en el primer y en el tercer intento, sin cuarto envío).
- SCN-026 (B7): `scn026_*` en `AssignmentScenariosTest`, `OrderScenariosTest` y `PostgresServiceTest` (las ocho secuencias de tres fallos de `b7-triples.csv`).
- SCN-027 (D1): `scn027_*` en `RecoveryScenariosTest`, `AssignmentScenariosTest`, `AssignmentsApiTest`, `HttpGatewaysTest` y `OrderScenariosTest` (dos horas después, sin cierre definitivo nunca hay otra orden).
- SCN-028 (D2): `scn028_*` en `AssignmentScenariosTest` y `OrderScenariosTest` (falta de capacidad tras un envío vencido conserva la duda).
- SCN-035 (X2b): `scn035_*` en `PostgresOrdersTest` (pausa y despacho simultáneos).
- SCN-036 (CB1): `scn036_*` en `CircuitBreakerTest`, `RecoveryScenariosTest`, `AssignmentsApiTest`, `HttpGatewaysTest` y `OrderScenariosTest` (aperturas, plazo de 30 segundos reales, sonda única, reinicio, cierre entregado antes de la respuesta de la sonda y, en Urgencia, `resume` y cola de CA6 tras ese cierre).

## Límites conocidos

- La rama positiva del cierre definitivo no se puede ejercitar (ver «Cierre definitivo»).
- Con el perfil oficial, Asignaciones solo puede leer la lista completa de camas: una lista vacía no acredita ausencia y una lista ambigua no confirma a nadie. La lectura por clave solo existe en la extensión privada y tampoco termina una duda sin titular.
- Tras un 403 o un 503 de camas el envío siguiente sale sin pausa: una falla que dure unos milisegundos puede gastar los tres envíos seguidos y dejar la orden `pending` con `uncertain` y su alerta. Es el presupuesto de tres envíos; desde ahí la orden solo sigue con una confirmación tardía de un envío anterior o con el inicio manual de la atención.
- En el perfil aislado camas no tiene extensiones: una devolución responde 409 `not_holder` aunque la orden sea la titular, y Urgencia la saca del ciclo como un rechazo (`order_refused`).
- La lectura de 256 órdenes solo libera las que Asignaciones rechaza por la propia petición. Con 401, 403, 404, 429 o 5xx persistentes (por ejemplo, una credencial mal configurada) las más antiguas ocupan la lectura y las nuevas no salen hasta que se corrija.
- Una orden que Asignaciones rechazó para siempre sigue en `transport_pending`: el contrato no tiene un estado para ese rechazo, así que la vista del despacho no lo muestra y solo queda en el registro y en la fila guardada.
- El nombre del box de una alerta `box_conflict` se publica saneado: los caracteres fuera de `A-Z`, `a-z`, `0-9`, `_` y `-` se cambian por `_` y se corta en 128.
- Las rutas de las órdenes se prueban por HTTP con la capa de sesiones real (`OrdersHttpTest`): cookie, token CSRF, turno activo y clave de la sesión. Asignaciones es ahí un doble, y que camas sirva el turno de una sesión se prueba en camas (`BedsSessionRunTest`). Con los tres servicios levantados a la vez, las órdenes las recorre `e2eTest` desde la consola: CA5, CA6, una sola solicitud de box y la caída de dos horas con su conciliación (`docs/operacion.md`, «Pruebas»).
