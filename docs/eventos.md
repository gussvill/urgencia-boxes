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

El reloj de un turno nace a las 00:00 de `America/Santiago` del 16-12-2026. Cada evento aceptado lo lleva al máximo entre el reloj y su `fecha_hora`; uno aceptado con fecha anterior no lo retrocede. Un evento aceptable que adelantaría el reloj más de 86 400 segundos, o más de 48 horas desde el origen, se responde con 422 (`clock_advance_exceeded` o `clock_horizon_exceeded`) sin aplicar nada. Un evento rechazado no mueve el reloj y por eso no está sujeto a esos límites.

## HTTP

`POST /api/v1/events` recibe un evento del contrato y la cabecera `Idempotency-Key`. Las comprobaciones siguen este orden, y cada respuesta de error es `{"code": ...}`:

| Estado | Código | Causa |
| --- | --- | --- |
| 401 | `session_required` | No hay un turno activo para la petición |
| 415 | `unsupported_media_type` | El cuerpo no es `application/json` |
| 400 | `idempotency_key_required` | Falta la clave, está repetida o mide más de 256 caracteres |
| 413 | `payload_too_large` | El cuerpo supera 16 KiB |
| 400 | `malformed_body` | UTF-8 inválido, JSON truncado, varios objetos o claves repetidas |
| 422 | `invalid_event` | El objeto no cumple el esquema (categoría fuera de 1 a 5, inicio sin box, campos de más) |
| 409 | `idempotency_conflict` | La misma clave llegó antes con otro contenido |
| 422 | `clock_advance_exceeded`, `clock_horizon_exceeded` | Límites del reloj |
| 503 | `storage_unavailable` | La base de datos no responde; no se publica su detalle |

Con éxito responde 200 y `{"outcome": "accepted" | "duplicate" | "rejected", "reason": ...}`. Reenviar la misma clave con el mismo contenido, también después de un reinicio, devuelve la primera respuesta y no cambia nada. Los errores de validación no consumen la clave.

`GET /api/v1/history` devuelve el historial coherente del turno: revisión, hora del servidor, reloj simulado, elementos (`rejected`, `duplicate`, `box_overlap`), transiciones (secuencia creciente, visita, instante con zona, estados, motivo y correlación por evento) y métricas.

## Turno de la petición

El turno nunca sale de la petición. Las rutas lo piden a un bean `RunScope`, que debe resolver el turno activo desde la sesión autenticada. Sin ese bean, o si devuelve `null`, ambas rutas responden 401. La capa de sesiones aporta esa implementación al integrarse; las pruebas usan un `RunScope` que lee un encabezado.

## Almacenamiento

La migración `V3__process_events.sql` crea `run_state` (revisión, reloj y contadores), `received_event` (una fila por evento recibido, en orden de recepción; una fila aceptada es también la transición) y `event_action` (la respuesta de cada clave). Cada petición se aplica en una sola transacción que bloquea la fila del turno, así que los escritores de un turno se serializan. Los índices únicos parciales impiden que la base acepte un segundo original por `event_id`, una segunda entrada de una visita a un estado y un segundo titular por box.

## Pruebas con PostgreSQL

```sh
./gradlew postgresTest
```

La tarea levanta un contenedor desechable de la imagen de `compose.yaml` (necesita Docker y esa imagen ya descargada), aplica las migraciones y lo elimina al terminar. Quien no tenga Docker puede apuntar `URGENCY_TEST_POSTGRES=host:puerto` a un servidor de prueba con el administrador `postgres` sin contraseña y una base `urgency`. La tarea no forma parte de `check`: `./gradlew test` ejecuta los mismos escenarios con un almacén en memoria.

Las pruebas se identifican por escenario:

- SCN-003: `scn003_*` en `EventScenariosTest` (misma clave tras reiniciar, mismo evento con otra clave, misma clave con otro contenido, evento tardío válido).
- SCN-004: `scn004_*` en `EventScenariosTest` (alta antes del triage rechazada una vez, repetida tras reiniciar, duplicado tras el inicio, alta nueva que cierra).
- SCN-033: `scn033_*` en `EventScenariosTest` y `PostgresApplicationTest` (altas y hospitalizaciones, reingreso como visita nueva, historial idéntico tras reiniciar la aplicación).

`PostgresEventProcessorTest` repite todos los escenarios sobre PostgreSQL y añade las carreras entre escritores simultáneos y los rechazos de los índices únicos. `PostgresApplicationTest` arranca la aplicación completa dos veces sobre el mismo esquema, vacío al principio.

Límites conocidos: el reinicio que se prueba es el de la aplicación sobre los mismos datos, no el de los contenedores del stack. La suite del stack completo con sesiones se añade cuando la capa de sesiones esté integrada.
