# Cola de atención, límites, ascensos y alertas

Este documento describe cómo el servicio de Urgencia calcula la cola de un turno, cuándo vence una espera y cuándo sube una visita de categoría, qué alertas emite, cómo se avanza el reloj de un turno en vivo, cómo se cargan los escenarios `queue` y `saturation` y cómo se reproduce un día completo. Las cifras de referencia están en el README y las reglas de visita en `docs/eventos.md`.

## Reglas

- Los objetivos de espera son 0, 600, 3600, 7200 y 14400 segundos para C1 a C5. La espera de una visita es el tiempo entre su triage y el inicio de su atención, en segundos enteros.
- Una visita vence un segundo después de su objetivo: con una espera igual al objetivo no hay alerta y con un segundo más hay una. El exceso se mide siempre contra el objetivo original, también después de un ascenso.
- C3, C4 y C5 suben una sola vez a la categoría inmediata superior un segundo después de doble objetivo (más de 120, 240 y 480 minutos). C1 y C2 no suben. El ascenso ocurre aunque la visita haya empezado su espera hace tiempo, y mantiene el triage original.
- El motivo del ascenso redondea hacia arriba solo los minutos del texto (`escalada de C4 a C3: espera 245 min > 2 x 120 min`). La espera de los cálculos sigue en segundos.
- La cola se ordena por categoría efectiva, instante de triage y orden de llegada. Una persona que llegó pero no tiene triage espera fuera de la cola.
- Un triage fechado mucho antes del reloj se detecta al recibirlo, con su espera completa (una alerta y, si corresponde, un ascenso). Un inicio de atención fechado antes de un límite ya registrado deja la alerta y el ascenso, y añade una corrección de espera con la espera real, aparte de la detección. En `inCare`, la categoría y los datos de ascenso se calculan con la espera hasta el inicio informado. Un ascenso histórico por una espera que finalmente no superó el doble del objetivo queda solo en el historial.
- La alerta de saturación se emite cuando hay cinco o más visitas C3 efectivas esperando, cuenten o no un ascenso, y se repite como máximo cada 3600 segundos mientras sigan. No tiene paciente. Los ascensos cuentan: una visita que sube a C3 suma y una C3 que sube a C2 deja de contar.

## Sesión y corridas

Las rutas no reciben ninguna corrida del cliente. La capa de sesiones autentica la petición y las rutas piden a `RunScope.sessionOf` la sesión; el procesador y la cola resuelven desde ella la corrida activa, la de mayor `ordinal`. Sin sesión, o si la sesión ya no existe, las rutas responden 401 `session_required`. La clave de idempotencia es una sola por sesión, compartida por los eventos, los escenarios, los avances del reloj y las importaciones (`docs/eventos.md`): una clave ya usada con otra petición responde 409 `idempotency_conflict`, aunque la usara otra acción, y la misma petición con la misma clave devuelve la respuesta guardada sin repetir nada.

Una corrida nueva la abre la capa de sesiones, no la cola. `RunOpening` es la costura: `SessionRunOpening` pide a `Sessions.nextRun` la corrida siguiente de la sesión, que pasa a ser la activa, o responde 429 `run_quota` si la sesión ya usó sus corridas (`urgency.limits.runs-per-session`). La corrida nace sin estado: el reloj y los contadores de la cola se crean cuando el primer bloqueo la toca y una lectura nunca escribe. Una importación o un escenario abren su corrida en la misma transacción que las filas que le añaden, así que lo que falle no deja corrida.

## Rutas

| Ruta | Respuesta |
| --- | --- |
| `GET /api/v1/queue` | La cola de la corrida activa: posiciones con categoría efectiva, espera, exceso y motivo del ascenso, personas en triage y en atención, y `mode` |
| `GET /api/v1/alerts` | Las alertas emitidas hasta la última revisión, cada una una vez |
| `POST /api/v1/clock/advance` | Mueve el reloj entre 1 y 86400 segundos y registra los umbrales que cruza |
| `POST /api/v1/imports` | Lee un JSONL completo en una corrida nueva de reproducción, que pasa a ser la activa |
| `POST /api/v1/scenarios` | Abre una corrida nueva. Con `queue` y `saturation` la carga con los eventos del escenario (más abajo) |
| `GET /api/v1/runs/{runId}/evidence` | La evidencia de cualquier corrida de la sesión, la activa o una anterior |

Hay una sola ruta de evidencia, la de la capa de sesiones (`SessionApi`). Para una corrida que guarda evidencia, como una reproducción importada, responde lo que guarda `ReplayService` a través de `RunEvidence`; para cualquier otra responde su identidad, `{runId, revision, status: processing, mode: live, source: scenario}`. Una corrida de otra sesión, o un identificador desconocido, responde 404 `run_not_found`, y sin sesión 401. Las lecturas por identificador de corrida (`QueueService.queueOfRun` y `alertsOfRun`, `EventProcessor.historyOfRun` y `RunEvidence.of`) responden lo que guarda cualquier corrida y no comprueban de quién es, así que llevan `@RequiresOwnedRun`: el compilador exige a quien las llama un `@OptIn(RequiresOwnedRun::class)`, y las rutas solo lo hacen con la corrida activa de la sesión o con una que `Sessions.ownedRun` acaba de comprobar.

Una lectura nunca escribe y responde una sola revisión: si otra petición confirma una escritura mientras se leen el estado y los registros de la cola, la lectura se repite sobre la revisión nueva. El avance comprueba, en este orden, sesión (401 `session_required`), tipo de contenido (415), clave de idempotencia (400), forma (400 `malformed_body`) y segundos (422 `invalid_seconds`). El tamaño lo limita antes el guardián de la frontera: 413 `payload_too_large` sobre 16 KiB, o sobre 2 MiB en las importaciones. Más de 86400 segundos responde 422 `clock_advance_exceeded` y salir de las 48 horas del turno 422 `clock_horizon_exceeded`; ambos quedan guardados bajo la clave, como los del reloj de los eventos, y no cambian nada. En una reproducción el avance responde 409 `replay_read_only`, también cuando los segundos no son válidos.

`POST /api/v1/imports` exige `application/x-ndjson`, una `Idempotency-Key`, hasta 2 MiB y 5000 líneas. La forma del archivo se comprueba entera antes de abrir ninguna corrida: UTF-8 válido (400 `malformed_body`), tamaño (413 `payload_too_large`), una línea por objeto y esquema de cada evento (422 `invalid_import`). `fecha_hora` va sin zona, `AAAA-MM-DDTHH:mm` en `America/Santiago` como el archivo del desafío, o con segundos y el desfase que `America/Santiago` tiene en ese instante (`2026-12-16T00:00:00-03:00`), que es el mismo evento; con otro desfase la línea no es válida y el archivo entero responde 422 `invalid_import`. Después, en una sola transacción, se abre la corrida de la sesión y se aplican las filas, con las mismas reglas del reloj que un evento suelto: una fila admitida que lo adelante más de 86400 segundos o más allá de las 48 horas responde 422 `clock_advance_exceeded` o `clock_horizon_exceeded`, y una fila rechazada no está sujeta a esos límites. Un archivo que falla en cualquier fila no deja corrida, no guarda la clave ni cambia la corrida activa de la sesión. La respuesta 202 trae `runId` y se guarda bajo la clave junto con la huella de la petición, que es la del archivo: el mismo archivo con la misma clave devuelve el mismo `runId` sin abrir otra corrida, también tras un reinicio, y otro archivo con esa clave responde 409 `idempotency_conflict`. La misma clave en otra sesión es otra acción.

## Escenarios `queue`, `saturation`, `retry` y `outage`

La ruta de escenarios es de la capa de sesiones. Con `queue` y `saturation` abre una corrida en vivo y `QueueScenarios` le aplica sus eventos en la misma transacción, con `EventProcessor.seed`; si algo falla no queda corrida, y la respuesta repetida bajo la misma clave es la primera, con su revisión. `empty` sigue sin eventos. `retry` y `outage` cargan, con `OrderScenarios`, la visita de los casos que piden un box: llegada de PAC-103 a las 00:55 y triage C2 a la 01:00, con el reloj en el triage. Después de confirmar la corrida, `retry` pide a Camas el modo `fail_twice` para ella con la clave `<runId>-mode`, y `outage` hace la caída de esa corrida con la clave `<runId>-outage`, así que `restore` devuelve el modo que tenía. Mientras Asignaciones no confirma, la respuesta es 503 `assignments_unavailable`; la corrida ya está abierta y repetir la petición con la misma clave devuelve la misma corrida y sigue desde ese paso, sin repetir lo que terminó. Un escenario que nadie ofrece responde 422 `scenario_unavailable` sin gastar una corrida de la cuota.

- `queue` es el caso aislado de los criterios a las 11:05: llegada y triage de PAC-104 (C4, 07:00), PAC-101 (C3, 10:00), PAC-102 (C4, 10:05) y PAC-103 (C2, 10:20), y el reloj en las 11:05. La cola queda PAC-103, PAC-104, PAC-101, PAC-102, con PAC-104 ya ascendida a C3 y tres alertas de atraso. Son nueve revisiones: ocho eventos y el avance.
- `saturation` tiene cinco C3 triadas a las 10:30, 10:35, 10:40 y 10:45, y la quinta a las 10:55, diez minutos después de la cuarta, con el reloj en esas 10:55. La alerta de saturación está emitida y la siguiente corresponde a las 11:55. Son diez revisiones.

El procesamiento posterior es el de cualquier turno en vivo: los eventos y los avances siguientes actúan sobre esa corrida. Los identificadores de los eventos (`visit-104`, `triage-104`, ...) son los del escenario, así que quien los envíe de nuevo con otro contenido recibe un rechazo por colisión.

## Turno en vivo y reproducción

Un turno en vivo avanza solo por sus eventos y por `clock/advance`. Las alertas se detectan en el instante en que el umbral se cumple, aunque el reloj salte más allá.

Una reproducción es una lectura cerrada del archivo. No avanza por el reloj, no admite eventos ni avances nuevos (409 `replay_read_only`, sin efectos) y no comparte nada con el turno en vivo: es otra corrida con su propio reloj, que pasa a ser la activa de la sesión mientras la anterior conserva su estado y su evidencia. Cada alerta lleva el instante del evento admitido que la observa, no el del umbral que la causó, como en los ejemplos oficiales. La evidencia guarda dos cortes, `snapshots.noon` (12:00) y `snapshots.final`, tomados al leer el archivo y sin modificar el historial, además del total aceptado, duplicado y rechazado, la cola, las alertas y el historial de la última revisión, la huella SHA-256 del archivo y la comprobación `rows`.

## Almacenamiento

La migración `V4__queue_and_alerts.sql` crea `run_profile` (modo de la corrida y origen de la importación), `queue_alert`, `queue_escalation`, `queue_correction` y `replay_snapshot`. Todas cuelgan de `run_state`, que cuelga de `run`, y se borran con su corrida y con su sesión. Se aplica después de `V2` (sesiones y corridas) y `V3` (eventos), y `PostgresMigrationTest` lo comprueba sobre una base que ya estaba en `V3` con una sesión, su corrida y un evento. Los índices únicos impiden un segundo aviso de vencimiento, un segundo ascenso y una segunda corrección por visita. Cada petición guarda sus eventos, sus registros y su respuesta en una sola transacción; la clave de una importación es una fila de `session_action` con la huella de la petición, la corrida que abrió y su revisión.

## Pruebas

```sh
./gradlew queueTest replayTest
```

`queueTest` ejecuta `QueueRulesTest`, `QueueProcessorTest`, `QueueApiTest` y `QueueHttpTest`; `replayTest` ejecuta `ReplayImportTest`. Cada clase corre en una sola tarea: `test` deja fuera las etiquetas `queue`, `replay` y `postgres`, y `queueTest` y `replayTest` no forman parte de `check`: las pide `moduleEvidence --task-id=URG-003`. `QueueHttpTest` arranca la aplicación con almacenes en memoria que comparten transacción y recorre las rutas por HTTP con la cookie, el token y el origen de un navegador: cola, alertas, avance, importación y su idempotencia, la cuota de corridas, los dos escenarios, los límites de tamaño y una sola ruta de evidencia, y comprueba que cada ruta de la aplicación está mapeada una sola vez.

`PostgresQueueTest` y `PostgresReplayTest` repiten los escenarios en vivo y de reproducción sobre PostgreSQL con `postgresTest`, con reinicio, con la reversión de un archivo que falla a mitad y con el rechazo de la base a una segunda alerta, un segundo ascenso y una segunda corrección de una visita. `PostgresApplicationTest` arranca la aplicación completa sobre la base: importación idempotente antes y después de un reinicio, evidencia de una corrida anterior y rechazo de la de otra sesión, y un escenario cuya revisión es la misma en todas las lecturas. `PostgresMigrationTest` aplica `V4` sobre una base en `V3`. Las pruebas de memoria deshacen sus cambios al fallar una transacción, como la base.

El contraste con el día oficial, `scn014_theOfficialDayHasTheCutsAndTheAlertsOfItsExample`, se ejecuta solo si `URGENCY_OFFICIAL_EVENTS` y `URGENCY_OFFICIAL_EXAMPLES` nombran sus archivos, y lo hacen `replayTest` (con `ReplayImportTest`) y `postgresTest` (con `PostgresReplayTest`). `test` no lo ejecuta, porque deja fuera la etiqueta `replay`, pero declara las mismas variables y archivos como entradas para `OfficialPackageContrastTest` (`docs/eventos.md`), que contrasta los recuentos del procesador con el mismo día. Las tres tareas tratan las dos variables y los archivos que nombran como entradas opcionales, de modo que exportarlas las ejecuta de nuevo; el repositorio no guarda nada del paquete. Una jornada sintética con una alerta cada hora (`scn007_aBusyDayHasOneAlertPerHourAtTheNextAdmittedEvent`) corre siempre.

Las pruebas se identifican por escenario con el prefijo `scnNNN_` del nombre del método:

- SCN-001: `scn001_*` en `QueueScenariosTest` (orden de la cola a las 11:05, claves del contrato, persona sin triage, empate por llegada, lectura repetida, alerta con triage repetido, escenario `queue`).
- SCN-002: `scn002_*` en `QueueScenariosTest` y `QueueRulesTest` (motivo literal, ascenso un segundo después del doble objetivo, una transición y un elemento del historial).
- SCN-007: `scn007_*` en `QueueScenariosTest` (quinta C3 a las 10:55 y repetición una hora después, avance que cruza la hora, ascensos que cuentan, escenario `saturation`) y `ReplayScenariosTest` (alerta fechada en el siguiente evento admitido y una alerta por hora a lo largo de una jornada).
- SCN-014: `scn014_*` en `ReplayScenariosTest`, que ejecutan `ReplayImportTest` y `PostgresReplayTest` (importación 202, cortes de las 12:00 y final, evidencia, evidencia de una corrida anterior, idempotencia por clave y por sesión, reinicio, 409 sin efectos también para una escritura que esperaba el bloqueo, archivo que falla sin dejar corrida ni clave, separación de las corridas en vivo, día oficial).
- SCN-016: `scn016_*` en `QueueScenariosTest` y `QueueRulesTest` (T1: sin alerta a 600 segundos, una a 601).
- SCN-017: `scn017_*` en `QueueScenariosTest` y `QueueRulesTest` (T2: C3 a C5 suben una vez, C1 y C2 nunca).
- SCN-018: `scn018_*` en `QueueScenariosTest` (T3: triage de las 10:00 recibido a las 12:05, un ascenso y una alerta con 125 minutos de espera).
- SCN-019: `scn019_*` en `QueueScenariosTest` (T4: la alerta se mantiene, una corrección con la espera real y sin exceso final).
- SCN-034: `scn034_*` en `QueueScenariosTest` (X2a: tres excedidos y 9900 segundos en las dos lecturas, sin sumarse; avance de más de un día sin cambios; alertas e historial de una sola revisión aunque un avance se confirme entre las lecturas).

## Límites conocidos

- El contrato no define la forma de la corrección de espera de T4. Se expone como elemento `wait_correction` del historial (hora, visita, paciente, evento y motivo `late_care_start: wait N s`, con la espera que dejó el inicio) y la misma espera está en `waitSeconds` y `excessSeconds` de la visita en atención. La espera del momento de la detección se guarda en el registro del ascenso y no se publica.
- La evidencia de una corrida que no es una importación ni un caso es solo su identidad, sin resultado: `status` vale `processing`. La de un caso la calcula `CaseService`, descrito en `docs/operacion.md`.
- Las alertas `box_conflict` y `pending_box` las produce la asignación de boxes, descrita en `docs/asignaciones.md`. La ruta `/cases/{caseId}` la sirve `CaseApi`, descrita en `docs/operacion.md`, y los escenarios `retry` y `outage` los prepara `OrderScenarios` con Asignaciones.
- Los escenarios `queue` y `saturation` reproducen los casos CA1, CA2, S1 y S2, que acepta esta tarea.
- Las pruebas de la cola usan un `RunScope` y un `RunOpening` sencillos cuando no arrancan la aplicación; `QueueHttpTest` y `PostgresApplicationTest` usan los de la capa de sesiones.
- Un archivo con fechas anteriores al origen del turno (16-12-2026 a las 00:00 de Santiago) se admite, pero el reloj queda en el origen y las esperas se miden desde ahí.
- El reloj de una reproducción sigue las filas admitidas y no las rechazadas: una fila rechazada con fecha posterior no adelanta el aviso de saturación.
