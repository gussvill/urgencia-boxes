# Cola de atención, límites, ascensos y alertas

Este documento describe cómo el servicio de Urgencia calcula la cola de un turno, cuándo vence una espera y cuándo sube una visita de categoría, qué alertas emite, cómo se avanza el reloj de un turno en vivo y cómo se reproduce un día completo. Las cifras de referencia están en el README y las reglas de visita en `docs/eventos.md`.

## Reglas

- Los objetivos de espera son 0, 600, 3600, 7200 y 14400 segundos para C1 a C5. La espera de una visita es el tiempo entre su triage y el inicio de su atención, en segundos enteros.
- Una visita vence un segundo después de su objetivo: con una espera igual al objetivo no hay alerta y con un segundo más hay una. El exceso se mide siempre contra el objetivo original, también después de un ascenso.
- C3, C4 y C5 suben una sola vez a la categoría inmediata superior un segundo después de doble objetivo (más de 120, 240 y 480 minutos). C1 y C2 no suben. El ascenso ocurre aunque la visita haya empezado su espera hace tiempo, y mantiene el triage original.
- El motivo del ascenso redondea hacia arriba solo los minutos del texto (`escalada de C4 a C3: espera 245 min > 2 x 120 min`). La espera de los cálculos sigue en segundos.
- La cola se ordena por categoría efectiva, instante de triage y orden de llegada. Una persona que llegó pero no tiene triage espera fuera de la cola.
- Un triage fechado mucho antes del reloj se detecta al recibirlo, con su espera completa (una alerta y, si corresponde, un ascenso). Un inicio de atención fechado antes de un límite ya registrado deja la alerta y el ascenso, y añade una corrección de espera con la espera real, aparte de la detección.
- La alerta de saturación se emite cuando hay cinco o más visitas C3 efectivas esperando, cuenten o no un ascenso, y se repite como máximo cada 3600 segundos mientras sigan. No tiene paciente. Los ascensos cuentan: una visita que sube a C3 suma y una C3 que sube a C2 deja de contar.

## Rutas

| Ruta | Respuesta |
| --- | --- |
| `GET /api/v1/queue` | La cola del turno: posiciones con categoría efectiva, espera, exceso y motivo del ascenso, personas en triage y en atención, y `mode` |
| `GET /api/v1/alerts` | Las alertas emitidas hasta la última revisión, cada una una vez |
| `POST /api/v1/clock/advance` | Mueve el reloj entre 1 y 86400 segundos y registra los umbrales que cruza |
| `POST /api/v1/imports` | Lee un JSONL completo en una corrida nueva de reproducción |
| `GET /api/v1/runs/{runId}/evidence` | La evidencia de la corrida importada que es la activa de la sesión |

Una lectura nunca escribe y responde una sola revisión: si otra petición confirma una escritura mientras se leen el estado y los registros de la cola, la lectura se repite sobre la revisión nueva. El avance comprueba, en este orden, sesión (401 `session_required`), tipo de contenido (415), clave de idempotencia (400), tamaño (413 sobre 16 KiB), forma (400 `malformed_body`) y segundos (422 `invalid_seconds`). Más de 86400 segundos responde 422 `clock_advance_exceeded` y salir de las 48 horas del turno 422 `clock_horizon_exceeded`; ambos quedan guardados bajo la clave, como los del reloj de los eventos, y no cambian nada. En una reproducción el avance responde 409 `replay_read_only`.

`POST /api/v1/imports` exige `application/x-ndjson`, una `Idempotency-Key`, hasta 2 MiB y 5000 líneas. La forma del archivo se comprueba entera antes de abrir ninguna corrida: UTF-8 válido (400 `malformed_body`), tamaño (413 `payload_too_large`), una línea por objeto y esquema de cada evento (422 `invalid_import`). Después, la corrida de la sesión se abre y las filas se aplican en una sola transacción, con las mismas reglas del reloj que un evento suelto: una fila admitida que lo adelante más de 86400 segundos o más allá de las 48 horas responde 422 `clock_advance_exceeded` o `clock_horizon_exceeded`, y una fila rechazada no está sujeta a esos límites. Un archivo que falla en cualquier fila no deja corrida ni cambia la corrida activa de la sesión. La clave se exige pero no se deduplica: cada importación crea una corrida nueva.

## Turno en vivo y reproducción

Un turno en vivo avanza solo por sus eventos y por `clock/advance`. Las alertas se detectan en el instante en que el umbral se cumple, aunque el reloj salte más allá.

Una reproducción es una lectura cerrada del archivo. No avanza por el reloj, no admite eventos ni avances nuevos (409 `replay_read_only`, sin efectos) y no comparte nada con el turno en vivo: es otra corrida con su propio reloj. Cada alerta lleva el instante del evento admitido que la observa, no el del umbral que la causó, como en los ejemplos oficiales. La evidencia guarda dos cortes, `snapshots.noon` (12:00) y `snapshots.final`, tomados al leer el archivo y sin modificar el historial, además del total aceptado, duplicado y rechazado, la cola, las alertas y el historial de la última revisión, la huella SHA-256 del archivo y la comprobación `rows`.

## Almacenamiento

La migración `V4__queue_and_alerts.sql` crea `run_profile` (modo de la corrida y origen de la importación), `queue_alert`, `queue_escalation`, `queue_correction` y `replay_snapshot`. Todas se borran con su corrida. Los índices únicos impiden un segundo aviso de vencimiento, un segundo ascenso y una segunda corrección por visita. Cada petición guarda sus eventos, sus registros y su respuesta en una sola transacción.

## Pruebas

```sh
./gradlew queueTest replayTest
```

`queueTest` ejecuta `QueueRulesTest`, `QueueProcessorTest` y `QueueApiTest`; `replayTest` ejecuta `ReplayImportTest`. Cada clase corre en una sola tarea, y `test` deja fuera las etiquetas `queue`, `replay` y `postgres`. `PostgresQueueTest` y `PostgresReplayTest` repiten los escenarios en vivo y de reproducción sobre PostgreSQL con `postgresTest`, con reinicio, con la reversión de un archivo que falla a mitad y con el rechazo de la base a una segunda alerta, un segundo ascenso y una segunda corrección de una visita. Las pruebas de memoria deshacen sus cambios al fallar una transacción, como la base. La prueba `scn014_theOfficialDayHasTheCutsAndTheAlertsOfItsExample` contrasta el día oficial solo si `URGENCY_OFFICIAL_EVENTS` y `URGENCY_OFFICIAL_EXAMPLES` nombran sus archivos, y las dos variables son entradas de las tareas de prueba; el repositorio no guarda nada del paquete. Una jornada sintética con una alerta cada hora (`scn007_aBusyDayHasOneAlertPerHourAtTheNextAdmittedEvent`) corre siempre.

Las pruebas se identifican por escenario con el prefijo `scnNNN_` del nombre del método:

- SCN-001: `scn001_*` en `QueueScenariosTest` (orden de la cola a las 11:05, claves del contrato, persona sin triage, empate por llegada, lectura repetida, alerta con triage repetido).
- SCN-002: `scn002_*` en `QueueScenariosTest` y `QueueRulesTest` (motivo literal, ascenso un segundo después del doble objetivo, una transición y un elemento del historial).
- SCN-007: `scn007_*` en `QueueScenariosTest` (quinta C3 a las 10:55 y repetición una hora después, avance que cruza la hora, ascensos que cuentan) y `ReplayScenariosTest` (alerta fechada en el siguiente evento admitido y una alerta por hora a lo largo de una jornada).
- SCN-014: `scn014_*` en `ReplayScenariosTest`, que ejecutan `ReplayImportTest` y `PostgresReplayTest` (importación 202, cortes de las 12:00 y final, evidencia, reinicio, 409 sin efectos también para una escritura que esperaba el bloqueo, archivo que falla sin dejar corrida, separación del turno en vivo, día oficial).
- SCN-016: `scn016_*` en `QueueScenariosTest` y `QueueRulesTest` (T1: sin alerta a 600 segundos, una a 601).
- SCN-017: `scn017_*` en `QueueScenariosTest` y `QueueRulesTest` (T2: C3 a C5 suben una vez, C1 y C2 nunca).
- SCN-018: `scn018_*` en `QueueScenariosTest` (T3: triage de las 10:00 recibido a las 12:05, un ascenso y una alerta con 125 minutos de espera).
- SCN-019: `scn019_*` en `QueueScenariosTest` (T4: la alerta se mantiene, una corrección con la espera real y sin exceso final).
- SCN-034: `scn034_*` en `QueueScenariosTest` (X2a: tres excedidos y 9900 segundos en las dos lecturas, sin sumarse; avance de más de un día sin cambios; alertas e historial de una sola revisión aunque un avance se confirme entre las lecturas).

## Límites conocidos

- El contrato no define la forma de la corrección de espera de T4. Se expone como elemento `wait_correction` del historial (hora, visita, paciente, evento y motivo `late_care_start: wait N s`, con la espera que dejó el inicio) y la misma espera está en `waitSeconds` y `excessSeconds` de la visita en atención. La espera del momento de la detección se guarda en el registro del ascenso y no se publica.
- La evidencia se puede leer solo para la corrida activa de la sesión. Con otra corrida o un identificador desconocido responde 404 `evidence_not_found`.
- No se producen alertas `box_conflict` ni `pending_box`: dependen de la asignación de boxes. Las rutas `/cases/{caseId}` y `/scenarios` del contrato no forman parte de esta tarea.
- Las corridas, la sesión que las abre y el control de acceso los aporta la capa de sesiones al integrarse; las pruebas usan un `RunScope` y un `RunOpening` sencillos.
- Un archivo con fechas anteriores al origen del turno (16-12-2026 a las 00:00 de Santiago) se admite, pero el reloj queda en el origen y las esperas se miden desde ahí.
- El reloj de una reproducción sigue las filas admitidas y no las rechazadas: una fila rechazada con fecha posterior no adelanta el aviso de saturación.
