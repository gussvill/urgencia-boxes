# SEC-001 · Sesiones, turnos, credenciales de servicio y límites

Alcance: la frontera pública de `app` (`/api/v1`), las rutas privadas (`/internal`) de `app`,
`assignments` y `beds`, y un recurso mínimo de turno. Las pruebas viven en dos lugares:

- **JVM**: `SessionBoundaryTest`, `ServiceCredentialTest` y `ServiceCredentialFilterTest`, dentro de
  `./gradlew check`. Usan un reloj controlado y un almacén en memoria.
- **Compose**: `qa/tests/security.py`, tarea Gradle `securityTest`. Levanta un proyecto aleatorio con
  PostgreSQL y el proxy, y solo usa datos sintéticos.

SCN-029 (falta el token CSRF o el turno es de otra sesión) corresponde a los casos
`test_scn_029_*` de `qa/tests/security.py`; `SessionBoundaryTest` lo repite en los límites exactos.

## Sesión del navegador

| ID | Qué | Dónde | Cómo se prueba |
|---|---|---|---|
| N1 | Consultar el estado inicial no crea sesión, turno ni cookie; solo entrega un permiso firmado para abrir una sesión, válido 5 minutos y un solo uso | `Sessions`, `SessionTokens` | estado del almacén idéntico antes y después; permiso alterado, vencido, repetido o usado en paralelo da 403 |
| N2 | La cookie `URGENCY_SESSION` lleva 256 bits aleatorios con `HttpOnly`, `SameSite=Strict` y `Path=/`; añade `Secure` cuando el origen es HTTPS. La base guarda solo su resumen SHA-256 | `SessionApi`, `V2__sessions_and_runs.sql` | comparación exacta de atributos; búsqueda de la cookie y del token en la base y en los registros |
| N3 | Toda escritura exige un `Origin` publicado y el token CSRF de esa misma sesión | `PublicApiBoundary` | `Origin` ausente o ajeno y token ausente, ajeno, alterado o anterior dan 403 sin cambiar datos |
| N4 | La sesión termina tras 60 minutos sin actividad o 4 horas desde su apertura, con el reloj real | `Sessions` | en JVM, un segundo antes y en el instante exacto; en Compose, envejeciendo las filas |
| N5 | Abrir otra sesión con una vigente revoca la anterior y borra sus turnos | `Sessions` | la cookie y el token anteriores dejan de servir |
| N6 | Recargar la página o reemplazar el contenedor de `app` conserva la sesión y el token | PostgreSQL | el contenedor se recrea y la sesión responde igual |

## Propiedad del turno

| ID | Qué | Dónde | Cómo se prueba |
|---|---|---|---|
| T1 | `GET /api/v1/runs/{runId}/evidence` responde solo a la sesión dueña. Un turno ajeno y uno inexistente dan el mismo 404 | `Sessions`, `SessionApi` | cuerpos idénticos; el dueño obtiene 200 |
| T2 | La identidad interna recibida desde fuera (`X-Run-Id`, `X-Session-Id`, `X-Service-Token`) no cambia la sesión ni el turno | `SessionGuard` | las cabeceras falsas no cambian ninguna respuesta |
| T3 | Repetir una acción con la misma `Idempotency-Key` devuelve su primer resultado; otro contenido da 409. La clave pertenece a la sesión | `Sessions`, tabla `session_action` | repetición, conflicto, la misma clave en dos sesiones y peticiones simultáneas |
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
| Aperturas de sesión, para todo el servicio | 60 por minuto | `urgency.limits.openings-per-minute` | 429 `session_quota` con `Retry-After` |
| Escrituras por sesión | 60 por minuto | `urgency.limits.writes-per-minute` | 429 `write_quota` con `Retry-After` |
| Turnos por sesión | 20 | `urgency.limits.runs-per-session` | 429 `run_quota` |
| Cuerpo de una petición | 16 KiB con tamaño declarado | `urgency.limits.body` | 413 |

Los valores son parámetros de diseño, no requisitos recibidos. Se cambian en
`app/src/main/resources/application.properties` o al desplegar; un valor que no sea positivo impide el
arranque. Agotar el límite de una sesión no afecta a otra.

Todo error de la API pública tiene la forma `{"code":"…"}`, sin ruta, mensaje interno ni eco de la
entrada; un fallo de la base da 503 `storage_unavailable`.

## Pendiente

- El límite de aperturas es común porque `app` solo ve la dirección del proxy: un visitante insistente
  puede impedir aperturas nuevas durante un minuto, aunque no afecta a las sesiones abiertas. Un límite
  por cliente corresponde al proxy.
- Solo existe el escenario `empty`; los demás dan 422 hasta que se incorpore la carga de eventos.
- Las pruebas de aislamiento con dos turnos cargados y el mismo paciente ficticio se hacen después de
  integrar los módulos. La cola, las asignaciones y el historial por turno todavía no existen.
- La autenticación del broker no forma parte de estos controles.
- Publicar con HTTPS exige declarar el origen en `urgency.allowed-origins`.
