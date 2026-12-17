# URG-005 · Órdenes de box, reintentos, conciliación y protección del turno

Alcance: las rutas de órdenes de `app` (`/api/v1/dispatches`, `/api/v1/control`, `/api/v1/simulation` y las
privadas `/internal/v1/operations/**`), el servicio `assignments` completo y el turno de sesión en el perfil
compartido de `beds`. Las amenazas son THR-002 (una orden enviada dos veces o un box con dos titulares) y THR-003
(una duda que se da por cerrada sin prueba). Las pruebas viven en dos suites:

- **`assignmentTest`**: clases con la etiqueta `assignment` de `app` y `assignments`, con almacenes en memoria,
  servidores HTTP locales y relojes controlados. Cuenta para la cobertura.
- **`recoveryTest`**: clases con la etiqueta `recovery`, sobre PostgreSQL: carreras reales, reinicios del servicio
  sobre las filas guardadas y restricciones de la base.

`BedsSessionRunTest` vive en el módulo `beds` y se ejecuta con `bedsContractTest`.

## Envíos

| ID | Qué | Dónde | Cómo se prueba |
|---|---|---|---|
| E1 | Una orden tiene como máximo tres envíos, con la misma clave y el mismo paciente; cada consumo se guarda antes de enviar, así que una parada puede perder presupuesto pero nunca repetirlo | `Assignments`, `bed_attempt` con clave primaria por ordinal y `CHECK` de 1 a 3 | las ocho secuencias B7; paradas en el primer y en el tercer intento; la base rechaza un intento repetido o un cuarto |
| E2 | Un solo trabajador decide sobre una orden: un arrendamiento con época, releído bajo el candado del turno; quien lo perdió ya no decide | `Assignments`, `AssignmentWorker` | varios trabajadores con un presupuesto; respuesta que llega después del arrendamiento |
| E3 | Un box tiene un solo titular vivo, también entre servicios | índices únicos `bed_operation_holder` y de `bed_order`, `OrderService.free` | dos órdenes para el último box; dos resultados para un box en PostgreSQL |
| E4 | Una pestaña que no vio la última revisión no despacha; la misma clave devuelve la misma orden, también después de que la sesión empiece otro turno, y una clave que la sesión ya usó para otra cosa da 409 | `OrderService.dispatch`, `OrderService.attempt`, `session_action` | ocho pestañas a la vez: un 202 y siete 409; la misma petición ocho veces: el mismo cuerpo; la clave repetida tras un turno nuevo y la de un evento |
| E5 | El paciente de una orden sale de la visita guardada, nunca del navegador | `OrderService.dispatch`, `OrdersApi` | un cuerpo con `visitId` o campos de más da 422 |
| E6 | La pausa y el circuito abierto impiden despachar; una orden retenida no envía sin un `resume` posterior a la retención | `OrderService`, `eligibility` | pausa y despacho simultáneos; resume con circuito abierto; reapertura que retira permisos |
| E7 | Una orden o una devolución que Asignaciones rechaza por la propia petición sale del ciclo de entrega sin cambiar de estado, así que no ocupa para siempre un lugar en la lectura de 256 | `OrderService.tell`, columna `refusal` de `bed_order` | 257 órdenes rechazadas antes de una válida, en memoria (`OrderRelayTest`) y en PostgreSQL (`PostgresOrdersTest`); respuestas que no hablan de la orden se repiten |

## Dudas y cierre

| ID | Qué | Dónde | Cómo se prueba |
|---|---|---|---|
| D1 | Una duda termina solo con un titular inequívoco de esa clave o con el inicio manual de la atención | `Assignments.holder`, `OrderResult.follows` | lista vacía, lista ambigua, 404 de la extensión y falta de capacidad conservan la duda |
| D2 | Nadie puede cerrar una clave para siempre: `sealed_absent` da 409 en Urgencia y en Asignaciones sin llamar a camas, `reauthorize` da 409 `closure_not_proven` y un resultado con esa resolución da 409 | `OrderService`, `AssignmentsApi`, `OrdersApi` | `scn027_*` en las dos suites; no hay configuración que lo active |
| D3 | Una confirmación tardía se reconoce una sola vez, también dos horas después | `Assignments`, `OrderService.apply` | `scn027_d1_*`, resultado repetido seis veces en PostgreSQL |

La rama positiva del cierre definitivo (`plan/contratos/beds.openapi.yaml`, líneas 24 a 27, y
`plan/02-CONTRATOS-SEGURIDAD.md`, línea 37) no se puede ejercitar: el simulador no da la garantía que exige.

## Protección del turno

| ID | Qué | Dónde | Cómo se prueba |
|---|---|---|---|
| P1 | El circuito es por turno y se guarda con una revisión que solo crece; se abre con dos órdenes agotadas seguidas, o con una en caída | `Resilience4jCircuitBreaker` (Resilience4j cuenta la fila y decide el cierre), `bed_circuit` | `scn036_*` de `CircuitBreakerTest` y `RecoveryScenariosTest` |
| P2 | La sonda espera 30 segundos reales medidos con el reloj monotónico y un vencimiento guardado: ni un reinicio ni cambiar la hora del equipo la adelantan | `RealWait`, fuera de Resilience4j | reloj de pared adelantado; reinicio con el vencimiento guardado |
| P3 | Una sola sonda por turno entre réplicas, sin reservar nada | `bed_circuit` bajo candado | una segunda sonda mientras la primera sigue, también desde otra instancia; sonda abandonada que se recupera |

## Fronteras

| ID | Qué | Dónde | Cómo se prueba |
|---|---|---|---|
| F1 | Las rutas públicas exigen la sesión y actúan solo sobre su turno activo; una orden ajena, de un turno anterior o desconocida da 404, y una sesión sin turno da 401 | `OrdersApi`, `SessionRunScope`, `OrderService.attempt` | `OrdersHttpTest` con la capa de sesiones real; `OrdersApiTest` y `OrderScenariosTest` |
| F2 | Las rutas privadas exigen la credencial de su servicio antes de resolver la ruta | `ServiceCredentialFilter` (SEC-001) | `ServiceCredentialTest` de cada módulo |
| F3 | Los conectores esperan la respuesta completa dentro de un plazo, no siguen redirecciones, acotan el cuerpo (64 KiB en Urgencia, 256 KiB en Asignaciones) y no repiten nada por su cuenta | `HttpAssignments`, `HttpCaller` | servidores locales lentos, sin fin, enormes o que redirigen |
| F4 | Un fallo de la base responde 503 `storage_unavailable` y el registro guarda solo el tipo de la excepción | `OrdersApi`, `OperationsApi`, `AssignmentsApi` | excepciones con texto sensible que no aparece en la respuesta |
| F5 | En el perfil compartido, camas sirve un turno de sesión (`run-` y un UUID) solo a quien trae la credencial de servicio; sin ella, o con otro nombre no listado, responde 403. Una instancia sirve como máximo `beds.session-runs` turnos de sesión (1000 por defecto): uno nuevo por encima del máximo da el mismo 403 y los que ya conoce, también tras un reinicio, se siguen sirviendo | `BedsAvailability` | `BedsSessionRunTest` |

## Pendiente

- La cadena Urgencia → Asignaciones → camas con el turno de una sesión real se prueba por tramos: Urgencia por HTTP con
  sesiones reales y un doble de Asignaciones, y camas con un turno de sesión. Falta una prueba con los tres servicios
  levantados a la vez.
- Camas confía en que quien tiene la credencial de servicio solo nombre turnos reales: no comprueba que la sesión
  exista. El máximo de turnos de sesión acota cuántos puede crear, pero un turno guardado no caduca: al llegar al
  máximo hay que subirlo o vaciar `beds.run_state`.
- Una orden rechazada para siempre sigue en `transport_pending` sin otro aviso que el registro: el contrato no tiene
  un estado para ese rechazo.
