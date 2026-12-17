# OPS-001 · Controles de seguridad del arranque local

Alcance: topología Compose de `./dev up` y `./dev down` (web, app, assignments, beds, db y los perfiles
`kafka` y `official-qa`). Cada control indica qué se exige, dónde se aplica y cómo se comprueba. Las
pruebas viven en `qa/tests/startup.py` (tarea Gradle `startupTest`), usan un proyecto Compose aleatorio
por ejecución y solo datos sintéticos.

Estado: **E** = cubierto por la suite existente; **N** = caso nuevo que debe añadir QA antes de la
implementación; **parcial** = la parte indicada como pendiente no se acredita en OPS-001. Un control
**N** no está acreditado hasta que su caso falle primero y después pase.

Regla de lectura: el **aislamiento de red** (qué contenedor puede abrir una conexión con otro) y el
**permiso de servicio** (qué petición acepta un servicio de un origen alcanzable) son controles distintos.
Que una sonda de salud responda prueba alcance de red, nunca permiso de negocio. Un rechazo HTTP
(403/404/405) prueba que el destino es alcanzable y que el servicio rechaza; no prueba aislamiento.

## Superficie pública (proxy web)

| ID | Qué | Dónde | Cómo se prueba | Estado |
|---|---|---|---|---|
| P1 | Único puerto publicado `127.0.0.1:8080`, solo en `web` | servicio `web` | `PortBindings` de web igual a ese par; vacío en todos los demás servicios | E |
| P2 | `/healthz`, `/` y `GET /api/v1/health` responden; la salud pública devuelve solo `{"status":"ok"}` | configuración Nginx y `app` | estado 200; página base con HTML; igualdad exacta del cuerpo JSON | E |
| P3 | Denegar rutas internas, Actuator y Camas desde el proxy | configuración Nginx | `GET /internal/v1/assignments`, `GET /actuator/health`, `GET /estado`, `POST /asignar` y `POST /api/v1/health` dan 403, 404 o 405 | E |
| P4 | Denegar sondas de Actuator anidadas y métodos no admitidos en la salud pública | configuración Nginx | `GET /actuator/health/readiness` y `DELETE /api/v1/health` dan 403, 404 o 405. Con `app` detenido y confirmado fuera de ejecución, `GET /api/v1/health` da 502 o 504 y `POST` y `DELETE` siguen dando 404: la denegación es del proxy, no del servicio | E |
| P5 | Ninguna respuesta refleja cabeceras internas | Nginx y servicios | ninguna respuesta HTTP de la suite contiene las cabeceras `X-Run-Id` ni `X-Service-Token` | E |
| P6 | Atender solo los nombres publicados, `127.0.0.1:8080` y `localhost:8080`, para que un nombre DNS reasignado a la dirección local no alcance la consola ni la API | configuración Nginx | con cuatro valores de `Host` ajenos (dominio con y sin puerto, dominio que empieza por la dirección local y nombre interno `app:8080`), `/`, `/healthz` y `GET /api/v1/health` dan 421; con `localhost:8080` dan 200. El proxy reenvía `Origin` sin validarlo: compararlo con los orígenes publicados corresponde al servicio y lo acredita N3 de [SEC-001](SEC-001-controls.md) | E |

## Redes: alcance efectivo

| ID | Qué | Dónde | Cómo se prueba | Estado |
|---|---|---|---|---|
| R1 | Cada servicio se une solo a sus redes (web: edge, api; app: api, app_data, dispatch, events; assignments: dispatch, assignments_data, simulation; beds: simulation, beds_data; db: app_data, assignments_data, beds_data; kafka: events; beds-official: official_qa) | `compose.yaml` | conjunto exacto de redes por contenedor inspeccionado | E |
| R2 | Toda red salvo `edge` es interna | `compose.yaml` | atributo `Internal` de cada red unida a un contenedor del proyecto | E |
| R3 | Alcance de red permitido: web→app, app→assignments, assignments→app, assignments→beds | contenedores en marcha | readiness `UP` desde el origen en cada par. Prueba solo alcance: la autorización de cada flujo es materia de R5 y H1 | E |
| R4 | Aislamiento de red efectivo entre pares sin red común: web→assignments, web→beds, web→db, app→beds, beds→app, y app→db por las direcciones de db en `assignments_data` y `beds_data` | contenedores en marcha | antes se exige conexión en controles positivos (web→app, app→assignments, beds→assignments); después, desde el origen, el intento hacia el nombre del destino y hacia cada una de sus direcciones IP falla solo por resolución, conexión rechazada o plazo agotado dentro de un tiempo acotado. Cualquier conexión establecida, aunque responda 403, hace fallar el caso; un fallo de otra clase es inconcluso y también falla. No cubre pares que comparten red (ver R5) | N |
| R5 | Pares que comparten red no están aislados por red y dependen del permiso de servicio: assignments↔beds en `simulation` (TCP en ambos sentidos), app↔assignments en `dispatch`, web↔app en `api`, app↔kafka en `events` (perfil `kafka`) y cada backend→db en su red `*_data` | `compose.yaml`, servicios `web`, `app`, `assignments`, `beds`, `db` y `kafka` | assignments→beds: H1. Backend→db: D2 y D3. La credencial de servicio en app→assignments, en la devolución assignments→app y en assignments→beds la acreditan C1 y C2 de [SEC-001](SEC-001-controls.md), que también rechaza en `/internal` de assignments toda credencial que no sea la suya, la de beds incluida. Pendiente y no acreditado: la autenticación del broker | E (parcial) |
| R6 | Ni db ni kafka publican puertos al host | `compose.yaml` | `PortBindings` vacío en ambos contenedores | E |

## Imágenes, contenedores y persistencia

| ID | Qué | Dónde | Cómo se prueba | Estado |
|---|---|---|---|---|
| V1 | Un único volumen `<proyecto>_pgdata` montado en `/var/lib/postgresql` | servicio `db` | mismo nombre de volumen en ambos arranques y con perfil `kafka` | E |
| V2 | Centinela e historial Flyway se conservan entre arranques | esquemas de la base | centinela legible y `version,checksum` idénticos; ninguna migración fallida | E |
| V3 | Parar no borra datos | `./dev down` | tras `./dev down` no queda ningún contenedor del proyecto, el volumen sigue presente, la salida no contiene valores secretos y tras un nuevo `./dev up` el centinela y el historial siguen iguales | N |
| V4 | web, app, assignments, beds y beds-official con usuario 10001, raíz de solo lectura, `cap_drop: ALL`, sin capacidades añadidas ni modo privilegiado. db y kafka usan imágenes de terceros y quedan fuera de este control | imágenes y `compose.yaml` | atributos `User`, `ReadonlyRootfs`, `CapDrop`, `CapAdd` y `Privileged` del contenedor inspeccionado | E |
| V5 | Los temporales de esos mismos servicios se escriben solo en un `tmpfs` montado en `/tmp` | `compose.yaml` | el contenedor inspeccionado declara un `tmpfs` en `/tmp` (sintaxis corta o larga), ningún otro `tmpfs` ni montaje escribible, y los montajes de `/run/secrets` son de solo lectura | N |
| V6 | Las imágenes base de las cuatro imágenes propias se fijan por versión y digest | Dockerfiles de app, assignments, beds y web | cada `FROM` contiene etiqueta de versión y `@sha256:`; un caso por Dockerfile | N |

## Secretos

| ID | Qué | Dónde | Cómo se prueba | Estado |
|---|---|---|---|---|
| S1 | Siete valores aleatorios distintos, de 24 o más caracteres imprimibles, fuera del checkout, en un directorio del usuario sin permisos de grupo ni de otros | directorio indicado por `URGENCY_SECRETS_DIR` | conjunto exacto de archivos, modo del directorio, ausencia de enlaces simbólicos, longitud y unicidad. El directorio por defecto, usado sin `URGENCY_SECRETS_DIR`, no lo ejercita la suite | E (parcial) |
| S2 | Los valores se reutilizan al reiniciar | `./dev up` repetido | mismos valores en cada arranque | E |
| S3 | Cada servicio recibe por configtree en `/run/secrets` solo las claves que necesita | `compose.yaml` | conjunto exacto de destinos montados por servicio (ninguno en beds-official) y lectura de cada archivo por el usuario del contenedor | E |
| S4 | Volumen existente con credenciales faltantes: arranque fallido, sin regenerar y volumen intacto | `./dev up` | retirar `db-app`, `./dev up` falla, el archivo no se recrea y el volumen sigue presente | E |
| S5 | Ningún valor en registros, entorno de contenedor ni respuestas | salida de `./dev`, configuración de contenedores, HTTP | búsqueda de cada valor en la salida de cada arranque (también el fallido), en la configuración inspeccionada y en cada respuesta | E |
| S6 | Ningún secreto dentro de una imagen | construcción de imágenes y Dockerfiles | historial y configuración de las cuatro imágenes sin ningún valor generado, ninguna capa que copie `/run/secrets` y, en un contenedor sin red ni montajes, `/run/secrets` ausente o vacío; si el directorio no se puede listar, el caso falla | E |

## Roles de base de datos

| ID | Qué | Dónde | Cómo se prueba | Estado |
|---|---|---|---|---|
| D1 | Pares esquema/rol `urgency/urgency_app`, `assignments/assignments_app`, `beds/beds_app` con Flyway por esquema | provisión idempotente | consulta con el rol propietario sobre su historial y su centinela | E |
| D2 | Lectura y escritura en esquemas ajenos rechazadas por separado | privilegios de la base | `SELECT` e `INSERT` cruzados dan SQLSTATE `42501` | E |
| D3 | `PUBLIC` sin privilegio de creación en `public` ni en los esquemas de servicio | provisión y migraciones `V1` | `CREATE TABLE` en `public` y en cada esquema ajeno con cada rol de servicio da `42501` | N |
| D4 | El administrador solo se usa en la provisión | provisión y servicios | la suite comprueba que cada rol propietario opera su esquema (D1), que los servicios montan solo sus claves de destino (S3), que el origen del montaje de `spring.datasource.password` es el archivo `db-*` del propio servicio y que `installed_by` en el historial Flyway es su rol. No se afirma el origen de los montajes de credenciales de servicio (`service.*`) | E (parcial) |

## Perfiles y permisos de servicio

| ID | Qué | Dónde | Cómo se prueba | Estado |
|---|---|---|---|---|
| K1 | Base sin broker; `kafka` solo con `URGENCY_KAFKA_ENABLED=true` y solo en red `events` | `compose.yaml` y `./dev up` | inventario de cinco servicios y luego seis; variable reflejada en app; redes según R1 | E |
| K2 | Urgencia sigue disponible sin assignments, beds ni kafka | servicio `app` | con esos servicios detenidos y confirmados fuera de ejecución, la readiness de app y `GET /api/v1/health` por el proxy siguen respondiendo | N |
| Q1 | `official-qa`: `beds-official` efímero, `BEDS_SCOPE=isolated`, escenario fijado al desplegar con `BEDS_SCENARIO` (`success` si no se define), solo red `official_qa`, sin puertos, secretos ni base de datos (y por tanto sin Flyway); salud por `/actuator/health/readiness`, para que un escenario `offline` siga vivo | `compose.yaml` | inventario, variables (incluido `BEDS_SCENARIO`), ausencia de montajes de secretos y de datasource, una reserva por `POST /asignar` desde la red `official_qa` con el escenario por defecto y un 503 en `GET /estado` con `BEDS_SCENARIO=offline`. Las pruebas de `beds` añaden que otro almacén, un escenario desconocido o un `BEDS_SCOPE` desconocido dan 403 en ambas rutas | E |
| H1 | En `shared`, `GET /estado` y `POST /asignar` exigen `X-Run-Id` y `X-Service-Token` válidos | servicio `beds` | desde assignments, cinco combinaciones ausentes o erróneas dan 403 en ambas rutas sin revelar datos. Las pruebas de `beds` añaden que repetir cualquiera de las dos cabeceras da 403 en ambas rutas | E |

## Limitaciones conocidas

- El perfil `kafka` no tiene almacenamiento durable. El broker guarda sus registros en el
  directorio que fija `KAFKA_LOG_DIRS`, dentro del contenedor, sin volumen: temas, mensajes y posiciones de consumo
  se pierden cuando el contenedor se elimina o se recrea, lo que incluye `./dev down`. En OPS-001 ningún
  servicio publica ni consume mensajes, por lo que no hay datos en riesgo. Antes de depender del broker,
  MSG-001 debe decidir entre un volumen propio y la reconstrucción desde la base de datos.
- Las etiquetas `:local` se mueven solo después de construir las cuatro imágenes. Si una construcción
  falla, las anteriores quedan intactas. El cambio de las cuatro etiquetas no es atómico: una
  interrupción entre dos de ellas aún puede mezclar versiones, y se corrige repitiendo `./dev up`.

## Fuera de alcance

La reentrega (MSG-001) y la asignación de box de extremo a extremo (URG-005) no se acreditan aquí. La
asignación de Camas (`POST /asignar`, URG-004) se ejercita en la suite de arranque con reservas reales en
dos turnos, pero la conciliación y los reintentos de Asignaciones no se dan por probados. La autenticación
del broker (R5) tampoco se acredita. La autorización por credencial de servicio en las rutas internas se
comprueba en [SEC-001](SEC-001-controls.md), no en esta suite.
