# Consola de urgencia

La consola opera el turno activo de la sesión: cola, eventos, reloj, alertas, importación de archivos y actividad. Muestra lo que responde el servicio de Urgencia y no lo recalcula. El orden de la cola, la categoría efectiva, las esperas, los excesos, la siguiente visita elegible, las alertas y los rechazos llegan en las respuestas.

Esta revisión trae la consola completa. El servicio de esta misma revisión todavía no responde a la cola, los eventos, la importación, el reloj, las alertas ni el historial, así que la consola solo puede abrir la sesión contra él. Las pruebas de componente simulan el servicio en la frontera HTTP.

## Contrato

Los tipos, las rutas y los límites de entrada de `web/src/api/contract.ts` se generan desde `contracts/urgencia.openapi.yaml`. Después de cambiar el contrato ejecuta esto dentro de `web`.

```sh
npm run contract
```

`web/tests/contract.test.ts` falla si el archivo generado quedó atrás. La consola usa estas operaciones.

| Operación | Uso |
| --- | --- |
| `getBootstrap` | Saber si la sesión tiene un turno y obtener el token de la página |
| `createSession` | Abrir un turno vacío. Solo ocurre al pulsar el botón |
| `startScenario` | Iniciar el turno vacío, el ejemplo de las 11:05 o el de saturación |
| `readQueue` | Leer la cola cada 2 segundos mientras la página está visible |
| `readAlerts`, `readHistory` | Leer alertas e historial cuando cambia la revisión |
| `recordEvent` | Registrar un evento confirmado |
| `advanceClock` | Avanzar el reloj |
| `importEvents` | Enviar un archivo JSONL a un turno nuevo |
| `readEvidence` | Leer el resultado por línea y los cortes de una reproducción |

## Comportamiento

- **Turnos.** Cada lectura recuerda el turno para el que se pidió. Su respuesta se descarta si ese turno ya no es el activo o si trae una revisión anterior a la visible. Si otra página de la sesión cambia el turno, la consola lo avisa y detiene las acciones, también los reenvíos, hasta que la persona decide. Iniciar otro turno o importar un archivo pide confirmación.
- **Tipo de turno.** La cabecera distingue la operación en vivo, los ejemplos aislados y la reproducción de un archivo. El contrato no informa qué escenario inició un turno, por lo que cada pestaña recuerda los que abrió. Una pestaña que no abrió el turno muestra "No informado por el servicio".
- **Acciones.** Hay una acción a la vez. Mientras una no tiene resultado conocido, la consola no inicia otra ni cambia de turno. Cada acción nueva lleva su propia clave de idempotencia. Si se pierde la respuesta, la consola conserva la clave y el contenido, pide consultar el estado y solo entonces ofrece reenviar la misma acción.
- **Errores.** Se muestran en español según el código del servicio, junto con ese código y su referencia. Un campo inválido recibe el foco y la región de anuncios dice que la acción no se envió. Sin conexión quedan visibles los últimos datos con su revisión, y las lecturas se espacian hasta 30 segundos.
- **Importación.** Antes de enviar se revisan el tamaño, la cantidad de líneas, la codificación UTF-8 y que cada línea sea un objeto JSON. Los campos los valida el servicio. Como su error no trae línea ni campo, la consola compara el archivo con el contrato después del rechazo y señala lo que no cumple. La fecha sin zona es el formato del archivo del desafío, y así lo dice. Mientras el servicio procesa el archivo, la cabecera avisa que la cola y las alertas pueden estar incompletas.
- **Reproducción.** Es de solo lectura. Los cortes de las 12:00 y las 18:37 llegan ya calculados y cambiar entre ellos no pide datos.
- **Lectura accesible.** Hay una sola región de anuncios: una nueva cabeza de cola, un ascenso, una alerta, una respuesta que tarda más de 2 segundos o el resultado de una acción se anuncian una vez. El paso del tiempo no se anuncia. Todos los estados tienen texto.

## Pruebas de componente

```sh
./gradlew componentTest
```

El informe JUnit queda en `build/suite-reports/componentTest.xml`.

Las pruebas solo reemplazan `fetch`. Cada solicitud y cada respuesta simulada se comprueba contra el contrato, y una diferencia hace fallar la prueba. Los datos son ficticios.

| Caso | Archivo en `web/tests/component` | Qué comprueba |
| --- | --- | --- |
| SCN-001 | `scn_001_order.test.tsx` | Orden, esperas y excesos del ejemplo de las 11:05 tal como llegan |
| SCN-002 | `scn_002_escalation.test.tsx` | PAC-104 a las 11:00:00, 11:00:01 y 11:05:00, con el motivo literal |
| SCN-003 | `scn_003_repeated_event.test.tsx` | Evento repetido, identificador usado con otro contenido, respuesta perdida y archivo con un triage repetido |
| SCN-004 | `scn_004_early_discharge.test.tsx` | Alta antes del triage, rechazada e informada |
| SCN-007 | `scn_007_saturation.test.tsx` | Alertas de saturación de S1 y S2, sin deducir ninguna |
| SCN-032 | `scn_032_runs.test.tsx` | Ninguna respuesta de un turno anterior cambia la vista activa, y ninguna acción se reenvía a un turno que no se ve |
| W1 | `w1_live_shift.test.tsx` | De la cola vacía al alta y a la hospitalización |
| W2 | `scn_003_repeated_event.test.tsx` | Dos líneas aceptadas, un rechazo, un duplicado y una visita en cola |
| W3 | `w3_import_errors.test.tsx` | Archivos rechazados, corrección y reintento |
| W4 | `scn_001`, `scn_002` y `scn_007` | Reloj, ascenso y alertas |
| W8 y A1 a A3 | `w8_connection.test.tsx`, `replay_and_access.test.tsx` | Conexión perdida, teclado, anuncios, foco y reproducción tras recargar |

## Pruebas de extremo a extremo pendientes

`e2eTest` no está registrada. Necesita el motor real en el servicio de Urgencia (cola, eventos, reloj, importación, evidencia y los escenarios `queue` y `saturation`) y un navegador automatizado, que no está entre las dependencias de `web/package-lock.json`. Con el servicio simulado repetiría las pruebas de componente.

Cuando existan, debe cubrir sobre el arranque de Compose:

1. Abrir un turno vacío, registrar los ocho eventos de las cuatro visitas del ejemplo y avanzar el reloj a las 11:00:00, 11:00:01 y 11:05:00. La cola, las categorías y las alertas de la pantalla coinciden con `GET /api/v1/queue` y `GET /api/v1/alerts` en cada corte.
2. Iniciar el ejemplo aislado y comprobar el orden PAC-103, PAC-104, PAC-101, PAC-102.
3. Enviar dos veces el mismo evento y un alta antes del triage, y comparar la cola y el historial antes y después.
4. Completar una visita con alta y otra con hospitalización.
5. Recorrer S1 y S2 con el escenario de saturación y con eventos enviados desde el formulario.
6. Importar el archivo de W2 y comprobar los conteos, el orden y que no exista ninguna reserva.
7. Importar archivos inválidos y comprobar que el turno anterior sigue activo.
8. Cambiar de turno desde otra pestaña mientras una lectura está en curso.
9. Cortar la respuesta de un evento en la red, consultar y reenviar con la misma clave.
10. Comprobar la política de contenido de Nginx sin violaciones, el zoom al 200 % y el ancho de 320 px sin solapes, y el recorrido completo con teclado.

La jornada completa usa el archivo del desafío, que no está en el repositorio. Su comprobación hasta las 18:37 requiere ese archivo en una ruta privada.

## Límites conocidos

- El formulario solo admite categorías de 1 a 5, como el contrato. Los valores 0 y 6 se prueban contra la API.
- Los eventos y el reloj actúan sobre el turno activo de la sesión. El contrato no permite indicar el turno ni la revisión que la persona estaba viendo. La consola reduce el riesgo al detectar el cambio en la lectura siguiente, pero no lo elimina.
- Los códigos de rechazo que la consola traduce son `invalid_transition`, `event_id_conflict` y `time_regression`. Cualquier otro se muestra con su código.
