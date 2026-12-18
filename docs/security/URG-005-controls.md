# URG-005 · Órdenes de box, reintentos, conciliación y protección del turno

Alcance: las rutas de órdenes de `app` (`/api/v1/dispatches`, `/api/v1/control`, `/api/v1/simulation` y las
privadas `/internal/v1/operations/**`), el servicio `assignments` completo y el turno de sesión en el perfil
compartido de `beds`. Las amenazas son THR-002 (una orden enviada dos veces o un box con dos titulares) y THR-003
(una duda que se da por cerrada sin prueba). Las pruebas viven en dos suites:

- **`assignmentTest`**: clases con la etiqueta `assignment` de `app` y `assignments`, con almacenes en memoria,
  servidores HTTP locales y relojes controlados. Cuenta para la cobertura.
- **`recoveryTest`**: clases con la etiqueta `recovery`, sobre PostgreSQL: carreras reales, reinicios del servicio
  sobre las filas guardadas y restricciones de la base. En camas, `PostgresRunStoreTest` lista los turnos guardados
  con el reloj de la base.

`BedsSessionRunTest` vive en el módulo `beds` y se ejecuta con `bedsContractTest`. `AssignmentsContractTest` y
`OrderRoutesContractTest` se ejecutan con `test` y comprueban que los contratos declaran los códigos que responden
las rutas de órdenes.

## Envíos

| ID | Qué | Dónde | Cómo se prueba |
|---|---|---|---|
| E1 | Una orden tiene como máximo tres envíos, con la misma clave y el mismo paciente; cada consumo se guarda antes de enviar, así que una parada puede perder presupuesto pero nunca repetirlo | `Assignments`, `bed_attempt` con clave primaria por ordinal y `CHECK` de 1 a 3 | las ocho secuencias B7; paradas en el primer y en el tercer intento; la base rechaza un intento repetido o un cuarto |
| E2 | Un solo trabajador decide sobre una orden: un arrendamiento con época, releído bajo el candado del turno; quien lo perdió ya no decide | `Assignments`, `AssignmentWorker` | varios trabajadores con un presupuesto; respuesta que llega después del arrendamiento |
| E3 | Un box tiene un solo titular vivo, también entre servicios | `Assignments.free` bajo el candado del turno, índices únicos `bed_operation_holder` y de `bed_order`, `OrderService.free` | dos respuestas simultáneas que nombran el mismo box, en memoria y en PostgreSQL (`scn023_b4_twoAnswersThatNameTheSameBoxAtOnceLeaveOneHolder`): un titular y la otra orden en duda sin box; un box ya tomado que camas vuelve a nombrar; dos resultados para un box en PostgreSQL |
| E4 | Una pestaña que no vio la última revisión no despacha; la misma clave devuelve la misma orden, también después de que la sesión empiece otro turno, y una clave que la sesión ya usó para otra cosa da 409 | `OrderService.dispatch`, `OrderService.attempt`, `session_action` | ocho pestañas a la vez: un 202 y siete 409; la misma petición ocho veces: el mismo cuerpo; la clave repetida tras un turno nuevo y la de un evento |
| E5 | El paciente de una orden sale de la visita guardada, nunca del navegador | `OrderService.dispatch`, `OrdersApi` | un cuerpo con `visitId` o campos de más da 422 |
| E6 | La pausa y el circuito abierto impiden despachar; una orden retenida no envía sin un `resume` posterior a la retención | `OrderService`, `eligibility` | pausa y despacho simultáneos; resume con circuito abierto; reapertura que retira permisos |
| E7 | Una orden o una devolución que Asignaciones rechaza por la propia petición sale del ciclo de entrega sin cambiar de estado, así que no ocupa para siempre un lugar en la lectura de 256 | `OrderService.tell`, columna `refusal` de `bed_order` | 257 órdenes rechazadas antes de una válida, en memoria (`OrderRelayTest`) y en PostgreSQL (`PostgresOrdersTest`); respuestas que no hablan de la orden se repiten |

## Dudas y cierre

| ID | Qué | Dónde | Cómo se prueba |
|---|---|---|---|
| D1 | Una duda termina solo con un titular inequívoco de esa clave o con el inicio manual de la atención. Antes de otro envío de una duda, Asignaciones lee camas; una lectura que falla no cuenta y no se envía nada hasta que una responda | `Assignments.holder`, `Assignments.verify`, `OrderResult.follows` | lista vacía, lista ambigua, 404 de la extensión y falta de capacidad conservan la duda; lecturas fallidas antes de un envío: ningún envío hasta leer, sin cuarto envío ni otro titular |
| D2 | Nadie puede cerrar una clave para siempre: `sealed_absent` da 409 en Urgencia y en Asignaciones sin llamar a camas, `reauthorize` da 409 `closure_not_proven` y un resultado con esa resolución da 409 | `OrderService`, `AssignmentsApi`, `OrdersApi` | `scn027_*` en las dos suites; no hay configuración que lo active |
| D3 | Una confirmación tardía se reconoce una sola vez, también dos horas después | `Assignments`, `OrderService.apply` | `scn027_d1_*`, resultado repetido seis veces en PostgreSQL |

La rama positiva del cierre definitivo (`plan/contratos/beds.openapi.yaml`, líneas 24 a 27, y
`plan/02-CONTRATOS-SEGURIDAD.md`, línea 37) no se puede ejercitar: el simulador no da la garantía que exige.

## Protección del turno

| ID | Qué | Dónde | Cómo se prueba |
|---|---|---|---|
| P1 | El circuito es por turno y se guarda con una revisión que solo crece; se abre con dos órdenes agotadas seguidas, o con una en caída. Un 403 o un 503 de camas a un envío es un fallo reparable: gasta ese envío y cuenta para el circuito. Un 403 o un 5xx a una devolución o a un cambio del simulador tampoco es un rechazo: Asignaciones responde 503 `beds_unavailable` y la devolución se repite | `Resilience4jCircuitBreaker` (Resilience4j cuenta la fila y decide el cierre), `bed_circuit`, `HttpBeds.assign`, `HttpBeds.command` | `scn036_*` de `CircuitBreakerTest` y `RecoveryScenariosTest`; un camas que responde 403 a los tres envíos; `HttpGatewaysTest` con 403 y 503 a las órdenes de camas |
| P2 | La sonda espera 30 segundos reales. El proceso que abrió el circuito los mide con el reloj monotónico, así que cambiar la hora del equipo no los acorta. Tras un reinicio, o en otra réplica, el plazo sale del vencimiento guardado y de la hora del equipo en ese momento: nunca supera 30 segundos, pero una hora adelantada mientras el servicio estaba parado, o una réplica con la hora adelantada, lo acorta | `RealWait`, fuera de Resilience4j | reloj de pared adelantado dentro del mismo proceso; reinicio con el vencimiento guardado |
| P3 | Una sola sonda por turno entre réplicas, sin reservar nada. `reconcile` decide con la orden leída bajo el candado del turno; si el circuito se abrió durante una lectura ordinaria responde 409 `circuit_open`, y `probe_in_progress` solo con una sonda en curso | `bed_circuit` bajo candado, `Assignments.reconcile` | una segunda sonda mientras la primera sigue, también desde otra instancia; sonda abandonada que se recupera; un envío que termina mientras `reconcile` espera el candado; un circuito que se abre durante la lectura |

## Fronteras

| ID | Qué | Dónde | Cómo se prueba |
|---|---|---|---|
| F1 | Las rutas públicas exigen la sesión y actúan solo sobre su turno activo; una orden ajena, de un turno anterior o desconocida da 404, y una sesión sin turno da 401 | `OrdersApi`, `SessionRunScope`, `OrderService.attempt` | `OrdersHttpTest` con la capa de sesiones real; `OrdersApiTest` y `OrderScenariosTest` |
| F2 | Las rutas privadas exigen la credencial de su servicio antes de resolver la ruta | `ServiceCredentialFilter` (SEC-001) | `ServiceCredentialTest` de cada módulo |
| F3 | Los conectores esperan la respuesta completa dentro de un plazo, no siguen redirecciones, acotan el cuerpo (64 KiB en Urgencia, 256 KiB en Asignaciones) y no repiten nada por su cuenta | `HttpAssignments`, `HttpCaller` | servidores locales lentos, sin fin, enormes o que redirigen |
| F4 | Un fallo de la base responde 503 `storage_unavailable` y el registro guarda solo el tipo de la excepción | `OrdersApi`, `OperationsApi`, `AssignmentsApi` | excepciones con texto sensible que no aparece en la respuesta |
| F5 | En el perfil compartido, camas sirve un turno de sesión (`run-` y un UUID) solo a quien trae la credencial de servicio; sin ella, o con otro nombre no listado, responde 403. Una instancia sirve a la vez como máximo `beds.session-runs` turnos de sesión (1000 por defecto) y cuenta solo los usados o guardados en las últimas `beds.session-idle-minutes` (360 por defecto). Uno nuevo por encima del máximo da el mismo 403; los guardados dentro de esa ventana conservan su plaza tras un reinicio, y uno ocioso que vuelve se sirve si hay plaza. La base mide con su reloj cuánto hace que guardó cada turno y la instancia lo descuenta del suyo, así que una diferencia de hora entre las dos no cambia la ventana. La lista guardada se vuelve a leer como mucho una vez por minuto. Si el almacén no puede listar los turnos, responde 503, no 403 | `BedsAvailability`, `RunStore.recent` | `BedsSessionRunTest`, también con el reloj del almacén atrasado y adelantado; `PostgresRunStoreTest` sobre PostgreSQL |

## Pendiente

- La cadena Urgencia → Asignaciones → camas con el turno de una sesión real se prueba por tramos: Urgencia por HTTP con
  sesiones reales y un doble de Asignaciones, y camas con un turno de sesión. Falta una prueba con los tres servicios
  levantados a la vez.
- Camas confía en que quien tiene la credencial de servicio solo nombre turnos reales: no comprueba que la sesión
  exista. El máximo de turnos de sesión acota cuántos sirve a la vez una instancia, y una plaza vuelve sola, sin
  reiniciar, cuando su turno pasa `beds.session-idle-minutes` sin uso. No protege la disponibilidad: desde la consola,
  sin credenciales, se pueden abrir sesiones y turnos nuevos (`POST /api/v1/simulation`) hasta llenar las plazas, y
  mientras esa actividad siga dentro de la ventana los turnos nuevos de cualquier sesión reciben 403. Bajar la ventana
  (`BEDS_SESSION_IDLE_MINUTES`) o subir el máximo (`BEDS_SESSION_RUNS`) se aplica al reiniciar camas y no borra nada.
  Las filas de `beds.run_state` no se borran nunca: un turno ocioso conserva sus reservas y la tabla crece con cada
  turno.
- Una orden rechazada para siempre sigue en `transport_pending` sin otro aviso que el registro: el contrato no tiene
  un estado para ese rechazo.
