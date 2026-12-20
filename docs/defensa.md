# Guion de la defensa

Cinco minutos sobre la demo local, en este orden. Cada paso nombra lo que se hace en la consola y lo que debe verse; la prueba automatizada que comprueba lo mismo está en «Comandos de respaldo». La consola solo muestra lo que responde el servicio: ningún número de esta guía lo calcula la página.

La consola tiene cuatro lugares (Cola, Boxes, Avisos y Escenarios) y dos herramientas que se abren desde cualquiera: «Registrar» y «Reloj». La guía escribe «Boxes › Recuperación» para la parte «Recuperación» del lugar «Boxes».

## Antes de empezar

```sh
./dev up
curl -fsS http://127.0.0.1:8080/api/v1/health
```

Abre `http://127.0.0.1:8080` y pulsa «Abrir turno». Si la demo ya se usó, «Escenarios › Otro turno» deja un turno limpio sin borrar los anteriores. El caso «Jornada completa» de «Escenarios › Casos» queda «Bloqueado» en este arranque, porque necesita el archivo oficial del día (`URGENCY_JORNADA_FILE`, `docs/operacion.md`); no forma parte del guion. Para mostrar que todo pasa sin depender de la demo, la noche anterior se ejecutan las suites (ver «Comandos de respaldo»).

## Guion

| Tiempo | En la consola | Lo que debe verse |
| --- | --- | --- |
| 0–1 min | «Escenarios › Otro turno»: «Iniciar otro turno», «Ejemplo aislado de las 11:05» e «Iniciar este turno». La consola vuelve sola a «Cola», en el dibujo «Plano». Pulsar a PAC-104 abre su detalle. | PAC-103 primero. PAC-104 sube una sola vez de C4 a C3 con el motivo `escalada de C4 a C3: espera 245 min > 2 x 120 min` y queda antes de PAC-101 y PAC-102. |
| 1–2 min | «Escenarios › Casos»: CA3 y después CA4, cada uno con «Ejecutar el caso elegido» y «Ejecutar y dejar este turno». «Avisos › Actividad». | CA3: el triage repetido es un duplicado, hay una visita y dos transiciones. CA4: el alta antes del triage se rechaza con `invalid_transition` y la visita sigue esperando triage. Las dos evidencias quedan «Aprobado». |
| 2–3 min | «Escenarios › Casos»: CA5. «Boxes › Solicitudes». | Tres intentos, dos reintentos, una sola clave y un solo box, sin aviso de pendiente. La reserva no inicia la atención: la visita sigue en la cola hasta registrar su `inicio_atencion`. |
| 3–4 min | «Escenarios › Casos»: CA6. «Boxes › Recuperación»: «Pausar despachos». «Reloj»: «Avanzar 2 horas». «Avisos › Alertas». | El caso puede mostrar «En proceso» un par de segundos, hasta que la consola vuelve a leer el turno. Después: tres intentos fallidos (Camas sin conexión responde 503 de inmediato), la orden en `pending` con resolución `uncertain`, una alerta `pending_box` y ninguna reserva. Dos horas después la persona sigue en la cola, la alerta `pending_box` sigue siendo una y aparece el exceso del objetivo de PAC-103: el reloj, la cola y las alertas siguen funcionando con Camas caída. |
| 4–5 min | «Boxes › Solicitudes»: modo «Normal» y «Aplicar el modo». «Boxes › Recuperación»: «Conciliar», «Reanudar despachos» y «Reanudar los despachos». «Escenarios › Casos»: «Exportar la evidencia» de CA6. | La conciliación no inventa un resultado: la duda sigue `uncertain` mientras Camas no nombre a su titular, la reanudación no la desbloquea y no hay un cuarto intento. La evidencia de CA6 sigue «Aprobado» y el archivo exportado lleva el caso, el turno, la revisión y lo esperado frente a lo observado. |

Si la protección del turno quedó abierta, «Conciliar» responde que la sonda aún no corresponde y cuántos segundos faltan: la primera se admite 30 segundos reales después de abrirse. Es el comportamiento esperado, no un fallo.

## La pregunta de las dos horas (D1)

Conviene separar tres situaciones al explicar las dos horas.

- El modo de caída devuelve 503. Tras tres envíos con la misma clave hay un pendiente y una alerta.
- Si Camas guarda silencio también al consultar, un envío incierto y tres consultas fallidas bastan para dejar la visita en cola con una alerta. El contador sobrevive a un reinicio. Al recuperar Camas se concilia antes de reanudar. Si la consulta no identifica al titular, la reserva sigue incierta.
- Si además se deja la consola inactiva dos horas reales, la sesión vence. «Abrir turno» recupera el trabajo en ese navegador durante las 12 horas siguientes a la última actividad con las dos cookies originales. La demo no ofrece traspaso de operador ni conciliación automática entre servicios al caducar la retención.

Para demostrar la caída simulada en un turno nuevo, sigue estos pasos.

1. «Registrar»: una `llegada` y un `triage` C2 de PAC-103, los dos con la fecha y hora `2026-12-16 01:00:00`.
2. «Boxes › Recuperación»: «Activar la caída» y «Pausar despachos».
3. «Reloj»: en «Avanzar hasta» escribe `2026-12-16 01:30:00` y pulsa «Avanzar hasta esa hora». Aparece el exceso del objetivo de PAC-103.
4. En la terminal, desde la raíz del repositorio, `docker compose restart app`, y espera a que `curl -fsS http://127.0.0.1:8080/api/v1/health` responda `ok`. La consola sigue en el mismo turno: el reloj, la cola, la alerta, la caída y la pausa no cambiaron.
5. «Reloj»: avanza hasta `2026-12-16 02:00:00`. «Registrar»: una `llegada` y un `triage` C5 de PAC-902, los dos a las `2026-12-16 02:00:00`. Se aceptan aunque Camas siga caída.
6. «Reloj»: avanza hasta `2026-12-16 03:00:00`. Pasaron 7200 segundos desde la caída, y la espera de PAC-103 creció lo mismo.
7. «Boxes › Recuperación»: «Restaurar el servicio» (la pausa sigue), «Conciliar» y «Reanudar despachos». La reanudación pide confirmación y no envía ninguna orden por sí misma.

`e2eTest` recorre esta línea de tiempo con los servicios reales, y además con una orden pendiente de respuesta, en `SCN-011 D1 moves the clock and the wait of PAC-103 exactly 7200 s through an outage, a restart at 01:30 and PAC-902 at 02:00`. La misma línea está en `scn011_twoHoursOfOutageMoveTheClockAndKeepTheDoubtAndItsAlert`, en memoria y sobre PostgreSQL. Los botones de la consola los recorre `W6 goes through the outage, the pause, two hours, the restore and the explicit resume`, con un solo avance de dos horas y sin reinicio. Estos pasos no piden un box, así que no dejan una duda: la que sobrevive a la caída se muestra con CA6 en el minuto 3 del guion.

## Comandos de respaldo

| Paso | Pruebas | Comando |
| --- | --- | --- |
| Cola de las 11:05 | `scn001_` y `scn002_` de `QueueScenariosTest`, `ca1_` y `ca2_` de `CaseRunAcceptanceTest` | `./gradlew queueTest acceptanceTest` |
| Duplicado y alta anticipada | `scn003_` y `scn004_` de `EventScenariosTest` | `./gradlew :app:test acceptanceTest` |
| CA5, CA6, D1, B7 y D2 | `scn005_`, `scn006_`, `scn011_`, `scn026_` a `scn028_` de `OrderScenariosTest` y de `AssignmentScenariosTest` | `./gradlew assignmentTest` (en memoria) y `./gradlew recoveryTest` (PostgreSQL, con Docker) |
| La consola de punta a punta | `qa/e2e/console.test.mjs` | `./gradlew e2eTest` (con Docker) |
| El día oficial | `OfficialPackageContrastTest` y `scn014_theOfficialDayHasTheCutsAndTheAlertsOfItsExample` | `./gradlew :app:test --tests dev.urgencia.app.OfficialPackageContrastTest replayTest` (en memoria) y `./gradlew postgresTest` (PostgreSQL, con Docker), con `URGENCY_OFFICIAL_EVENTS` y `URGENCY_OFFICIAL_EXAMPLES` |
| La matriz de requisitos y escenarios | `TraceabilityMatrixTest` | `./gradlew :app:test --tests dev.urgencia.app.TraceabilityMatrixTest` |
| Todo lo de esta revisión | Las suites del catálogo | `./gradlew clean check assemble webCheck moduleEvidence --task-id=URG-006` |

`docs/trazabilidad.md` dice qué casos respaldan cada escenario y en qué commit pasaron.

## Al terminar

```sh
./dev down
```

Conserva los datos y las claves para el siguiente `./dev up`.
