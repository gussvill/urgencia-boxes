# Urgencia y asignación de boxes

Servicio para la urgencia de un hospital ficticio. Registra los eventos de cada visita, ordena la cola de atención, sube la categoría de quien espera más del doble de su objetivo, emite alertas y pide boxes a un sistema de camas que falla y tarda. Lo forman tres servicios Kotlin independientes (Urgencia, Asignaciones y el simulador de Camas), una base PostgreSQL, un consumidor Kafka opcional y una consola React que opera la cola, los eventos, el reloj, la importación de un día, los boxes, la recuperación y los casos CA1 a CA6 y R7. Todos los datos son ficticios.

| Documento | Contenido |
| --- | --- |
| `docs/setup.md` | Arranque local con Docker Compose, claves, perfiles, comprobación y parada |
| `docs/eventos.md` | Reglas de visita, reloj virtual, cortes del historial e idempotencia |
| `docs/cola.md` | Objetivos, ascensos, alertas, cola y reproducción de un día |
| `docs/asignaciones.md` | Órdenes de box, reintentos, dudas, protección del turno y conciliación |
| `docs/beds-simulator.md` | Simulador de Camas, modos, latencia y fallos |
| `docs/mensajeria.md` | Entrega de eventos por Kafka |
| `docs/consola.md` y `docs/operacion.md` | Consola, casos y recuperación |
| `docs/security/` | Controles de seguridad de cada tarea |
| `docs/aws.md` | Publicación en AWS, costos, reversión y desmontaje |
| `docs/trazabilidad.md` | Los 15 requisitos y los 40 escenarios con sus casos de prueba y su evidencia |
| `docs/imagenes.md` | Inventario de las imágenes que se construyen, se ejecutan y se publican |
| `qa/accessibility/manual-review.md` | Guía para revisar la accesibilidad a mano |
| `docs/defensa.md` | Guion de la defensa con sus comandos |

## Inicio rápido

Requisitos: JDK 21, Node.js 24 o posterior con npm, Python 3.11 o posterior, Bash y Docker Engine con Compose v2 y buildx. Las imágenes base se traen una vez, como explica `docs/setup.md`.

```sh
./dev up      # compila, construye las imágenes, genera claves locales y levanta todo
curl -fsS http://127.0.0.1:8080/api/v1/health
./dev down    # detiene los contenedores y conserva los datos
```

La consola queda en `http://127.0.0.1:8080`. «Abrir turno» crea la sesión. En «Escenarios», «Otro turno» con «Ejemplo aislado de las 11:05» carga la cola de CA1 y «Casos» ejecuta cada criterio con su evidencia. El caso «Jornada completa» queda bloqueado en este arranque, porque necesita el archivo oficial del día (ver «Limitaciones reales»).

## Verificación local

Se probó con JDK 21, Gradle 9.8.2 mediante el Wrapper, Node.js 26.15 y npm 12.2. La primera instalación necesita acceso a los registros de dependencias. Ejecuta desde la raíz del repositorio.

Sin Docker:

```sh
./gradlew clean check assemble webCheck moduleEvidence --task-id=URG-001
```

Gradle compila Kotlin, ejecuta JUnit y las pruebas HTTP con puertos efímeros. El control web instala las versiones de `package-lock.json`, ejecuta Vitest, ESLint y TypeScript estricto y construye la aplicación con Vite. Los mínimos de líneas y ramas son del 80 % por capa. Los informes se generan en `build/reports/kover/report.xml` y `web/coverage/coverage-summary.json`. `check` incluye `TraceabilityMatrixTest`, que falla si la matriz de `docs/trazabilidad.md` omite un escenario o nombra un caso que no existe.

Todas las suites de esta revisión, con Docker:

```sh
./gradlew clean check assemble webCheck moduleEvidence --task-id=URG-006
```

`./gradlew e2eTest` opera la consola en un navegador real sobre el producto completo y suma las fallas distribuidas, que corren en segundo plano sobre sus propias pilas (ver `docs/consola.md`). Necesita lo mismo que `startupTest` (Docker con Compose y las imágenes base en la caché, según `docs/setup.md`), el puerto 8080 libre, `playwright-core` y el navegador de la tabla, y los dos archivos del paquete oficial de la jornada, porque reproduce ese día en la consola. Si falta alguna pieza, la suite falla y no se omite.

Las piezas de la tabla no son dependencias del proyecto y se instalan aparte. El comando de todas las suites las necesita todas:

| Pieza | Variable | Valor por defecto |
| --- | --- | --- |
| Carpeta `node_modules` con `playwright-core` 1.60.0 (`e2eTest` y `accessibilityTest`) y `@axe-core/playwright` 4.14.1 (`accessibilityTest`) | `URGENCY_E2E_MODULES` | `/opt/qa/node_modules` |
| Carpeta `node_modules` con `newman` 6.2.3 (`newmanTest`) y `ajv` 6.15.0 y `yaml` 2.9.1 (`contractTest`) | `QA_NODE_MODULES` | `/opt/qa/node_modules` |
| Ejecutable de Chrome Headless Shell (`e2eTest` y `accessibilityTest`) | `URGENCY_E2E_BROWSER` | `/opt/chrome-headless-shell-linux64/chrome-headless-shell` |
| JSONL de eventos del paquete oficial (`e2eTest` y `newmanTest`) | `URGENCY_OFFICIAL_EVENTS` | Ninguno |
| Ejemplos de aceptación del paquete oficial (`e2eTest` y `newmanTest`) | `URGENCY_OFFICIAL_EXAMPLES` | Ninguno |
| `k6` 2.4.0 (`loadTest` y `stressTest`) | `PATH` | Ninguno |

Los valores por defecto son las rutas de la imagen de pruebas. Los archivos del paquete oficial no tienen valor por defecto, porque ninguno entra al repositorio: las pruebas de Kotlin que los leen se omiten si faltan, y `e2eTest` y `newmanTest` fallan. En otro equipo, instala los módulos y el navegador en una carpeta fuera del repositorio y define las variables con rutas absolutas. Las dos variables de módulos pueden apuntar a la misma carpeta. El segundo comando informa dónde deja el navegador. Las versiones son las de la imagen de pruebas, donde corren las suites; esta instalación no se ha ensayado en un equipo nuevo. `k6` se obtiene de las versiones publicadas de `grafana/k6` en GitHub.

```sh
npm install --prefix "$HOME/urgencia-e2e" playwright-core@1.60.0 @axe-core/playwright@4.14.1 newman@6.2.3 ajv@6.15.0 yaml@2.9.1
"$HOME/urgencia-e2e/node_modules/.bin/playwright-core" install chromium-headless-shell
export URGENCY_E2E_MODULES="$HOME/urgencia-e2e/node_modules"
export QA_NODE_MODULES="$HOME/urgencia-e2e/node_modules"
export URGENCY_E2E_BROWSER="<ruta del ejecutable instalado>"
export URGENCY_OFFICIAL_EVENTS="<ruta del archivo de eventos>"
export URGENCY_OFFICIAL_EXAMPLES="<ruta del archivo de ejemplos de aceptación>"
./gradlew e2eTest
```

El catálogo de verificación acumula las pruebas de cada tarea y sus dependencias: URG-001, OPS-001 (`startupTest`), SEC-001 (`securityTest`, descrita en `docs/security/SEC-001-controls.md`), URG-002 (`postgresTest`, descrita en `docs/eventos.md`), URG-003 (`queueTest` y `replayTest`, descritas en `docs/cola.md`), URG-004 (`bedsContractTest`, descrita en `docs/beds-simulator.md`), URG-005 (`assignmentTest` y `recoveryTest`, descritas en `docs/asignaciones.md`), MSG-001 (`integrationTest`, descrita en `docs/mensajeria.md`), WEB-001 (`componentTest` y `e2eTest`, descritas en `docs/consola.md`), WEB-002 (`acceptanceTest` y `sessionTest`, descritas en `docs/operacion.md`), OPS-002 (`infrastructureTest`, descrita en `docs/aws.md`), QA-001 (`architectureTest`, `contractTest`, `mutationTest` y `newmanTest`), QA-002 (`accessibilityTest`, `loadTest` y `stressTest`, descritas más abajo) y URG-006 (`cleanCloneTest` e `imageInventoryTest`, con el inventario de `docs/imagenes.md`). `startupTest`, `securityTest`, `postgresTest`, `recoveryTest`, `integrationTest`, `e2eTest`, `newmanTest`, `contractTest`, `infrastructureTest`, `accessibilityTest`, `loadTest` y `stressTest` necesitan Docker; `bedsContractTest`, `queueTest`, `replayTest`, `assignmentTest`, `componentTest`, `acceptanceTest`, `sessionTest`, `architectureTest`, `mutationTest` y `cleanCloneTest` no, e `imageInventoryTest` solo usa el comando de Docker Compose, sin su servicio. La selección URG-006 reúne las suites de todas las tareas. Pedir una selección desconocida detiene la compilación. El registro de tareas requeridas en `runs/` sirve para diagnóstico local.

El contraste con el día oficial del desafío necesita sus dos archivos, que no están en el repositorio. Sin ellos esas pruebas se omiten; con ellos se ejecutan así:

```sh
export URGENCY_OFFICIAL_EVENTS=<ruta del archivo de eventos>
export URGENCY_OFFICIAL_EXAMPLES=<ruta del archivo de ejemplos de aceptación>
./gradlew :app:test --tests dev.urgencia.app.OfficialPackageContrastTest replayTest postgresTest
```

`postgresTest` importa el mismo día sobre PostgreSQL y necesita Docker; las otras dos no.

QA-002 añade `accessibilityTest`, `loadTest` y `stressTest`, y suma a `e2eTest` las fallas distribuidas. Todas necesitan Docker. Sus pilas son proyectos Compose propios en un puerto local que elige Docker, así que no ocupan el 8080; los recorridos de consola de `e2eTest` sí lo usan:

- `accessibilityTest` ejecuta axe-core con `@axe-core/playwright` en el navegador de `e2eTest`, en escritorio y en un teléfono, sobre cinco estados de la consola y con un control negativo. Falla ante una violación grave o crítica. Lo que solo puede revisar una persona está en `qa/accessibility/manual-review.md` y no se ha hecho (ver «Limitaciones reales»).
- `loadTest` lee las colas de dos turnos ficticios aislados con diez lectores de k6 durante 60 s medidos, y `stressTest` sube a 10, 20 y 30 lectores durante 30 s cada vez mientras se escribe y exige que diez lectores recuperen los mismos umbrales. Necesitan `k6` en el `PATH`.
- Las tres comparten una sola corrida de unos 300 s sobre una pila propia (`qa/isolated/shared.py`), que la compilación lanza en segundo plano en cuanto están listos los JAR y la consola. Pedir una sola de ellas ejecuta la corrida completa. Las fallas distribuidas (`qa/isolated/distributed.py`) corren igual, unos 300 s más sobre otra pila, y `e2eTest` las espera al final.
- Los informes JUnit quedan en `build/suite-reports` y el detalle de cada corrida, en `build/qa/isolated`.

La compilación ejecuta los módulos en paralelo con cuatro trabajadores (`gradle.properties`), y las tres pruebas de mutación de PIT van una después de otra; `e2eTest` corre después de ellas, para que el navegador no comparta las CPU con PIT. Una suite que pasa imprime solo su resumen; los casos quedan en su informe JUnit y la salida de PIT, en `build/reports/pitest/pitest.log` de cada módulo.

## Arranque de desarrollo

Usa una terminal por servicio. Cada proceso escucha en la interfaz local y expone `GET /actuator/health`.

| Proceso | Comando | Puerto |
| --- | --- | --- |
| Urgencia | `./gradlew :app:bootRun` | 8080 |
| Simulador de camas | `./gradlew :beds:bootRun` | 8081 |
| Asignaciones | `./gradlew :assignments:bootRun` | 8082 |

```sh
curl --fail http://127.0.0.1:8080/actuator/health
curl --fail http://127.0.0.1:8081/actuator/health
curl --fail http://127.0.0.1:8082/actuator/health
cd web && npm ci && npm run dev
```

La consola trabaja solo con datos ficticios. Evita ingresar datos personales.

## Publicación en AWS

La demo se publica en <https://d33t3a180j6sf9.cloudfront.net> durante la evaluación, hasta 10 días. Fuera de ese plazo la dirección está cerrada. El caso «Jornada completa» queda bloqueado en ella, porque el archivo oficial no se publica.

La infraestructura está definida en `infra/`. `./gradlew infrastructureTest` la revisa sin red ni credenciales y ensaya la máquina con contenedores locales, por lo que necesita Docker. La guía [docs/aws.md](docs/aws.md) reúne los costos en CLP con su límite por fase, las autorizaciones, la reversión y el desmontaje.

La demo corre en una sola máquina con el mismo Docker Compose. Todos los días a las 05:00 de Chile sus datos vuelven al estado inicial, y la máquina se elimina sola un cuarto de hora antes de la fecha de retiro.

## Modelo de estados

Una visita avanza con cada evento aceptado y cada estado se alcanza una vez. Una visita cerrada solo admite una `llegada`, que abre otra visita.

| Evento | Desde | Hacia |
| --- | --- | --- |
| `llegada` | sin visita abierta | `waiting_triage` |
| `triage` (categoría 1 a 5) | `waiting_triage` | `waiting` |
| `inicio_atencion` (con box) | `waiting` | `in_care` |
| `alta` | `in_care` | `discharged` |
| `hospitalizacion` | `in_care` | `hospitalized` |

Un evento cuyo origen no es el estado actual se rechaza con `invalid_transition`, y uno fechado antes del último del mismo paciente, con `time_regression`. Un `event_id` repetido con el mismo contenido es `duplicate` y con otro contenido se rechaza con `event_id_conflict`. Rechazos y duplicados no crean transiciones, no mueven el reloj y no abren reservas. La categoría efectiva de C5, C4 y C3 sube una sola vez a la inmediata superior un segundo después de esperar el doble de su objetivo (0, 600, 3600, 7200 y 14400 segundos para C1 a C5), y el historial guarda el motivo.

Una orden de box nace en Urgencia para la primera visita elegible de la cola y espera en `transport_pending` hasta que Asignaciones la recibe. En `processing` tiene a lo sumo tres envíos a Camas con la misma clave y el mismo paciente, de 3 segundos cada uno. Termina en `reserved` con resolución `confirmed` cuando Camas nombra a su titular, o en `pending` con una de tres resoluciones: `uncertain` si se agotaron los envíos sin titular o fallaron tres verificaciones consecutivas tras un envío incierto (la visita sigue en la cola, bloqueada para otra orden, con una alerta `pending_box`), `no_capacity` si Camas no tenía boxes y no había duda previa (la visita puede pedir otra orden) y `permanent_error` si Camas rechazó la petición misma. Una duda solo termina con un titular inequívoco o con el inicio manual de la atención. Los demás estados del contrato están en `docs/asignaciones.md`.

La caída total de Camas y las respuestas 503 tienen recorridos distintos. Ante el silencio de ambas rutas, tras el primer envío incierto y tres consultas fallidas, la orden queda pendiente. Al volver el servicio, «Conciliar» consulta el titular con la misma clave. Una respuesta vacía mantiene la incertidumbre. Si hay una ocupación manual, la orden y la cola muestran `conflict` hasta que se desocupe el box. El historial conserva los conflictos y los ascensos detectados. Un inicio de atención tardío corrige la categoría mostrada según la espera real.

La protección de cada turno se abre con dos órdenes seguidas agotadas, o con una durante una caída simulada. Abierta, no se envía nada. La primera sonda se admite 30 segundos reales después y solo una lectura válida de Camas la cierra. La pausa y la reanudación son acciones explícitas: restaurar Camas no reanuda nada.

## Continuidad de la demostración

La sesión vence tras 60 minutos de inactividad o 4 horas desde la apertura. El reloj simulado es independiente. Durante las 12 horas siguientes a la última actividad real, «Abrir turno» permite recuperar el trabajo desde el mismo navegador con ambas cookies y un permiso nuevo de apertura. Se rotan las credenciales y se conservan las claves de idempotencia, órdenes y evidencias. Si la respuesta se pierde, las mismas cookies vuelven a recuperarlo durante 5 minutos. Una sesión que ya usó sus 20 turnos no se recupera: «Abrir turno» empieza una limpia. Abrir otra sesión desde una sesión vigente la reemplaza deliberadamente. Perder las cookies o reiniciar los datos de la demo impide recuperar el turno. Para uso real haría falta identificar al operador y gestionar la conciliación y la retención conjunta en los tres servicios.

La evidencia de cada caso en vivo conserva su primera revisión terminal. El caso «Jornada completa» valida la huella del archivo original, las posiciones y recepciones del mediodía y la secuencia de saturaciones contra la referencia oficial. Los detalles están en `docs/operacion.md`.

## Importación de eventos

Cada línea del JSONL es un único objeto JSON. El adaptador Kotlin (`JsonlEventAdapter`) conserva todos los campos originales, separa la hora recibida del evento normalizado y mantiene los números exactos. Lee `fecha_hora` con el formato local `yyyy-MM-ddTHH:mm` en `America/Santiago`, sin zona explícita y sin segundos. La API exige segundos y desplazamiento, por eso `2026-12-16T11:05` se convierte en `2026-12-16T11:05:00-03:00` y `2026-06-15T10:00` en `2026-06-15T10:00:00-04:00`. También acepta la forma con segundos y desfase explícito cuando el desfase es el de `America/Santiago` en ese instante: `2026-12-16T00:00:00-03:00` es el mismo evento que `2026-12-16T00:00`, y la hora recibida se conserva tal cual. Otro desfase (`2026-12-16T00:00:00-04:00`, `Z`) se rechaza, y la importación responde 422 `invalid_import`. El desfase también separa los dos instantes de una hora que el cambio de horario repite. El adaptador rechaza fechas imposibles, precisión distinta, otras zonas explícitas, horas locales sin zona ambiguas o inexistentes por cambio de horario (por ejemplo `2026-04-04T23:30` y `2026-09-06T00:30`), líneas truncadas, objetos adicionales, varias líneas y claves repetidas en cualquier nivel. Las horas históricas cuyo desplazamiento local tiene segundos, como `1900-01-12T17:30` (UTC-04:42:45), se escriben en UTC (`1900-01-12T22:12:45Z`) para el mismo instante, y la hora recibida se conserva. `EventTime.parse` sigue aceptando solo desplazamiento explícito sin segundos en el desplazamiento. El adaptador solo normaliza cada línea. La secuencia la valida el procesador de eventos que describe `docs/eventos.md`, sobre los eventos que recibe por la API; la importación de un día completo a una corrida de reproducción es `POST /api/v1/imports` y se describe en `docs/cola.md`.

La importación normaliza únicamente `fecha_hora`. Los demás campos, incluidas las cadenas de metadatos, se conservan tal como se decodifican, como unidades UTF-16 en memoria. Las pruebas lo comprueban con un sustituto aislado escrito como escape JSON (`\ud800`), que mantiene su unidad original, y con un par válido (`\ud835\udd18`), que mantiene el punto de código completo. La comprobación termina antes de volver a serializar el evento, así que no hay garantía sobre la serialización posterior de esas cadenas.

Los datos de prueba de `app/src/test/resources/fixtures/` son sintéticos y fueron generados por un asistente de IA. No se escribieron a mano ni provienen del paquete del desafío.

### Referencias del desafío

El paquete del desafío no se incluye en el repositorio, porque no hay términos que autoricen su redistribución. Los cinco archivos recibidos se identifican solo por nombre y huella SHA-256.

| Archivo | SHA-256 |
| --- | --- |
| `LEEME.txt` | `da6dea7778281f07e4613d8fce83428342c5041f9af866835f8b62a4042bdcd5` |
| `ejemplos_aceptacion.json` | `96b75c75c430c0f2079fed652e9558d5907a473ff77969c4dfb68ac4bd23657f` |
| `eventos.jsonl` | `d761bac06bd5575e1243024000c818ae117b76e87e60a0543196bd2ac35a85e7` |
| `sistema_camas_simulado.md` | `c54aad37d42c45385d31ad129bd87c30e96567921f064f3393eadd5e9d9b808b` |
| `tiempos_objetivo.json` | `2b904cf322d890bfc8d729b11b1651f5b28957016ac33748d19a390c0864c487` |

### Cortes y discrepancias

Los ejemplos oficiales de `ejemplos_aceptacion.json` incluyen el caso aislado de las 11:05, la cola, los duplicados y los rechazos hasta las 12:00 inclusive, además de las 11 alertas de saturación de toda la jornada. Los totales al cierre y las 46 personas en espera a las 18:37 son cálculos independientes a partir de `eventos.jsonl`.

| Corte | Alcance | Resultado de referencia |
| --- | --- | --- |
| 11:05 | Ocho eventos de entrada de cuatro visitas, no todo el flujo | Orden de llamada, de mayor a menor prioridad: PAC-103, PAC-104, PAC-101, PAC-102. PAC-104 pasa de C4 a C3 tras esperar 245 minutos, estrictamente más de 240. |
| 12:00 inclusive | 161 registros | 152 aceptados, 5 duplicados, 4 rechazados y 25 personas en espera. |
| 18:37, jornada completa | 311 registros de 102 pacientes distintos | 298 aceptados, 9 duplicados, 4 rechazados, 46 personas en espera y 11 alertas de saturación. |

Las discrepancias registradas en los archivos recibidos son tres. El archivo termina a las 18:37 y tiene tres eventos posteriores a las 18:00. Entre los rechazos figura una segunda llegada de una visita abierta. Las asignaciones históricas se superponen en un mismo box. La reproducción conserva el orden de entrada.

Los duplicados se cuentan aparte de los aceptados y de los rechazados: 5 hasta mediodía y 9 en la jornada completa. Según la regla R1, un evento que repite un `event_id` no debe aplicarse por segunda vez, y el procesador de eventos que describe `docs/eventos.md` lo responde como `duplicate`.

Las asignaciones históricas son observaciones. En la reproducción nunca se reserva un box adicional. Se registran 15 superposiciones de box hasta mediodía y 41 en el periodo completo, y se informan sin modificar el histórico.

### El motor frente a los ejemplos originales

Las cifras de referencia se comparan con el motor Kotlin que usa el servicio, no con un cálculo aparte:

- **Las 11:05.** El escenario `queue` y el caso CA1 cargan las cuatro visitas. Las pruebas `scn001_` y `scn002_` de `QueueScenariosTest`, `ca1_` y `ca2_` de `CaseRunAcceptanceTest` y la consola en `e2eTest` comprueban el orden PAC-103, PAC-104, PAC-101, PAC-102 y el ascenso de PAC-104 tras 14 700 segundos, con el motivo `escalada de C4 a C3: espera 245 min > 2 x 120 min`. Los valores esperados están escritos como literales en las pruebas.
- **Las 12:00 y la jornada completa.** `OfficialPackageContrastTest` pasa cada línea del archivo oficial por el adaptador y el procesador, una petición por línea. `scn014_theOfficialDayHasTheCutsAndTheAlertsOfItsExample` importa el día entero por la ruta de importación, en memoria (`replayTest`) y sobre PostgreSQL (`postgresTest`). Comparan los 161 registros, 152 aceptados, 5 duplicados y 4 rechazados del mediodía, los identificadores rechazados, la cola de 25 posiciones con su paciente, su categoría efectiva y su marca de ascenso, las 11 alertas de saturación con su hora y, al cierre, los 311 registros, 298 aceptados, 9 duplicados, 4 rechazados y 46 personas en espera.
- **Resultado.** En las verificaciones hechas con el paquete disponible, el motor coincidió en todos esos valores y ninguna de esas pruebas quedó omitida (`docs/trazabilidad.md`, «Evidencia de cierre por tarea»).

Las cifras del cierre de la jornada se obtuvieron primero con un recuento auxiliar sobre `eventos.jsonl`. Ese cálculo sirve para auditar las cifras esperadas, pero no es una prueba del producto: lo que se prueba es que el motor llega a ellas.

### Contrato de Camas y escenarios D1, B7 y D2

La interfaz oficial del simulador está en `contracts/camas-oficial.openapi.yaml`. `POST /asignar` recibe `paciente_id` y `clave`. El simulador responde en 0 a 6 segundos y falla una de cada cinco llamadas con 503. El conector espera 3 segundos por envío y admite hasta dos reintentos con la misma clave. `GET /estado` lista las asignaciones. La implementación con estado persistente está descrita en `docs/asignaciones.md`.

* **D1**: caída de exactamente 7200 segundos, de las 01:00 a las 03:00, con reinicio a las 01:30 y otra llegada a las 02:00. Un salto de 10800 segundos no cumple la prueba. La cola y las alertas continúan, se pausa la integración y se concilia antes de reanudar de forma explícita, sin un cuarto envío. La conciliación tiene tres resultados: confirmada, ausencia solo con una garantía definitiva ajena a la API oficial, o incertidumbre que se mantiene. `scn011_twoHoursOfOutageMoveTheClockAndKeepTheDoubtAndItsAlert` recorre esa línea de tiempo (`fixtures/d1-timeline.csv`) en memoria y sobre PostgreSQL.
* **B7**: las ocho ternas de fallo recuperable (F) y vencimiento (T): FFF, FFT, FTF, FTT, TFF, TFT, TTF y TTT. Cada una usa la misma clave, a lo sumo tres envíos, una marca de pendiente y una alerta. `scn026_b7_theEightSequencesOfThreeFailuresExhaustTheBudget`, de `AssignmentScenariosTest`, provoca cada terna y comprueba los envíos, la clave y el resultado pendiente. `scn026_theEightTriplesLeaveOnePendingAndOneAlertEach` (`fixtures/b7-triples.csv`) comprueba en Urgencia la visita pendiente y la alerta que muestra cada una.
* **D2**: quedarse sin capacidad tras un vencimiento no resuelve la incertidumbre. Que `GET /estado` no muestre al paciente no prueba una cancelación. Lo comprueba `scn028_d2_noCapacityAfterAnExpiredSendKeepsTheDoubt`.

## Decisiones

- **Tres servicios.** Urgencia, Asignaciones y Camas son procesos separados, cada uno con su esquema y su rol en la base. Una caída de Camas no detiene la cola, los ascensos ni las alertas, y se puede ensayar sin tocar Urgencia.
- **Orden de recepción.** Los eventos se aplican en el orden en que llegan, nunca por fecha. El reloj virtual es el máximo de las fechas aceptadas y un corte es el prefijo recibido hasta su hora. La hora local de `America/Santiago` se interpreta solo en el borde de importación; la API exige desplazamiento explícito.
- **Idempotencia.** Un `event_id` repetido no vuelve a aplicarse. Cada acción lleva una `Idempotency-Key` propia de la sesión: repetirla devuelve la primera respuesta y otro contenido con la misma clave es un conflicto.
- **Presupuesto antes del envío.** Cada envío a Camas se registra antes de salir. Un proceso que se detiene puede perder un envío, nunca repetirlo, y no existe un cuarto.
- **Una duda no se cierra por omisión.** Una lista vacía, un 404 o una falta de capacidad no prueban que Camas no haya reservado. El cierre definitivo (`sealed_absent`) que el contrato permite no se ofrece, porque el simulador no puede garantizarlo.
- **Protección por turno.** El circuito de cada turno se guarda en la base de Asignaciones y Resilience4j decide con esa fila, así que sobrevive a un reinicio y a varias réplicas.
- **La consola no calcula.** Muestra lo que responde el servicio, hace una acción a la vez con su propia clave y, si pierde una respuesta, consulta el estado antes de ofrecer el reenvío.
- **Kafka opcional.** El perfil `kafka` entrega los mismos eventos por la misma ruta que HTTP. Sin el perfil no existe ningún componente de Kafka.
- **El paquete oficial fuera del repositorio.** Se reconoce por su huella y se contrasta con variables de entorno, sin copiarlo.

## Uso de IA

- Para la entrega inicial, el código, las pruebas, los contratos OpenAPI, la infraestructura y esta documentación los escribieron asistentes de programación con IA generativa (modelos Claude), organizados por tareas, cada una con un alcance y unos criterios de aceptación escritos antes de empezar.
- Codex auditó después los seis hallazgos H1 a H6 y aplicó los cambios de continuidad, conciliación, conflictos, esperas y evidencia, junto con sus pruebas y documentación. La auditoría usó el paquete ficticio original y una pila desechable con fallos inducidos. Esta revisión adicional se realizó en la misma sesión de Codex. Otra sesión, con un modelo Claude, revisó después esos cambios y encontró cinco defectos, corregidos con sus pruebas.
- Desde la segunda tarea de la entrega inicial, a cada una la revisó una sesión de IA distinta de la que la escribió. Sus observaciones se corrigieron en la misma tarea y quedan en el historial como commits `fix` y `test`. La primera tarea (URG-001) no tiene una revisión registrada.
- Ninguna tarea se integró sin que sus suites automatizadas pasaran sobre el mismo commit, sin fallos ni omisiones. `docs/trazabilidad.md` lo registra por tarea.
- Los datos de prueba de `app/src/test/resources/fixtures/` los generó un asistente, sin copiar nada del paquete del desafío.
- El autor decidió el alcance, por ejemplo no ofrecer la rama positiva del cierre definitivo de D1, y aprobó el cierre de las tareas que lo exigían, entre ellas las de seguridad, asignaciones, consola, publicación y calidad (SEC-001, URG-005, WEB-001, OPS-002, QA-001 y QA-002).
- El autor leyó las instrucciones del desafío y los resúmenes con los que se le pidió cada decisión. No revisó el código línea por línea. Rechazó el primer diseño de la consola y eligió el actual entre varios prototipos.
- El 20-12-2026, Codex preparó la versión 1.0.0 de la consola, cambió las imágenes base a UBI 10 y entregó esa versión a la demo en AWS. Después, una sesión con un modelo Claude verificó la publicación, ejecutó las comprobaciones de aceptación sobre la dirección pública con un recálculo independiente del día, reemplazó la marca de AWS por el logo «Powered by AWS» y registró el resultado en `docs/aws.md`.
- Las suites las ejecutaron los asistentes en un entorno aislado; el autor siguió el avance y los resultados en un monitor de solo lectura. La consola la operan pruebas automatizadas en un navegador real (`e2eTest` y `accessibilityTest`), y las colecciones de Postman se ejecutan con Newman (`newmanTest`).

## Correcciones propias

Las revisiones y las pruebas encontraron errores del propio código antes de integrarlo. Cada corrección es un commit `fix` (`git log --oneline --grep '^fix'`). Algunos ejemplos:

- La clave de idempotencia se busca entre las acciones de la sesión antes de resolver el turno activo: un reintento recibe su primera respuesta aunque la sesión ya haya abierto otro turno, y una clave usada por un escenario es un conflicto para un evento.
- Leer el historial ya no escribe el turno, y cada turno tiene una sola revisión.
- Un 403 de Camas a un envío pasó a contarse como un fallo reparable y no como un error definitivo.
- Se quitaron la lectura, la resolución y la petición de un cierre definitivo: ninguna configuración puede activarlas y una orden incierta sigue incierta.
- Camas comparte una sola identidad por clave entre su ruta pública y sus extensiones.
- La consola ya no anuncia una restauración que no ocurrió cuando Camas sigue sin conexión por el modo del simulador.
- Un mensaje de Kafka lee su recibo como HTTP lee su cabecera, y los de una sesión vencida se apartan sin reintentarse.
- Una variable del paquete oficial definida pero vacía cuenta como ausente; antes detenía la compilación con una ruta vacía.

## Limitaciones reales

- La rama positiva de D1 (cierre `sealed_absent`, `reauthorize` y autorización de un solo uso) no está implementada: Urgencia responde `409 closure_unavailable` y `409 closure_not_proven`.
- El archivo oficial del día no está en el repositorio ni en la imagen. El caso «Jornada completa» de la consola reproduce el día solo cuando el despliegue entrega ese archivo (`URGENCY_JORNADA_FILE`, `docs/operacion.md`); sin él queda bloqueado, con su motivo. El contraste del día completo se hace en las pruebas con el paquete.
- El contrato no permite indicar el turno al que van los eventos, el modo del simulador y los controles: actúan sobre el turno activo de la sesión. La consola detecta un cambio de turno en la lectura siguiente, pero no lo evita.
- Kafka: la autenticación del broker no está acreditada, un fallo de guardado que no se resuelve detiene la partición y las posiciones no son durables en Compose.
- Tras un 403 o un 503 de Camas el envío siguiente sale sin pausa, así que una falla de milisegundos puede gastar los tres envíos.
- La publicación en AWS corre en una sola máquina, sin alta disponibilidad, y dura lo que dura la evaluación. Su prueba previa, la publicación y sus resultados están en `docs/aws.md`.
- `accessibilityTest` encuentra solo una parte de los problemas de accesibilidad. La regla de contraste de color (`color-contrast`) le queda sin decidir en algunos elementos. Ninguna persona probó la consola con un lector de pantalla ni en un teléfono físico. El teclado, el tacto, el ancho de 320 píxeles y el zoom de 200 % los recorren pruebas automatizadas en un navegador de escritorio (`e2eTest`). `qa/accessibility/manual-review.md` dice cómo hacer esas revisiones.
- Los tiempos de `loadTest` y `stressTest` valen para una sola máquina con Compose. No miden la publicación en AWS.

## Diferencias con el contrato

- `sealed_absent` y `reauthorize` existen en el contrato y se responden con un rechazo explícito (ver «Limitaciones reales»).
- El contrato no define la corrección de espera de un inicio de atención tardío: se publica como elemento `wait_correction` del historial (`docs/cola.md`).
- Una orden que Asignaciones rechazó para siempre sigue en `transport_pending`, porque el contrato no tiene un estado para ese rechazo (`docs/asignaciones.md`).
- El nombre del box de una alerta `box_conflict` se publica saneado.
- La evidencia de una corrida que no es una importación ni un caso es solo su identidad, con `status` en `processing`.

## Tiempo real

El historial de git registra el intervalo del trabajo. El primer commit es del 16-12-2026 a las 15:30 (hora de Chile); `git log --reverse --format=%ad | head -n 1` y `git log -1 --format=%ad` dan el primero y el último.

El autor dedicó unas 14 horas. Hasta el 19-12-2026 fueron unas 8 horas y media, estimadas con la hora de sus respuestas y decisiones desde el 16-12-2026 a las 15:21: las separadas por 30 minutos o menos cuentan como trabajo continuo y cada bloque suma 10 minutos. El 20-12-2026, con la publicación en AWS, la consola 1.0.0 y la revisión final, fueron unas 5 horas y media, según su propia estimación. No incluye el análisis previo. Los asistentes trabajaron además sin el autor presente, así que el intervalo entre commits no mide su dedicación.

## Reversión

- **Local.** `./dev down` detiene la demo y conserva el volumen y las claves. Para volver a otra revisión: `./dev down`, `git checkout <revisión>` y `./dev up`. Los datos son ficticios: si esa revisión no acepta el esquema guardado, se descartan los datos locales como explica `docs/setup.md` («Recuperación de claves faltantes»).
- **AWS.** `python3 infra/publish.py back` vuelve a las imágenes anteriores y a los datos de justo antes de la actualización, y `PublicAccess=disabled` cierra la dirección de inmediato. Los pasos completos, la restauración de la base y el desmontaje están en `docs/aws.md`.

## Trazabilidad y defensa

`docs/trazabilidad.md` relaciona cada requisito y cada escenario con los casos de prueba que lo verifican, por nombre y archivo, y con la tarea y el commit donde pasaron. `docs/defensa.md` ordena la demostración en cinco minutos con sus comandos.
