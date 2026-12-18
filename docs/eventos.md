# Procesamiento de eventos por recepción

Este documento describe cómo el servicio de Urgencia aplica los eventos de una visita, qué responde la API y cómo se prueba contra PostgreSQL. Las reglas salen de la especificación y de los ejemplos oficiales; las cifras de referencia están en el README.

## Reglas de visita

- Los eventos se aplican en el orden en que llegan. Nunca se ordenan por fecha.
- Una visita recorre `llegada` (de ninguna a `waiting_triage`), `triage` (a `waiting`), `inicio_atencion` (a `in_care`) y termina con `alta` (`discharged`) o `hospitalizacion` (`hospitalized`). Cada estado se alcanza una vez por visita.
- El estado de un paciente es el de su última transición aceptada. Un evento cuyo origen no coincide con ese estado se rechaza con el motivo `invalid_transition`. Una visita cerrada solo admite una `llegada`, que abre otra visita nueva; el identificador de la visita es el `event_id` de su llegada.
- La fecha solo se compara con la última del mismo paciente: un evento aceptable por estado, pero anterior a esa fecha, se rechaza con `time_regression`. Pacientes distintos no se comparan entre sí.
- Un `event_id` repetido con el mismo contenido que el primero recibido es un `duplicate`, también si aquel primero fue rechazado. No añade transición ni cambia el reloj.
- Un `event_id` usado con otro contenido se responde `rejected` con el motivo `event_id_conflict`. El evento original se conserva sin cambios.
- Un rechazo o un duplicado no crean transiciones, no mueven el reloj y no abren reservas.

## Box en uso

Un `inicio_atencion` aceptado nunca se descarta por el box. Si el box no está en uso por otra visita abierta, la visita pasa a ser su titular. Si ya está en uso, ya sea por su titular o por otra visita que también lo observó, la visita sale de la espera, el titular previo no se desplaza y el historial añade un elemento `box_overlap`. Esas superposiciones son observaciones históricas: no crean titularidad ni reservas, y `attempts` y `retries` siguen en cero. El cierre de una visita libera solo el box que ella tenía en uso. La base de datos garantiza un único titular por box con un índice único parcial.

## Reloj virtual

El reloj de un turno nace a las 00:00 de `America/Santiago` del 16-12-2026. Cada evento aceptado lo lleva al máximo entre el reloj y su `fecha_hora`; uno aceptado con fecha anterior no lo retrocede. Un evento aceptable que adelantaría el reloj más de 86 400 segundos, o más de 48 horas desde el origen, se responde con 422 (`clock_advance_exceeded` o `clock_horizon_exceeded`) sin cambiar nada de lo que el turno muestra: no añade eventos, no sube la revisión, no mueve el reloj ni cambia la hora del servidor. La respuesta sí queda guardada bajo la `Idempotency-Key`, igual que las demás: reenviar la misma petición devuelve el mismo 422 aunque el reloj ya haya avanzado, y la misma clave con otro contenido responde 409. Para que el evento se evalúe de nuevo hay que usar otra clave. Un evento rechazado no mueve el reloj y por eso no está sujeto a esos límites.

## Cortes del historial

Un corte (por ejemplo el de las 12:00 de los ejemplos oficiales) es el prefijo de los eventos recibidos hasta una hora. Sigue la convención del comparador de la especificación:

- Las filas se recorren en el orden de recepción, no de fecha, con el máximo acumulado de sus marcas de tiempo.
- Cuenta toda fila recibida con una marca de tiempo válida, sea cual sea su resultado: aceptada, duplicada o rechazada por la visita. Las peticiones que el esquema descarta (400, 413, 415 y 422 `invalid_event`) y los 422 del reloj no son filas y no cierran nada.
- El prefijo se cierra en la primera fila cuyo máximo acumulado supera la hora del corte. Esa fila y las siguientes quedan fuera.
- Una fila posterior con fecha anterior no reabre ni cambia un corte ya cerrado: recalcularlo después de recibir más eventos da el mismo resultado.

Por ejemplo, tras una llegada a las 11:00, un alta rechazada fechada a las 13:30 y dos llegadas aceptadas a las 11:30 y 11:45, el corte de las 12:00 contiene solo la primera llegada, aunque las dos últimas lleven fecha anterior a las 12:00. Esta regla no es la del reloj virtual: un rechazo no mueve el reloj, pero sí puede cerrar un corte. En el archivo oficial las fechas crecen de principio a fin, así que sus cifras (161 registros a las 12:00) no dependen de esta distinción.

## HTTP

`POST /api/v1/events` recibe un evento del contrato y la cabecera `Idempotency-Key`. Antes de la ruta actúan los guardianes de la frontera pública, los mismos de todas las rutas de `/api/v1`. Una escritura como esta exige un origen publicado (403 `origin_rejected`), un cuerpo de hasta 16 KiB que declare su tamaño (413 `payload_too_large`), una sesión (401 `session_required`), el token CSRF de esa sesión (403 `csrf_rejected`) y cuota de escrituras (429 `write_quota` al pasar de 60 por minuto en la sesión). Una lectura como `GET /api/v1/history` solo exige la sesión. El contrato declara en `POST /api/v1/events` esos estados, el 503 y los de la ruta (400, 409, 415 y 422), con las respuestas compartidas de sus componentes; en `GET /api/v1/history` declara 200, 401, 429 y 503, y esa lectura no tiene cuota, así que hoy no devuelve el 429. No todas las operaciones públicas declaran los mismos estados: las lecturas no declaran 403 ni 413, y `bootstrap` y `sessions` tampoco declaran 401. Solo el 429 y el 503 figuran en todas. Después actúa la ruta, que comprueba en este orden, y cada respuesta de error es `{"code": ...}`:

| Estado | Código | Causa |
| --- | --- | --- |
| 401 | `session_required` | La petición no trae sesión: la ruta no la toma de ningún otro lado |
| 415 | `unsupported_media_type` | El cuerpo no es `application/json` |
| 400 | `idempotency_key_required` | Falta la clave, está repetida o mide más de 256 caracteres |
| 400 | `malformed_body` | UTF-8 inválido, JSON truncado, varios objetos o claves repetidas |
| 422 | `invalid_event` | El objeto no cumple el esquema (categoría fuera de 1 a 5, inicio sin box, campos de más, fecha con año fuera de 0001 a 9999) |
| 401 | `session_required` | La sesión ya no existe o ya no tiene un turno activo; lo comprueba el procesador, con la sesión bloqueada y después de validar el cuerpo |
| 409 | `idempotency_conflict` | La misma clave llegó antes con otro contenido |
| 422 | `clock_advance_exceeded`, `clock_horizon_exceeded` | Límites del reloj |
| 503 | `storage_unavailable` | La base de datos no responde; no se publica su detalle |

Con éxito responde 200 y `{"outcome": "accepted" | "duplicate" | "rejected", "reason": ...}`. Reenviar la misma clave con el mismo contenido, también después de un reinicio, devuelve la primera respuesta y no cambia nada.

La clave pertenece a la sesión, no al turno que estaba activo cuando se usó por primera vez, y es la misma para todas las acciones de la sesión (eventos, escenarios, avances del reloj e importaciones, `docs/cola.md`), como pide el contrato: «comparar método, ruta y contenido por sesión». Por eso:

- Reenviar un evento después de que la sesión empezó otro turno devuelve la respuesta guardada y no aplica nada al turno activo.
- La misma clave con otro evento responde 409, y también si antes se usó para iniciar un escenario; y una clave usada por un evento responde 409 si se reutiliza para iniciar un escenario.
- Otra sesión puede usar la misma clave sin que nada se comparta. Los errores 400, 413 y 415, el 422 `invalid_event` y el 503 no consumen la clave. Los 422 del reloj sí la consumen, como se explica en el reloj virtual.

`GET /api/v1/history` devuelve el historial coherente del turno: revisión, hora del servidor, reloj simulado, elementos (`rejected`, `duplicate` y `box_overlap` por los eventos; `escalation` por cada ascenso de categoría y `wait_correction` por cada corrección de espera, que añade la cola, `docs/cola.md`), transiciones (secuencia creciente, visita, instante con zona, estados, motivo y correlación) y métricas. La correlación de una transición de evento es el `event_id`; la de un ascenso es `timer-<secuencia>`, porque nace del reloj y no de un evento, y comparte con ellas la secuencia. Una lectura no escribe nada del turno, aunque la sesión sí registra la actividad de toda petición que acepta: el historial de un turno que aún no recibió eventos se responde en su origen, con revisión 0, y no crea ninguna fila. Su `serverTime` es el instante en que se creó el turno, así que dos lecturas devuelven el mismo documento, vengan o no peticiones rechazadas entre ellas. Desde la primera revisión es el instante de la petición que escribió la última, leído con la sesión ya bloqueada: una petición que esperó el bloqueo no queda fechada antes que la que lo tenía.

## Turno de la petición

El turno nunca sale de la petición: es el turno activo de la sesión que el guardián de sesión autenticó con la cookie. Las rutas lo piden a `RunScope`, que es la única costura y devuelve la sesión de la petición; el procesador resuelve desde ella el turno activo, el mayor `ordinal` de la sesión. Sin sesión, o si la sesión ya no existe, ambas rutas responden 401. Ningún encabezado ni parámetro de la petición elige el turno. Si la sesión empieza otro escenario o importa un archivo (`docs/cola.md`), las rutas pasan a operar sobre el turno nuevo desde la petición siguiente.

## Almacenamiento

La migración `V3__process_events.sql` añade a `run` la columna `created_at` (el instante de creación del turno, que fecha su revisión 0; un turno que ya existía cuando se aplicó la migración recibe el instante de la migración) y crea `run_state` (reloj y contadores; la revisión del turno no se duplica: es la columna `revision` de `run`, la misma que devuelven `bootstrap` y la evidencia y que mueve cada evento recibido), `received_event` (una fila por evento recibido, en orden de recepción; una fila aceptada es también la transición) y `event_reply` (la respuesta de cada clave). La clave misma es una fila de `session_action`, la tabla de acciones de la sesión que ya usan los escenarios, y `event_reply` cuelga de ella. Todo cuelga de la sesión: `run_state` referencia a `run`, `received_event` a `run_state` y `event_reply` a `session_action`, todos con borrado en cascada. Cuando la capa de sesiones elimina una sesión vencida, o la reemplaza al abrir otra, se van con ella sus turnos, sus eventos y sus respuestas, sin ningún proceso de limpieza propio. Cada petición se aplica en una sola transacción que bloquea primero la fila de su sesión y después el estado del turno, así que los escritores de una sesión, y por tanto de su turno, se serializan. Los índices únicos parciales impiden que la base acepte un segundo original por `event_id`, una segunda entrada de una visita a un estado y un segundo titular por box.

Las migraciones se aplican en el orden `V1__protect_urgency_schema`, `V2__sessions_and_runs`, `V3__process_events` y `V4__queue_and_alerts` (`docs/cola.md`). V3 necesita `run` y `session_action` de V2, y Flyway valida las migraciones aplicadas y no admite aplicar una de número menor después de una mayor. Un volumen `pgdata` creado con versiones anteriores de esta rama, que aplicaron V3 sin V2 o con otra V3, ya no es válido: se descarta con el procedimiento que la [guía de puesta en marcha](setup.md) describe para las claves perdidas (`./dev down` y `docker volume rm urgency-demo_pgdata`), que borra todo lo guardado. `PostgresApplicationTest` arranca la aplicación sobre un esquema vacío y comprueba el historial de Flyway y las referencias entre las tablas.

## Pruebas con PostgreSQL

```sh
./gradlew postgresTest
```

La tarea levanta un contenedor desechable de la imagen de `compose.yaml` (necesita Docker y esa imagen ya descargada), aplica las migraciones y lo elimina al terminar. Quien no tenga Docker puede apuntar `URGENCY_TEST_POSTGRES=host:puerto` a un servidor de prueba con el administrador `postgres` sin contraseña y una base `urgency`. Atención: con esa variable las pruebas ejecutan `DROP SCHEMA urgency CASCADE` en ese servidor y vuelven a crear el esquema, y fijan la contraseña del rol `urgency_app`. Úsala solo con un servidor desechable. La tarea no forma parte de `check`: `./gradlew test` ejecuta los mismos escenarios con un almacén en memoria.

Las pruebas se identifican por escenario:

- SCN-003: `scn003_*` en `EventScenariosTest` (misma clave tras reiniciar, mismo evento con otra clave, misma clave con otro contenido, evento tardío válido).
- SCN-004: `scn004_*` en `EventScenariosTest` (alta antes del triage rechazada una vez, repetida tras reiniciar, duplicado tras el inicio, alta nueva que cierra).
- SCN-033: `scn033_*` en `EventScenariosTest` (altas y hospitalizaciones, reingreso como visita nueva, historial idéntico tras reiniciar el procesador).

`PostgresEventProcessorTest` repite todos los escenarios sobre PostgreSQL y añade las carreras entre escritores simultáneos y los rechazos de los índices únicos. `PostgresApplicationTest` arranca la aplicación completa sobre un esquema vacío y, en `theHistoryRepliesAndKeysOfASessionSurviveARestartOfTheApplication`, la arranca dos veces sobre el mismo esquema para comprobar que el historial, las respuestas y las claves sobreviven al reinicio. La misma tarea ejecuta las pruebas de la cola y de la reproducción sobre PostgreSQL (`docs/cola.md`).

Si la imagen no está descargada, `postgresTest` falla enseguida sin descargarla ni dejar contenedores.

`JdbcEventStoreTest` forma parte de `check` y no necesita base de datos: sustituye al cliente JDBC por uno que registra cada sentencia con sus parámetros y responde las filas que la prueba le da, y comprueba qué envía el almacén (cada sentencia acotada por turno o por sesión, el bloqueo solo del estado del turno, el orden de las escrituras) y cómo lee las filas. Así la cobertura de `check` incluye ese código. Lo que solo muestra una base real (bloqueos, índices únicos, cascada, migraciones) lo cubre `postgresTest`.

Una prueba opcional, `OfficialPackageContrastTest`, contrasta el motor con el día oficial. Lee las rutas de los dos archivos de las variables `URGENCY_OFFICIAL_EVENTS` (el JSONL de eventos) y `URGENCY_OFFICIAL_EXAMPLES` (los ejemplos de aceptación), pasa cada línea por el adaptador y el procesador, y compara recuentos e identificadores (161 registros, 152 aceptados, 5 duplicados y 4 rechazados a las 12:00; 311, 298, 9 y 4 en la jornada). Sin las dos variables se omite, y el repositorio no guarda nada del paquete; una variable definida pero vacía cuenta como ausente, y la tarea `officialInputsCheck`, que forma parte de `check`, comprueba que no declare ningún archivo de entrada. Las variables y los archivos que nombran son entradas opcionales de la tarea `test`, así que exportarlas la ejecuta de nuevo en vez de reutilizar un resultado que no los contrastó; `replayTest` y `postgresTest` las declaran igual para el contraste del día oficial en la reproducción (`docs/cola.md`). Para ejecutarla hace falta una máquina que tenga el paquete: `./gradlew :app:test --tests dev.urgencia.app.OfficialPackageContrastTest` con las dos variables exportadas.

Las pruebas HTTP (`EventsHttpTest` con almacenes en memoria y `PostgresApplicationTest` sobre PostgreSQL) pasan por la sesión real: piden el token a `bootstrap`, abren la sesión con `Origin`, y envían cookie, `X-CSRF-Token` y `Origin` en cada escritura. No hay ninguna cabecera de prueba que elija el turno.

Límites conocidos:

- El reinicio que se prueba es el de la aplicación sobre los mismos datos, no el de los contenedores del stack.
- Las métricas `attempts` y `retries` del historial salen de las órdenes de box del turno (`docs/asignaciones.md`): `attempts` suma los envíos a camas que Asignaciones informó en cada orden y `retries` suma, por orden, esos envíos menos uno, nunca menos de 0. `overdueVisits` y `excessSeconds` se calculan sobre la cola activa (`docs/cola.md`).
- La importación del JSONL a una corrida de reproducción pasa cada línea por el adaptador y el procesador (`docs/cola.md`); `POST /api/v1/events` sigue siendo la vía de un turno en vivo. El archivo entero cuenta como una sola escritura de la sesión.
- Una fecha anterior al origen del turno no tiene límite inferior: un evento fechado antes del origen, incluso décadas antes, se aplica si su visita lo permite y no mueve el reloj, porque los límites de 86 400 segundos y 48 horas solo acotan el avance. Lo que sí se rechaza como `invalid_event` es una fecha cuyo año, en la hora con que el historial la escribe, queda antes de 0001 o desde 10000.
