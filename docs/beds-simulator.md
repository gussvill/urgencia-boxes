# Simulador de Camas

Camas es un servicio HTTP independiente que reproduce el sistema de camas del paquete oficial. Existe para ensayar los fallos de las asignaciones (latencia, caídas, respuestas perdidas, falta de capacidad) sin tocar el resto del sistema. Los datos son ficticios.

## Contrato oficial

Las dos rutas son las del paquete y están descritas en `contracts/camas-oficial.openapi.yaml`.

- `POST /asignar` recibe `{"paciente_id", "clave"}` y responde 200 con `{"paciente_id", "box"}`. Tarda de 0 a 6 segundos y una llamada de cada cinco responde 503. La misma clave devuelve siempre el mismo box y no duplica el efecto.
- `GET /estado` lista las asignaciones vigentes del turno como `[{"paciente_id", "box"}]`, en el orden en que se hicieron. No expone la clave y no asigna nada.

Comportamientos que el paquete no define y que este simulador fija:

| Situación | Respuesta |
| --- | --- |
| La clave ya pertenece a otra persona o a otra visita, aunque la primera llamada con esa clave terminara en 503 o en falta de capacidad, o siga esperando | 409 `{"code":"key_conflict"}`, sin efecto |
| La persona ya tiene un box con otra clave | 409 `{"code":"patient_conflict"}`, sin efecto |
| La clave fue liberada | 409 `{"code":"key_closed"}`: una clave cerrada no se reutiliza |
| No quedan boxes | 409 `{"code":"no_capacity"}`, sin efecto. En modo `normal` la llamada consume su sorteo y su espera como cualquier otra |
| El turno está en modo `no_capacity` | 409 `{"code":"no_capacity"}`, sin efecto, sin sorteo y sin espera |
| Cuerpo que no es un objeto JSON válido (incluye claves duplicadas) | 400 `{"code":"malformed_request"}` |
| Campos distintos de `paciente_id` y `clave`, o valores que no son texto de 1 a 256 caracteres | 422 `{"code":"invalid_request"}` |
| Petición cuyo tipo no es `application/json` (otro tipo o sin tipo) | 415 sin cuerpo: es un error del cliente, no reserva y no consume sorteo ni espera. Sin credencial válida en el perfil compartido responde 403 |

`paciente_id` y `clave` aceptan cualquier texto no vacío de hasta 256 caracteres, como el esquema oficial (por ejemplo `PAC-201:1`, con espacios, tildes o `%`). El límite de 256 es la única restricción que añade este simulador: acota lo que guarda el estado del turno, y el paquete oficial no define otro. Un texto con un sustituto Unicode suelto tampoco se acepta, porque no podría guardarse sin alterarlo. Los identificadores de las extensiones internas siguen siendo `[A-Za-z0-9_-]{1,128}`, como declara `contracts/beds.openapi.yaml`.

Los conflictos se resuelven antes de sortear el fallo y antes de esperar, de modo que una clave rechazada no altera la secuencia de fallos del turno. Un turno en modo `offline` responde 503 antes de comprobar la identidad de la clave, así que no revela nada sobre ella.

### Identidad de la clave

Desde su primera llamada admitida, una clave queda ligada a la persona y a la visita de esa llamada, también cuando la llamada termina en 503, en falta de capacidad o sigue esperando. Cualquier otra persona o visita con esa misma clave recibe 409 `key_conflict` sin efecto, y quien la usó primero puede repetirla. El vínculo se guarda con el estado del turno y sobrevive a un reinicio; cuando la clave obtiene su box, el vínculo pasa a ser la reserva.

### Liberación

- Una reserva hecha con visita (`POST /internal/v1/reservations`) se libera con su clave, su visita y su box.
- Una reserva hecha por `POST /asignar` no lleva visita, porque la ruta del paquete oficial no la tiene. Se libera por la misma ruta interna (`POST /internal/v1/reservations/{operationId}/release`, la que define `contracts/beds.openapi.yaml`) con su clave y su box. El simulador no compara la visita que informa quien libera: la comprueba Asignaciones, que conserva el vínculo inmutable de la visita (ver `assignmentsRelease` en `contracts/assignments.openapi.yaml`). Un box equivocado devuelve 409 `not_holder`.
- Liberar otra vez una clave ya liberada responde 204 sin tocar a quien ocupa ahora el box. Una clave desconocida responde 404.
- Con el turno en modo `offline` la liberación responde 503 `temporary_failure` y no libera nada: es una escritura, igual que `POST /asignar`.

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
| `BEDS_SCENARIO` | vacío (`success` en Compose) | Modo inicial del perfil aislado. Con un valor desconocido Camas rechaza todo con 403 |
| `BEDS_TEST_RUN_ID` | vacío | Turnos aceptados en el perfil compartido, separados por comas |

`compose.yaml` pasa `BEDS_SEED`, `BEDS_FAST_MODE` y `BEDS_CAPACITY` a `beds` y a `beds-official` con los valores por defecto de la tabla, y `BEDS_SCENARIO` fija el escenario de `beds-official` (`success` si no se define). Por ejemplo, `BEDS_SCENARIO=offline docker compose --profile official-qa up -d beds-official` levanta una instancia caída. Su sonda de salud es `/actuator/health/readiness` y no `/estado`, para que una instancia `offline` siga viva aunque responda 503.

## Perfiles

**Compartido** (`BEDS_SCOPE=shared`): `GET /estado` y `POST /asignar` exigen `X-Run-Id` y `X-Service-Token`, cada una una sola vez. El turno debe figurar en `BEDS_TEST_RUN_ID`. Cualquier otra combinación responde 403 sin cuerpo y sin revelar si el turno existe. Cada turno es un simulador independiente: PAC-103 en el turno A y en el turno B no comparte reserva, clave, secuencia ni caída. El estado de cada turno vive en la tabla `beds.run_state` (una fila por turno), por lo que un reinicio conserva reservas, modo y contadores.

**Aislado** (`BEDS_SCOPE=isolated`, `BEDS_STORE=ephemeral`): solo para la red privada del perfil `official-qa`. Una instancia es un escenario, el de `BEDS_SCENARIO`. Rechaza con 403 cualquier petición que traiga `X-Run-Id` o `X-Service-Token`. Las rutas internas no existen: cualquier método y cualquier tipo de contenido sobre `/internal/v1/**` responde 404, como una ruta desconocida.

## Modos

Los modos son los de `contracts/beds.openapi.yaml`.

| Modo | Efecto de `POST /asignar` |
| --- | --- |
| `success` | Sin espera y sin fallos |
| `normal` | Espera de 0 a 6 s y un fallo de cada cinco |
| `fail_twice` | Cada clave nueva recibe 503 en los dos primeros intentos y se asigna en el tercero |
| `offline` | 503 en las dos rutas, antes de comprobar la identidad de la clave, y en la liberación interna |
| `lost_reply` | La reserva se hace y la respuesta se retiene 6 s (0,6 s en modo rápido): el conector vence, y al repetir la clave recibe el mismo box |
| `no_capacity` | Las claves nuevas reciben 409 `no_capacity`. Las claves ya reservadas devuelven su box |

## Extensiones internas

Solo en el perfil compartido, con `X-Service-Token`. Cada llamada nombra su turno con `runId` (en el cuerpo, o en la consulta para `GET`). Si además llega `X-Run-Id`, debe coincidir. La credencial se comprueba primero (403 `{"code":"forbidden"}`), después el tipo de contenido (415 `{"code":"unsupported_media_type"}`, el esquema `Http415`) y después el cuerpo. Si el almacén del turno falla, responden 503 `temporary_failure`.

- `POST /internal/v1/simulation`: `{"runId", "mode"}` cambia el modo del turno. `sealed_absent` se rechaza con 409: el simulador no puede certificar la ausencia de una clave.
- `POST /internal/v1/reservations`: `{"runId", "visitId", "operationId", "patientId"}` con `Idempotency-Key` igual a `operationId`. Devuelve `{"operationId", "box"}`, o `{"operationId", "resolution":"no_capacity"}`, o 503 `temporary_failure`.
- `GET /internal/v1/reservations/{operationId}?runId=`: `{"operationId", "box"}` o 404 `reservation_not_found`. Con el turno caído responde 503.
- `POST /internal/v1/reservations/{operationId}/release`: `{"runId", "visitId", "box"}`. Solo libera el titular (204), según la sección Liberación. Una liberación atrasada nunca libera un box que ya ocupa otra visita.

## Pruebas

Los casos están en `beds/src/test/kotlin/dev/urgencia/beds` y se ejecutan con `./gradlew bedsContractTest` (o dentro de `check`):

- Los métodos `scn_020_*` cubren SCN-020 (latencia, 503 una de cada cinco, semilla, modo rápido, cabeceras en las dos rutas, aislamiento entre turnos A y B, perfil aislado).
- Los métodos `scn_021_*` cubren SCN-021 (clave única por reserva, identidad de la clave, liberación segura, respuesta perdida, falta de capacidad, conflicto de clave con otra persona, persistencia tras reinicio).
- Hay pruebas con hilos y un cerrojo para dos llamadas simultáneas con la misma clave, para el último box y para una persona con dos claves, y una prueba con un almacén que cuenta cuántas llamadas lo usan a la vez. Fallan si se quita el bloqueo del simulador o la segunda comprobación al confirmar.
- Un almacén caído o con un estado corrupto responde 503, no 500.

La espera del simulador se pide a una `Pause` inyectable, de modo que las pruebas del motor no duermen: solo una (`scn_020_the_pause_of_the_service_really_sleeps`) duerme 30 ms para comprobar la `Pause` real. Las pruebas HTTP sí esperan de verdad en el modo rápido (hasta 0,6 s por llamada en modo `normal`); la respuesta perdida no usa un plazo del reloj: la prueba la retiene y la libera ella misma.

La persistencia contra PostgreSQL solo la ejercita la suite de arranque con Docker Compose (`startupTest`). Esa suite exige siempre las reservas: asigna a la misma persona en dos turnos (`ops-startup` y `ops-startup-b`), vuelve a leer `GET /estado` de ambos tras reiniciar la pila con `./dev down` y `./dev up` y requiere que cada reserva siga ahí, comprueba que los ajustes del simulador llegan a los contenedores y levanta `beds-official` con un escenario `offline` y con el de por defecto.
