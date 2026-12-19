# Urgencia y asignación de boxes

La primera revisión permite compilar y arrancar tres servicios independientes, comprobar sus rutas de salud y abrir la consola React del turno. Los cuatro documentos OpenAPI de `contracts/` describen las interfaces previstas. La consola opera la cola, los eventos, el reloj y la importación según el contrato, como explica `docs/consola.md`, y con sus vistas Camas, Recuperación y Casos pide los boxes, controla la caída, la pausa y la protección, y ejecuta los casos CA1 a CA6, R7 y la jornada con su evidencia, como explica `docs/operacion.md`. La cola de atención y la reproducción del día están descritas en `docs/cola.md`; la asignación de boxes, con sus reintentos y su conciliación, en `docs/asignaciones.md`, y el simulador de camas y sus fallos en `docs/beds-simulator.md`. La API sirve los cinco escenarios del contrato, también `retry` y `outage`, como explica `docs/cola.md`.

## Verificación local

Se probó con JDK 21, Gradle 9.8.2 mediante el Wrapper, Node.js 26.15 y npm 12.2. La primera instalación necesita acceso a los registros de dependencias. Ejecuta desde la raíz del repositorio.

```sh
./gradlew clean check assemble webCheck moduleEvidence --task-id=URG-001
```

Gradle compila Kotlin, ejecuta JUnit y las pruebas HTTP con puertos efímeros. El control web instala las versiones de `package-lock.json`, ejecuta Vitest, ESLint y TypeScript estricto y construye la aplicación con Vite. Los mínimos de líneas y ramas son del 80 % por capa. Los informes se generan en `build/reports/kover/report.xml` y `web/coverage/coverage-summary.json`.

`./gradlew e2eTest` opera la consola en un navegador real sobre el producto completo y suma las fallas distribuidas, que corren en segundo plano sobre sus propias pilas (ver `docs/consola.md`). Necesita lo mismo que `startupTest` (Docker con Compose y las imágenes base en la caché, según `docs/setup.md`), el puerto 8080 libre, las dos primeras piezas de la tabla, que no son dependencias del proyecto, y los dos archivos del paquete oficial de la jornada, porque reproduce ese día en la consola. Si falta alguna, la suite falla y no se omite.

| Pieza | Variable | Valor por defecto |
| --- | --- | --- |
| Carpeta `node_modules` que contiene `playwright-core` 1.60.0 y, para `accessibilityTest`, `@axe-core/playwright` | `URGENCY_E2E_MODULES` | `/opt/qa/node_modules` |
| Ejecutable de Chrome Headless Shell | `URGENCY_E2E_BROWSER` | `/opt/chrome-headless-shell-linux64/chrome-headless-shell` |
| JSONL de eventos del paquete oficial | `URGENCY_OFFICIAL_EVENTS` | Ninguno |
| Ejemplos de aceptación del paquete oficial | `URGENCY_OFFICIAL_EXAMPLES` | Ninguno |

Los valores por defecto son las rutas de la imagen de pruebas. Los archivos del paquete oficial no tienen valor por defecto, porque ninguno entra al repositorio: las pruebas de Kotlin que los leen se omiten si faltan, y `e2eTest` falla. En otro equipo, instala las dos primeras piezas en una carpeta fuera del repositorio y define las variables con rutas absolutas. El segundo comando informa dónde deja el navegador.

```sh
npm install --prefix "$HOME/urgencia-e2e" playwright-core@1.60.0
"$HOME/urgencia-e2e/node_modules/.bin/playwright-core" install chromium-headless-shell
export URGENCY_E2E_MODULES="$HOME/urgencia-e2e/node_modules"
export URGENCY_E2E_BROWSER="<ruta del ejecutable instalado>"
./gradlew e2eTest
```

El catálogo de verificación acumula las pruebas de cada tarea y sus dependencias. En esta base están disponibles las tareas de URG-001, OPS-001 (`startupTest`), SEC-001 (`securityTest`, descrita en `docs/security/SEC-001-controls.md`), URG-002 (`postgresTest`, descrita en `docs/eventos.md`), URG-003 (`queueTest` y `replayTest`, descritas en `docs/cola.md`), URG-004 (`bedsContractTest`, descrita en `docs/beds-simulator.md`), URG-005 (`assignmentTest` y `recoveryTest`, descritas en `docs/asignaciones.md`), WEB-001 (`componentTest` y `e2eTest`, descritas en `docs/consola.md`) y WEB-002 (`acceptanceTest` y `sessionTest`, descritas en `docs/operacion.md`; `componentTest` y `e2eTest` suman sus pantallas). `startupTest`, `securityTest`, `postgresTest`, `recoveryTest` y `e2eTest` necesitan Docker; `bedsContractTest`, `queueTest`, `replayTest`, `assignmentTest`, `componentTest`, `acceptanceTest` y `sessionTest` no. Pedir una selección desconocida o una prueba aún sin implementar detiene la compilación. El registro de tareas requeridas en `runs/` sirve para diagnóstico local. La aceptación del desafío requiere pruebas adicionales.

MSG-001 añade `integrationTest` (descrita en `docs/mensajeria.md`): ejecuta las clases de `app` con la etiqueta `integration`, hoy `KafkaDeliveryTest` con un broker Kafka y una base de datos PostgreSQL reales, y necesita Docker. `./gradlew test` no la ejecuta.

QA-002 añade `accessibilityTest`, `loadTest` y `stressTest`, y suma a `e2eTest` las fallas distribuidas. Todas necesitan Docker. Sus pilas son proyectos Compose propios en un puerto local que elige Docker, así que no ocupan el 8080; los recorridos de consola de `e2eTest` sí lo usan:

- `accessibilityTest` ejecuta axe-core con `@axe-core/playwright` en el navegador de `e2eTest`, en escritorio y en un teléfono, sobre cinco estados de la consola y con un control negativo. Falla ante una violación grave o crítica. La revisión manual con teclado, lector de pantalla, zoom y un teléfono físico sigue `qa/accessibility/manual-review.md`.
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

La infraestructura está preparada en `infra/` y no se ha desplegado. `./gradlew infrastructureTest` la revisa sin red ni credenciales y ensaya la máquina con contenedores locales, por lo que necesita Docker. La guía [docs/aws.md](docs/aws.md) reúne los costos en CLP con su límite por fase, las autorizaciones, la reversión y el desmontaje.

La demo pública corre en una sola máquina con el mismo Docker Compose. Todos los días a las 05:00 de Chile sus datos vuelven al estado inicial, y la máquina se elimina sola en la fecha de retiro.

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

### Contrato de Camas y escenarios D1, B7 y D2

La interfaz oficial del simulador está en `contracts/camas-oficial.openapi.yaml`. `POST /asignar` recibe `paciente_id` y `clave`. El simulador responde en 0 a 6 segundos y falla una de cada cinco llamadas con 503. El conector espera 3 segundos por envío y admite hasta dos reintentos con la misma clave. `GET /estado` lista las asignaciones.

En esta tarea D1, B7 y D2 son obligaciones de contrato, documentación y datos de prueba. La implementación con estado persistente corresponde a la tarea URG-005 y está descrita en `docs/asignaciones.md`.

* **D1**: caída de exactamente 7200 segundos, de las 01:00 a las 03:00, con reinicio a las 01:30 y otra llegada a las 02:00. Un salto de 10800 segundos no cumple la prueba. La cola y las alertas continúan, se pausa la integración y se concilia antes de reanudar de forma explícita, sin un cuarto envío. La conciliación tiene tres resultados: confirmada, ausencia solo con una garantía definitiva ajena a la API oficial, o incertidumbre que se mantiene.
* **B7**: las ocho ternas de fallo recuperable (F) y vencimiento (T): FFF, FFT, FTF, FTT, TFF, TFT, TTF y TTT. Cada una usa la misma clave, a lo sumo tres envíos, una marca de pendiente y una alerta.
* **D2**: quedarse sin capacidad tras un vencimiento no resuelve la incertidumbre. Que `GET /estado` no muestre al paciente no prueba una cancelación.

## Decisiones y uso de IA

Kotlin y Spring Boot separan los procesos para poder ensayar fallos de camas de forma independiente. La consola utiliza React y TypeScript estricto. Las horas locales del desafío se interpretan en `America/Santiago` solo en el borde de importación.

Se usó IA generativa para preparar la estructura, el adaptador, las pruebas y la documentación, y los datos de ejemplo son sintéticos y generados. La verificación de esta etapa cubre el arranque HTTP, los contratos OpenAPI, las fechas con y sin zona horaria, los escenarios de entrada y la consola, con el servicio simulado y en un navegador sobre el producto. Las pruebas funcionales de las asignaciones están en `docs/asignaciones.md` (sección «Pruebas») y sus controles en `docs/security/URG-005-controls.md`; las de la cola están en `docs/cola.md`.
