# Simulador de Camas

Camas es un servicio HTTP independiente que reproduce el sistema de camas del paquete oficial. Existe para ensayar los fallos de las asignaciones (latencia, caídas, respuestas perdidas, falta de capacidad) sin tocar el resto del sistema. Los datos son ficticios.

## Contrato oficial

Las dos rutas son las del paquete y están descritas en `contracts/camas-oficial.openapi.yaml`.

- `POST /asignar` recibe `{"paciente_id", "clave"}` y responde 200 con `{"paciente_id", "box"}`. Tarda de 0 a 6 segundos y una llamada de cada cinco responde 503. La misma clave devuelve siempre el mismo box y no duplica el efecto.
- `GET /estado` lista las asignaciones vigentes del turno como `[{"paciente_id", "box"}]`, en el orden en que se hicieron. No expone la clave y no asigna nada.

Comportamientos que el paquete no define y que este simulador fija:

| Situación | Respuesta |
| --- | --- |
| La clave ya pertenece a otra persona o a otra visita | 409 `{"code":"key_conflict"}`, sin efecto |
| La persona ya tiene un box con otra clave | 409 `{"code":"patient_conflict"}`, sin efecto |
| La clave fue liberada | 409 `{"code":"key_closed"}`: una clave cerrada no se reutiliza |
| No quedan boxes (o el turno está en `no_capacity`) | 409 `{"code":"no_capacity"}`, sin efecto y sin consumir fallos |
| Cuerpo que no es un objeto JSON válido (incluye claves duplicadas) | 400 `{"code":"malformed_request"}` |
| Campos distintos de `paciente_id` y `clave`, o identificadores fuera de `[A-Za-z0-9_-]{1,128}` | 422 `{"code":"invalid_request"}` |
| Petición sin cuerpo JSON | 503 como antes: no hay nada que reservar |

Los conflictos se resuelven antes de sortear el fallo y antes de esperar, de modo que una clave rechazada no altera la secuencia de fallos del turno.

## Latencia, fallos y semilla

En modo `normal` cada llamada a `POST /asignar` consume un sorteo del turno:

- La espera es un valor determinista entre 0 y 6000 ms.
- Exactamente una llamada de cada bloque alineado de cinco falla con 503. La posición del fallo dentro del bloque se sortea con la semilla.
- Una llamada que falla no tiene efecto: repetirla con la misma clave es seguro.

La secuencia depende de la semilla y del nombre del turno, nunca de las llamadas de otro turno, y se conserva tras un reinicio (el contador de sorteos se guarda con el estado).

| Variable | Valor por defecto | Efecto |
| --- | --- | --- |
| `BEDS_SEED` | `20261216` | Semilla de la secuencia. Con el valor por defecto las dos primeras llamadas del turno de arranque no fallan |
| `BEDS_FAST_MODE` | `false` | Con `true` cada espera se divide por diez |
| `BEDS_CAPACITY` | `10` | Número de boxes, `BOX-1` a `BOX-n`. Se asigna siempre el libre de menor número |
| `BEDS_SCOPE` | vacío | `shared` o `isolated`. Con cualquier otro valor Camas rechaza todo con 403 |
| `BEDS_STORE` | vacío | `ephemeral` guarda el estado en memoria. Vacío usa la base si existe |
| `BEDS_SCENARIO` | vacío | Modo inicial del perfil aislado |
| `BEDS_TEST_RUN_ID` | vacío | Turnos aceptados en el perfil compartido, separados por comas |

## Perfiles

**Compartido** (`BEDS_SCOPE=shared`): `GET /estado` y `POST /asignar` exigen `X-Run-Id` y `X-Service-Token`, cada una una sola vez. El turno debe figurar en `BEDS_TEST_RUN_ID`. Cualquier otra combinación responde 403 sin cuerpo y sin revelar si el turno existe. Cada turno es un simulador independiente: PAC-103 en el turno A y en el turno B no comparte reserva, clave, secuencia ni caída. El estado de cada turno vive en la tabla `beds.run_state` (una fila por turno), por lo que un reinicio conserva reservas, modo y contadores.

**Aislado** (`BEDS_SCOPE=isolated`, `BEDS_STORE=ephemeral`): solo para la red privada del perfil `official-qa`. Una instancia es un escenario, el de `BEDS_SCENARIO`. Rechaza con 403 cualquier petición que traiga `X-Run-Id` o `X-Service-Token`, y no existen las rutas internas.

## Modos

Los modos son los de `contracts/beds.openapi.yaml`.

| Modo | Efecto de `POST /asignar` |
| --- | --- |
| `success` | Sin espera y sin fallos |
| `normal` | Espera de 0 a 6 s y un fallo de cada cinco |
| `fail_twice` | Cada clave nueva recibe 503 en los dos primeros intentos y se asigna en el tercero |
| `offline` | 503 en las dos rutas |
| `lost_reply` | La reserva se hace y la respuesta se retiene 6 s (0,6 s en modo rápido): el conector vence, y al repetir la clave recibe el mismo box |
| `no_capacity` | Las claves nuevas reciben 409 `no_capacity`. Las claves ya reservadas devuelven su box |

## Extensiones internas

Solo en el perfil compartido, con `X-Service-Token`. Cada llamada nombra su turno con `runId` (en el cuerpo, o en la consulta para `GET`). Si además llega `X-Run-Id`, debe coincidir. La credencial se comprueba antes de leer el cuerpo.

- `POST /internal/v1/simulation`: `{"runId", "mode"}` cambia el modo del turno. `sealed_absent` se rechaza con 409: el simulador no puede certificar la ausencia de una clave.
- `POST /internal/v1/reservations`: `{"runId", "visitId", "operationId", "patientId"}` con `Idempotency-Key` igual a `operationId`. Devuelve `{"operationId", "box"}`, o `{"operationId", "resolution":"no_capacity"}`, o 503 `temporary_failure`.
- `GET /internal/v1/reservations/{operationId}?runId=`: `{"operationId", "box"}` o 404 `reservation_not_found`. Con el turno caído responde 503.
- `POST /internal/v1/reservations/{operationId}/release`: `{"runId", "visitId", "box"}`. Solo libera el titular de la clave, la visita y el box (204). Una liberación atrasada nunca libera un box que ya ocupa otra visita.

## Pruebas

Los casos están en `beds/src/test/kotlin/dev/urgencia/beds` y se ejecutan con `./gradlew bedsContractTest` (o dentro de `check`):

- Los métodos `scn_020_*` cubren SCN-020 (latencia, 503 una de cada cinco, semilla, modo rápido, cabeceras en las dos rutas, aislamiento entre turnos A y B, perfil aislado).
- Los métodos `scn_021_*` cubren SCN-021 (clave única por reserva, liberación segura, respuesta perdida, falta de capacidad, conflicto de clave con otra persona, persistencia tras reinicio).

Ninguna prueba espera de verdad: la espera se pide a una `Pause` inyectable y las pruebas HTTP usan el modo rápido. La persistencia contra PostgreSQL solo la ejercita la suite de arranque con Docker Compose.
