# SEC-001 · Sesiones, turnos, credenciales de servicio y límites

Alcance: la frontera pública de `app` (`/api/v1`), las rutas privadas (`/internal`) de `app`,
`assignments` y `beds`, y un recurso mínimo de turno. Las pruebas viven en dos lugares:

- **JVM**: `SessionBoundaryTest`, `PublicErrorContractTest`, `ServiceCredentialTest` y
  `ServiceCredentialFilterTest`, dentro de `./gradlew check`. `SessionBoundaryTest` usa un reloj
  controlado y un almacén en memoria, y comprueba que `contracts/urgencia.openapi.yaml` declare los
  estados que recibe de las operaciones públicas ya implementadas. `PublicErrorContractTest` revisa los
  errores del propio contrato, también los de las operaciones pendientes.
- **Compose**: `qa/tests/security.py`, tarea Gradle `securityTest`. Levanta un proyecto aleatorio con
  PostgreSQL y el proxy, y solo usa datos sintéticos.

SCN-029 (falta el token CSRF o el turno es de otra sesión) corresponde a los casos
`test_scn_029_*` de `qa/tests/security.py`; `SessionBoundaryTest` lo repite en los límites exactos.

## Sesión del navegador

| ID | Qué | Dónde | Cómo se prueba |
|---|---|---|---|
| N1 | Consultar el estado inicial no crea sesión, turno ni cookie; solo entrega un permiso firmado para abrir una sesión, válido 5 minutos y un solo uso | `Sessions`, `SessionTokens` | estado del almacén idéntico antes y después; permiso alterado, vencido, repetido o usado en paralelo da 403. En Compose, una transacción retiene el candado de aperturas hasta que cinco peticiones enviadas a la vez compiten por él: el permiso abre una sola sesión, ninguna apertura se pierde del límite y ninguna petición toma antes la fila de su sesión |
| N2 | La cookie `URGENCY_SESSION` lleva 256 bits aleatorios con `HttpOnly`, `SameSite=Strict` y `Path=/`; añade `Secure` cuando el origen es HTTPS. La base guarda solo su resumen SHA-256 | `SessionApi`, `V2__sessions_and_runs.sql` | comparación exacta de atributos; búsqueda de la cookie y del token en la base y en los registros |
| N3 | Toda escritura exige un `Origin` publicado y el token CSRF de esa misma sesión, que firma el servidor con una clave propia: quien inventa una cookie no puede calcular su token | `PublicApiBoundary`, `SessionTokens` | `Origin` ausente o ajeno y token ausente, ajeno, alterado o anterior dan 403 sin cambiar datos |
| N4 | La sesión termina tras 60 minutos sin actividad o 4 horas desde su apertura, con el reloj real | `Sessions` | en JVM, un segundo antes y en el instante exacto; en Compose, envejeciendo las filas |
| N4b | Una sesión vencida con trabajo se retiene hasta 12 horas desde la última actividad. Recuperarla exige un permiso nuevo de apertura, la cookie anterior y `URGENCY_RECOVERY` firmada para ella, HttpOnly y SameSite=Strict, limitada a `/api/v1/sessions` y Secure en HTTPS. La rotación conserva las acciones y revoca el identificador anterior. Durante 5 minutos, las mismas cookies y otro permiso de apertura recuperan de nuevo el trabajo, por si se perdió la respuesta, y la sesión intermedia termina. Una sesión sin turnos disponibles no se recupera | `Sessions`, `JdbcSessionStore`, V7 y V8 | `JdbcSessionStoreTest` prueba aislamiento, vencimiento, rotación, respuesta perdida, cupo agotado y limpieza en la siguiente apertura |
| N5 | Abrir otra sesión con una vigente revoca la anterior y borra sus turnos | `Sessions` | la cookie y el token anteriores dejan de servir |
| N6 | Recargar la página o reemplazar el contenedor de `app` conserva la sesión y el token | PostgreSQL | el contenedor se recrea y la sesión responde igual |
| N7 | Un intento de apertura sin una firma vigente del servidor se rechaza sin consultar la base ni esperar candados. El par auténtico de una sesión ya terminada cuesta una lectura y tampoco espera el candado de aperturas. Quedan fuera dos casos: un permiso ya usado, cuya firma sigue siendo válida hasta que vence, sí espera ese candado; y mientras el proceso no haya leído la clave de firma por primera vez, con la base caída toda apertura da 503, también la de un permiso alterado | `Sessions` | en JVM, con el almacén caído y sin él, los permisos ausentes, alterados o vencidos y los pares de cookie y token inventados dan 403 sin ninguna transacción; el par de una sesión revocada o vencida da 403 sin tomar el candado; los dos casos excluidos tienen su comprobación. En Compose, con el candado retenido, los rechazos llegan antes de que se libere |

## Propiedad del turno

| ID | Qué | Dónde | Cómo se prueba |
|---|---|---|---|
| T1 | `GET /api/v1/runs/{runId}/evidence` responde solo a la sesión dueña. Un turno ajeno y uno inexistente dan el mismo 404 | `Sessions`, `SessionApi` | cuerpos idénticos; el dueño obtiene 200 |
| T2 | La identidad interna recibida desde fuera (`X-Run-Id`, `X-Session-Id`, `X-Service-Token`) no cambia la sesión ni el turno | `SessionGuard` | las cabeceras falsas no cambian ninguna respuesta |
| T3 | Repetir una acción (evento, escenario, avance del reloj o importación) con la misma `Idempotency-Key` devuelve su primer resultado; otro contenido da 409, también si la clave se usó para otra acción. La clave pertenece a la sesión | `Sessions`, tabla `session_action` | repetición, conflicto, la misma clave en dos sesiones y peticiones simultáneas |
| T4 | Una ruta nueva bajo `/api/v1` exige sesión salvo que se exceptúe de forma explícita | `PublicApiBoundary` | una ruta todavía no publicada da 401 sin sesión |

## Credenciales de servicio

| ID | Qué | Dónde | Cómo se prueba |
|---|---|---|---|
| C1 | Cada servicio acepta en `/internal` solo su propia credencial, en `X-Service-Token`; ausente, repetida, desconocida o de otro servicio da 403 antes de resolver la ruta | `ServiceCredentialFilter` en los tres servicios | JVM por servicio, y Compose con las credenciales reales cruzadas desde cada contenedor |
| C2 | Un servicio sin credencial configurada no acepta a nadie | `ServiceCredentialFilter` | credencial vacía o en blanco, también cuando la petición trae la misma |
| C3 | El proxy no publica `/internal`, ni siquiera con una credencial válida | configuración Nginx (OPS-001) | petición por el puerto público |

## Límites y errores

| Límite | Valor | Propiedad | Respuesta |
|---|---|---|---|
| Aperturas de sesión desde una dirección | 10 seguidas y 20 más por minuto; nunca más de 30 en un minuto | zona `openings` de `web/nginx.conf` | 429 `session_quota` con `Retry-After` |
| Aperturas de sesión, para todo el servicio | 60 por minuto | `urgency.limits.openings-per-minute` | 429 `session_quota` con `Retry-After` |
| Escrituras por sesión | 60 por minuto | `urgency.limits.writes-per-minute` | 429 `write_quota` con `Retry-After` |
| Turnos por sesión | 20 | `urgency.limits.runs-per-session` | 429 `run_quota` |
| Cuerpo de `POST /api/v1/imports` | 2 MiB con tamaño declarado, el valor del contrato | `urgency.limits.import-body` y `client_max_body_size` de Nginx | 413 `payload_too_large` |
| Cuerpo de cualquier otra petición | 16 KiB con tamaño declarado | `urgency.limits.body` | 413 `payload_too_large` |
| Espera por una fila que retiene otra transacción | 2 segundos por candado | `spring.datasource.hikari.connection-init-sql` | 503 `storage_unavailable`; el permiso de apertura no se gasta |

Salvo el de importación, los valores son parámetros de diseño, no requisitos recibidos. Los de la
aplicación se cambian en `app/src/main/resources/application.properties` o al desplegar; un valor de
`urgency.limits` que no sea positivo impide el arranque. Agotar el límite de una sesión no afecta a otra. `Retry-After` indica los
segundos que faltan para que el límite vuelva a admitir la operación; el de turnos no lo lleva porque no
depende del tiempo. Las ventanas de la aplicación son fijas: entre el final de una y el comienzo de la
siguiente caben hasta 120 escrituras seguidas de una sesión, y otras tantas aperturas en total.

Nginx reúne un cuerpo troceado y declara su tamaño antes de reenviarlo, así que el rechazo por falta de
tamaño solo alcanza a quien llame a la aplicación sin pasar por el proxy.

Bajo `/api/`, los errores de la aplicación y los del proxy tienen la forma `{"code":"…"}`, con
`Cache-Control: no-store` y sin ruta, mensaje interno ni eco de la entrada:

| Origen | Estado y código | Cómo se prueba |
|---|---|---|
| Aplicación | los que el contrato declara en cada operación, entre ellos 503 `storage_unavailable` si falla la base o vence la espera por un candado, y 503 `not_ready` en la salud | `SessionBoundaryTest` y `ApplicationTest` comprueban la forma, y el primero también que el contrato declare los estados de cada operación que ejercita |
| Proxy | 413 `payload_too_large` y 429 `session_quota`, que el contrato declara en las operaciones que los devuelven; 404 `not_found` en una ruta o un método no publicados y 502 o 504 `service_unavailable` si la aplicación no responde, que describe en su introducción | `qa/tests/security.py`: un caso por cada código; el de la aplicación detenida admite 502 o 504 |
| Proxy, en cualquier ruta | 421 `misdirected_request` si el nombre del sitio no es uno de los publicados, también en la introducción del contrato | `qa/tests/security.py` |

Excepción: una petición que el proxy o el servidor de la aplicación rechazan antes de elegir una ruta
recibe la página propia del servidor HTTP o un cuerpo vacío, sin `code`. Se prueban la falta de `Host`
(400), un carácter no admitido en la consulta (400), el método `TRACE` (405) y una dirección demasiado
larga (414); ninguna revela detalles internos. Fuera de `/api/`, la web responde con las páginas de Nginx.

## Pendiente

- El límite por dirección impide que un solo cliente agote el común, pero dos o más direcciones que
  insistan a la vez todavía pueden agotarlo. Mientras insistan, nadie más abre sesiones; las ya abiertas
  siguen funcionando. Evitarlo exige otra defensa delante del proxy.
- El proxy distingue clientes por la dirección de la conexión. Quienes comparten una, como los navegadores
  del mismo equipo en el arranque local o una red detrás de NAT, comparten también el límite. Con otro
  proxy delante hay que declarar de qué cabecera fiable sale la dirección: la publicación en AWS lo hace en
  E9 de [OPS-002](OPS-002-controls.md).
- Las escrituras se limitan por sesión y no por dirección: quien abre varias sesiones suma sus límites.
- Las lecturas no tienen límite por dirección. Una cookie con forma válida, aunque no corresponda a ninguna
  sesión, cuesta una transacción en `bootstrap` y en cada ruta que exige sesión.
- Existen los escenarios `empty`, `queue` y `saturation`. Los dos últimos cargan sus eventos en la misma
  transacción que abre el turno (`docs/cola.md`), así que si algo falla no queda turno, clave ni cuota
  gastada. `retry` y `outage` dan 422 `scenario_unavailable` mientras quien posee las camas no los cargue,
  sin gastar un turno de la cuota. El procesador de eventos, la cola, las alertas, la importación, el
  historial por turno y las órdenes de box ya existen (`docs/eventos.md`, `docs/cola.md`,
  `docs/asignaciones.md`).
- El aislamiento entre sesiones se prueba con turnos que reciben eventos por `POST /api/v1/events` (dos
  sesiones con el mismo paciente y el mismo `event_id` no comparten turno ni clave:
  `aSessionKnowsNothingOfAnotherSession` en `EventScenariosTest`, que también corre sobre PostgreSQL) y con
  turnos importados o cargados por un escenario: la evidencia de un turno de otra sesión da el mismo 404
  que un turno inexistente (`QueueHttpTest`, y `PostgresApplicationTest` sobre PostgreSQL). Las pruebas que
  mezclan la cola con las órdenes de box, también entre sesiones, están en `docs/asignaciones.md` (sección
  «Pruebas») y sus controles en `docs/security/URG-005-controls.md`.
- La autenticación del broker no forma parte de estos controles.
- Publicar con HTTPS exige declarar el origen en `urgency.allowed-origins`. La publicación en AWS lo hace en
  E10 de [OPS-002](OPS-002-controls.md).
