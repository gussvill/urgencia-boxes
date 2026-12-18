# Simulador de Camas

Camas es un servicio HTTP independiente que reproduce el sistema de camas del paquete oficial. Existe para ensayar los fallos de las asignaciones (latencia, caídas, respuestas perdidas, falta de capacidad) sin tocar el resto del sistema. Los datos son ficticios.

## Contrato oficial

Las dos rutas son las del paquete y están descritas en `contracts/camas-oficial.openapi.yaml`.

- `POST /asignar` recibe `{"paciente_id", "clave"}` y responde 200 con `{"paciente_id", "box"}`. Tarda de 0 a 6 segundos y una llamada de cada cinco responde 503. La misma clave devuelve siempre el mismo box y no duplica el efecto.
- `GET /estado` lista las asignaciones vigentes del turno como `[{"paciente_id", "box"}]`, en el orden en que se hicieron. No expone la clave y no asigna nada.

Comportamientos que el paquete no define y que este simulador fija:

| Situación | Respuesta |
| --- | --- |
| La clave ya pertenece a otra persona, o a otra visita cuando las dos llamadas nombran una, aunque la primera llamada con esa clave terminara en 503 o en falta de capacidad, o siga esperando | 409 `{"code":"key_conflict"}`, sin efecto |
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

Desde su primera llamada admitida, una clave queda ligada a la persona y a la visita de esa llamada, también cuando la llamada termina en 503, en falta de capacidad o sigue esperando. Cualquier otra persona con esa misma clave recibe 409 `key_conflict` sin efecto, y quien la usó primero puede repetirla. El vínculo se guarda con el estado del turno y sobrevive a un reinicio; cuando la clave obtiene su box, el vínculo pasa a ser la reserva.

La visita solo la nombra la extensión interna: `POST /asignar` no tiene dónde informarla. Por eso una llamada sin visita nunca es "otra visita", y las dos interfaces comparten la identidad de la clave en cualquier orden:

- Una reserva hecha por la extensión (con visita) se repite por `POST /asignar` con la misma clave y la misma persona y devuelve 200 con el mismo box. Otra persona recibe 409.
- Una reserva hecha por `POST /asignar` (sin visita) se repite por la extensión con la misma clave y la misma persona y devuelve 200 con el mismo box. La primera visita que se informa para una clave que no tenía ninguna queda ligada a ella: desde entonces otra visita recibe 409 y la liberación exige esa visita.
- Si dos visitas distintas usan la clave, la segunda recibe 409 en cualquiera de las dos interfaces.

### Liberación

- Una reserva hecha con visita (`POST /internal/v1/reservations`) se libera con su clave, su visita y su box.
- Una reserva hecha por `POST /asignar` no lleva visita, porque la ruta del paquete oficial no la tiene. Se libera por la misma ruta interna (`POST /internal/v1/reservations/{operationId}/release`, la que define `contracts/beds.openapi.yaml`) con su clave y su box. Mientras ninguna llamada haya nombrado una visita para esa clave, el simulador no compara la visita que informa quien libera: la comprueba Asignaciones, que conserva el vínculo inmutable de la visita (ver `assignmentsRelease` en `contracts/assignments.openapi.yaml`). Un box equivocado, sea cual sea el texto (de 1 a 256 caracteres), devuelve 409 `not_holder`.
- La ruta de liberación acepta como clave solo `[A-Za-z0-9_-]{1,128}`, el patrón de `operationId`. Una reserva hecha por `POST /asignar` con una clave de otro formato (por ejemplo `PAC-201:1`, que el paquete oficial admite) no puede liberarse por esa ruta y conserva su box hasta el fin del turno. El conector usa `operationId` como clave, que sí cumple el patrón.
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
| `BEDS_TEST_RUN_ID` | vacío | Turnos aceptados en el perfil compartido, separados por comas, además de los turnos de sesión |
| `BEDS_SESSION_RUNS` | `1000` | Turnos de sesión que una instancia del perfil compartido sirve a la vez. Uno nuevo por encima recibe 403 |
| `BEDS_SESSION_IDLE_MINUTES` | `360` | Minutos sin uso tras los que un turno de sesión deja de contar para el máximo. Mayor que cero |

`compose.yaml` pasa `BEDS_SEED`, `BEDS_FAST_MODE` y `BEDS_CAPACITY` a `beds` y a `beds-official`, y `BEDS_SESSION_RUNS` y `BEDS_SESSION_IDLE_MINUTES` solo a `beds`, con los valores por defecto de la tabla, y `BEDS_SCENARIO` fija el escenario de `beds-official` (`success` si no se define). Por ejemplo, `BEDS_SCENARIO=offline docker compose --profile official-qa up -d beds-official` levanta una instancia caída. Su sonda de salud es `/actuator/health/readiness` y no `/estado`, para que una instancia `offline` siga viva aunque responda 503.

## Perfiles

**Compartido** (`BEDS_SCOPE=shared`): `GET /estado` y `POST /asignar` exigen `X-Run-Id` y `X-Service-Token`, cada una una sola vez. El turno debe figurar en `BEDS_TEST_RUN_ID` o tener el nombre que da una sesión a su turno (`run-` seguido de un UUID en minúsculas, como `run-0f8fad5b-d9cb-469f-a165-70867728950e`), que ningún despliegue puede listar de antemano, o ser un UUID canónico solo, en minúsculas y sin prefijo, como el que genera la colección de Camas del plan (`0f8fad5b-d9cb-469f-a165-70867728950e`). Ese UUID ocupa un lugar de turno de sesión y solo se sirve con la credencial de servicio válida; otra forma (mayúsculas, sin guiones, entre llaves, con espacios) responde 403. Las extensiones internas aplican la misma regla a `runId`. Cualquier otra combinación responde 403 sin cuerpo y sin revelar si el turno existe. Cada turno es un simulador independiente: PAC-103 en el turno A y en el turno B no comparte reserva, clave, secuencia ni caída. El estado de cada turno vive en la tabla `beds.run_state` (una fila por turno), por lo que un reinicio conserva reservas, modo y contadores.

**Aislado** (`BEDS_SCOPE=isolated`, `BEDS_STORE=ephemeral`): solo para la red privada del perfil `official-qa`. Una instancia es un escenario, el de `BEDS_SCENARIO`. Rechaza con 403 cualquier petición que traiga `X-Run-Id` o `X-Service-Token`. No tiene credencial de servicio, así que el filtro de credenciales cierra todo `/internal/**` antes de llegar a una ruta: cualquier método y cualquier tipo de contenido responde 403 `{"code":"forbidden"}`, y las rutas internas no llegan a ejecutarse.

## Modos

Los modos son los de `contracts/beds.openapi.yaml`.

| Modo | Efecto de `POST /asignar` |
| --- | --- |
| `success` | Sin espera y sin fallos |
| `normal` | Espera de 0 a 6 s y un fallo de cada cinco |
| `fail_twice` | Cada clave nueva recibe 503 en los dos primeros intentos y se asigna en el tercero |
| `offline` | 503 en las dos rutas, antes de comprobar la identidad de la clave, y en la liberación interna |
| `lost_reply` | La reserva se hace y la respuesta se retiene 6 s: un conector que espera 3 s vence, y al repetir la clave recibe el mismo box. Con `BEDS_FAST_MODE=true` la retención es de 0,6 s y ese conector sí recibe la respuesta: para ensayar la pérdida en modo rápido hay que dividir también el plazo del conector, o usar el modo real |
| `no_capacity` | Las claves nuevas reciben 409 `no_capacity`. Las claves ya reservadas devuelven su box |

## Extensiones internas

Solo en el perfil compartido, con `X-Service-Token`. Cada llamada nombra su turno con `runId` (en el cuerpo, o en la consulta para `GET`). Si además llega `X-Run-Id`, debe coincidir. La credencial se comprueba primero (403 `{"code":"forbidden"}`), después el tipo de contenido (415 `{"code":"unsupported_media_type"}`, el esquema `Http415`) y después el cuerpo. Un tipo de contenido ilegible (`foo`, `json`) es un tipo no admitido como cualquier otro: sin credencial responde 403 y con ella 415 con ese cuerpo. El cuerpo no se lee antes de comprobar la credencial. Si el almacén del turno falla, o guarda un estado ilegible, responden 503 `temporary_failure`.

- `POST /internal/v1/simulation`: `{"runId", "mode"}` cambia el modo del turno. `sealed_absent` se rechaza con 409: el simulador no instala la barrera de cierre definitivo que el contrato exige para ese modo, y el contrato admite el 409 cuando esa garantía no se da.
- `POST /internal/v1/reservations`: `{"runId", "visitId", "operationId", "patientId"}` con `Idempotency-Key` igual a `operationId`. Devuelve `{"operationId", "box"}`, o `{"operationId", "resolution":"no_capacity"}`, o 503 `temporary_failure`.
- `GET /internal/v1/reservations/{operationId}?runId=`: `{"operationId", "box"}` o 404 `reservation_not_found`. Con el turno caído responde 503. Sin `runId` válido, o con un `operationId` fuera del patrón, responde 422 `invalid_request`, como declara el contrato.
- `POST /internal/v1/reservations/{operationId}/release`: `{"runId", "visitId", "box"}`. Solo libera el titular (204), según la sección Liberación. Una liberación atrasada nunca libera un box que ya ocupa otra visita.

## Pruebas

Los casos están en `beds/src/test/kotlin/dev/urgencia/beds` y se ejecutan con `./gradlew bedsContractTest` (o dentro de `check`):

- Los métodos `scn_020_*` cubren SCN-020 (latencia, 503 una de cada cinco, semilla, modo rápido, cabeceras en las dos rutas, aislamiento entre turnos A y B, perfil aislado).
- Los métodos `scn_021_*` cubren SCN-021 (clave única por reserva, identidad de la clave, liberación segura, respuesta perdida, falta de capacidad, conflicto de clave con otra persona, persistencia tras reinicio).
- Hay pruebas con hilos y un cerrojo para dos llamadas simultáneas con la misma clave, para el último box y para una persona con dos claves, y una prueba con un almacén que cuenta cuántas llamadas lo usan a la vez. Fallan si se quita el bloqueo del simulador o la segunda comprobación al confirmar.
- Un almacén caído, que no puede escribirse o con un estado corrupto responde 503, no 500, en las dos rutas del paquete y en las cuatro extensiones internas.
- Una prueba del módulo `app` (`BedsPrivateContractTest`) comprueba que `contracts/beds.openapi.yaml` declara todos los códigos que responden las cuatro rutas internas.

La espera del simulador se pide a una `Pause` inyectable, de modo que las pruebas del motor no duermen: solo una (`scn_020_the_pause_of_the_service_really_sleeps`) duerme 30 ms para comprobar la `Pause` real. Las pruebas HTTP sí esperan de verdad en el modo rápido (hasta 0,6 s por llamada en modo `normal`); la respuesta perdida no usa un plazo del reloj: la prueba la retiene y la libera ella misma.

`PostgresRunStoreTest` (etiqueta `recovery`) prueba `JdbcRunStore` sobre las migraciones de camas: la lista de los turnos guardados dentro de la ventana, sus edades medidas por la base y una instancia reiniciada con otra fecha que conserva las plazas. Necesita Docker, así que corre con `./gradlew recoveryTest` y no dentro de `check` ni de la cobertura. El resto de la persistencia contra PostgreSQL lo ejercita la suite de arranque con Docker Compose (`startupTest`). Esa suite exige siempre las reservas: asigna a la misma persona en dos turnos (`ops-startup` y `ops-startup-b`), vuelve a leer `GET /estado` de ambos tras reiniciar la pila con `./dev down` y `./dev up` y requiere que cada reserva siga ahí, comprueba que los ajustes del simulador llegan a los contenedores y levanta `beds-official` con un escenario `offline` y con el de por defecto.

## Limitaciones conocidas

- Una llamada ya admitida termina con el modo con que se admitió. Una llamada en modo `normal` que espera 5 s y durante ese tiempo ve el turno pasar a `offline` confirma su reserva y responde 200 al terminar, como una respuesta tardía; el modo `offline` solo afecta a las llamadas que llegan después.
- El bloqueo del simulador es único para todos los turnos y abarca el acceso al almacén. Con la base caída y un plazo de conexión de 2 s, varias llamadas simultáneas se atienden en serie, y la última puede tardar unos 2 s por cada llamada en recibir su 503.
- `POST /asignar` lee el cuerpo completo antes de comprobar la credencial y Camas no fija un tamaño máximo. El servicio solo es alcanzable desde la red privada del despliegue.
- Un `BEDS_SCENARIO` desconocido (por ejemplo `ofline`) no impide arrancar: la instancia aislada queda sana pero rechaza todo con 403. Hay que comprobar el valor al desplegar.
- El perfil compartido acepta cualquier turno con nombre de sesión a quien presente la credencial de servicio: Camas no sabe qué sesiones existen y confía en que Asignaciones solo nombre turnos que Urgencia le comunicó. Un turno nuevo guarda su estado con su primera escritura, y una instancia sirve a la vez como máximo `BEDS_SESSION_RUNS` turnos de sesión (1000 por defecto). Solo cuentan los que atendió o guardó en los últimos `BEDS_SESSION_IDLE_MINUTES` (360 por defecto): uno nuevo por encima del máximo recibe el mismo 403 que un turno no servido, un turno ocioso deja libre su plaza sin reiniciar y vuelve a servirse si hay plaza. Tras un reinicio, los turnos guardados dentro de esa ventana conservan su plaza: la base mide con su reloj cuánto hace que guardó cada uno y la instancia lo descuenta del suyo, así que una diferencia de hora entre la base y la instancia no alarga ni acorta la ventana. Un turno que dentro de la ventana solo se leyó, sin guardar nada, no está en esa lista: tras un reinicio pierde su plaza y vuelve a servirse si hay una libre. La lista guardada se vuelve a leer como mucho una vez por minuto, y si el almacén no puede leerla la petición recibe 503, no 403. El máximo acota el tamaño, no la disponibilidad: quien abra turnos de sesión sin parar desde la consola puede ocupar todas las plazas mientras siga dentro de la ventana. Las filas de `beds.run_state` no se borran nunca, de modo que un turno ocioso conserva sus reservas.
- No existe el cierre definitivo por clave (`sealed_absent`): ninguna respuesta del simulador acredita que una clave no llegará a reservar, de modo que una operación incierta no puede resolverse por esa vía.
