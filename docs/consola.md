# Consola de urgencia

La consola opera el turno activo de la sesión. Muestra lo que responde el servicio de Urgencia y no lo recalcula. El orden de la cola, la categoría efectiva, las esperas, los excesos, la siguiente visita elegible, las alertas y los rechazos llegan en las respuestas.

Las pruebas de componente simulan el servicio en la frontera HTTP. Las de extremo a extremo usan el producto completo.

## Recorrido

«Abrir turno» muestra el resumen del turno. El enlace «Urgencia Boxes» de la esquina superior izquierda vuelve a ese resumen en la misma pestaña sin cambiar la sesión ni los datos. Allí se ven los indicadores y los tiempos objetivo. Si hay actividad, la vista resume hasta cinco visitas en el orden de la cola. En una reproducción, el resumen conserva el modo de solo lectura.

La barra superior muestra la **hora real de Santiago**, independiente de la zona horaria del navegador. La tarjeta **Estado del turno** muestra la **hora simulada del turno** que entrega el servicio, el tipo de turno y la acción «Actualizar». En «Detalles técnicos» se consulta la revisión. Actualizar vuelve a leer los datos sin adelantar la simulación.

La fecha de la jornada importada corresponde al archivo. Para reproducirla se selecciona `eventos.jsonl`, con un objeto JSON por línea. La reproducción es de solo lectura y mantiene la fecha de la jornada aunque hoy sea otro día.

«Cola» abre la vista operativa incluso cuando está vacía. Al recargar una sesión ya abierta con actividad se muestra la cola. Solo se marca la opción activa. Las cuatro vistas de operación se encuentran en la navegación «Vistas», que en una pantalla angosta queda al pie. Cada una recuerda la última parte que se vio.

| Lugar | Partes |
| --- | --- |
| Cola | Plano, Lista y Horizonte: tres dibujos de la misma cola |
| Boxes | En uso, Solicitudes y Recuperación |
| Avisos | Alertas y Actividad |
| Escenarios | Casos y Otro turno |

«Registrar evento», «Reloj de turno» e «Importar archivo» ocupan el área principal de la misma pestaña. Escape o «Cerrar» devuelve a la vista de origen. El borrador de un evento se conserva al cambiar de vista dentro del mismo turno. «Cerrar sesión» vuelve a la portada de acceso.

- **Plano.** Es lo primero que muestra la cola. Se lee como el recorrido de una persona: a la izquierda quien espera triage, al centro una sala por categoría y a la derecha los boxes en uso. En cada sala las personas van en el orden del servicio, con su número arriba y abajo el tiempo que les queda hasta su objetivo o, con un signo más, el que ya lo pasó. El color nunca va solo: el atraso lleva el signo, la siguiente visita elegible una flecha, la que subió de categoría una flecha hacia arriba y la que tiene una solicitud de box una cama. Pulsar a una persona abre su detalle, o prepara su triage si todavía lo espera. Quien tiene un box reservado sigue en su sala, porque aún espera, y el box dice para quién es. Los tiempos del plano omiten los segundos desde el primer minuto; el detalle, la Lista y los lectores de pantalla tienen el tiempo completo. Solo se dibujan los boxes con una persona o con una reserva, porque el servicio no informa cuáles están libres. En una pantalla ancha, la lista «En orden de llamado» acompaña al plano; en una angosta las salas van una debajo de otra, desde la más urgente, y las vacías no se muestran.
- **Lista.** Una tabla con todos los datos de cada visita en texto, agrupada por categoría, y al costado las visitas que pasan su objetivo en la próxima hora.
- **Horizonte.** Cada visita a un lado o al otro de la línea de su objetivo, según lo que le queda o lo que lleva de atraso. En una pantalla angosta son tres tramos de tiempo.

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
| `readEvidence` | Leer el resultado por línea y los cortes de una reproducción, y la evidencia de cada caso |
| `urgenciaSetSimulation` | Elegir el modo del simulador de camas del turno activo |
| `startDispatch` | Pedir el box de la primera visita elegible de la revisión que se ve |
| `readDispatch` | Leer qué fue de cada solicitud de box |
| `controlDispatch` | Activar la caída, pausar, restaurar, conciliar y reanudar los despachos |
| `runCase` | Ejecutar CA1 a CA6, R7 o la jornada en un turno propio |

## Comportamiento

- **Turnos.** Cada lectura recuerda el turno para el que se pidió. Su respuesta se descarta si ese turno ya no es el activo o si trae una revisión anterior a la visible. Si otra página de la sesión cambia el turno, la consola lo avisa y detiene las acciones, también los reenvíos, hasta que la persona decide. La excepción es el reenvío de una acción que abre un turno (iniciar otro turno, importar un archivo o ejecutar un caso): su consulta avisa que el turno activo puede ser el que abrió la acción, y reenviarla con su clave devuelve ese turno o abre uno nuevo que reemplaza al activo. Iniciar otro turno o importar un archivo pide confirmación.
- **Cola.** Arriba, «Llamar ahora» nombra la siguiente visita elegible que informa el servicio, con su categoría, su espera y su objetivo, y pide su box. Es la misma solicitud de «Solicitudes», en Boxes, con las mismas reglas. Si nadie es elegible dice por qué: la pausa, la protección abierta o la falta de una visita elegible. Los tres dibujos se filtran, se buscan por paciente con Ctrl o Comando más K desde cualquier lugar y se recorren con las flechas. Ni el filtro ni la búsqueda cambian la posición de una visita; en el Plano, quien no coincide queda en su lugar sin color y deja de ser un control. El anillo de cada visita se llena hasta su objetivo y repite lo que ya dice el texto. Un turno sin visitas ofrece registrar una llegada, ver un ejemplo, que pide confirmación, o importar un archivo.
- **Tipo de turno.** La cabecera distingue la operación en vivo, los ejemplos aislados, los casos de los criterios (también la jornada, que queda bloqueada si el despliegue no entrega el archivo del día) y la reproducción de un archivo. El contrato no informa qué escenario inició un turno, por lo que cada pestaña recuerda los que abrió. Una pestaña que no abrió el turno muestra "No informado por el servicio".
- **Acciones.** Hay una acción a la vez. Mientras una no tiene resultado conocido, la consola no inicia otra ni cambia de turno, tampoco para mostrar el que abrió otra página, porque la acción pudo aplicarse a ese turno. Cada acción nueva lleva su propia clave de idempotencia. Si se pierde la respuesta, la consola conserva la clave y el contenido, pide consultar el estado y solo entonces ofrece reenviar la misma acción.
- **Errores.** Se muestran en español según el código del servicio, junto con ese código y su referencia. Un campo inválido recibe el foco y la región de anuncios dice que la acción no se envió. Sin conexión quedan visibles los últimos datos con su revisión, y las lecturas se espacian hasta 30 segundos.
- **Importación.** Antes de enviar se revisan el tamaño, la cantidad de líneas, la codificación UTF-8 y que cada línea sea un objeto JSON. Los campos los valida el servicio. Como su error no trae línea ni campo, la consola compara el archivo con el contrato después del rechazo y señala lo que no cumple. La fecha sin zona es el formato del archivo del desafío, y así lo dice. Mientras el servicio procesa el archivo, la cabecera avisa que la cola y las alertas pueden estar incompletas.
- **Reproducción.** Es de solo lectura. Los cortes de las 12:00 y las 18:37 llegan ya calculados y cambiar entre ellos no pide datos.
- **Boxes, recuperación y casos.** «Solicitudes», «Recuperación» y «Casos» siguen las mismas reglas de acción única, clave propia y consulta antes de reenviar. «Casos» no depende de un turno: abre uno nuevo y lo deja activo. Lo que hace cada una está en `docs/operacion.md`.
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
| SCN-032 | `scn_032_runs.test.tsx` | Ninguna respuesta de un turno anterior cambia la vista activa, ninguna acción se reenvía a un turno que no se ve y la consola no cambia de turno mientras una acción no tiene resultado conocido |
| W1 | `w1_live_shift.test.tsx` | De la cola vacía al alta y a la hospitalización |
| W2 | `scn_003_repeated_event.test.tsx` | Dos líneas aceptadas, un rechazo, un duplicado y una visita en cola |
| W3 | `w3_import_errors.test.tsx` | Archivos rechazados, corrección y reintento |
| W4 | `scn_001`, `scn_002`, `scn_007` y `w4_queue_desk.test.tsx` | Reloj, ascenso y alertas, la visita que se llama primero y su solicitud única, la búsqueda, las flechas y el turno sin visitas |
| W4 | `w4_places.test.tsx` | El Plano, el Horizonte y la lista de quienes vencen en la próxima hora, en pantalla ancha y angosta, la búsqueda, los paneles de las herramientas con su foco y las alertas |
| W5 | `w5_boxes.test.tsx` | Simulador, una sola solicitud de box por clic, reserva reconocida una vez, duda con alerta, capacidad agotada, bloqueos y respuestas perdidas |
| W6 | `w6_recovery.test.tsx` | Caída, pausa y protección como estados distintos, dos horas de reloj con avisos, eventos durante la caída, conciliación y reanudación explícita |
| W7 | `w7_cases.test.tsx` | Cada caso desde la consola, evidencia, repetición sin mezclar ejecuciones, comparación, exportación, caso bloqueado y respuestas perdidas |
| W8 y A1 a A3 | `w8_connection.test.tsx`, `replay_and_access.test.tsx` | Conexión perdida, teclado, anuncios, foco y reproducción tras recargar |

## Pruebas de extremo a extremo

```sh
./gradlew e2eTest
```

La suite está en `qa/e2e`. Levanta el producto completo con `./dev up` en un proyecto Compose desechable, igual que `startupTest`, y opera la consola en un navegador real. No simula ninguna respuesta: solo retrasa o corta la red entre la página y Nginx en los casos que lo dicen. El informe JUnit queda en `build/suite-reports/e2eTest.xml` y une los recorridos de la tabla con las fallas distribuidas. El README explica qué necesita el equipo, incluidos los dos archivos del paquete oficial.

Las fallas distribuidas (`qa/e2e/distributed.test.mjs`, QA-002) corren en segundo plano desde el comienzo de la compilación, sobre una pila propia en un puerto que elige Docker, y `e2eTest` espera su resultado. Reinician Urgencia, Asignaciones, PostgreSQL o la pila completa, cortan Asignaciones y pierden o repiten respuestas: SCN-005, SCN-006, SCN-008 a SCN-011, SCN-027 y SCN-036, la reproducción del día oficial tras recargar, y `./dev down` y `./dev up` con la sesión, la visita y la reserva intactas. Un caso más comprueba que el oráculo de D1 falla cuando el reloj o la espera no avanzan exactamente 7200 s.

El caso de SCN-036 prueba de punta a punta la protección abierta tras un reinicio, el rechazo de las sondas tempranas, una sola sonda ganadora entre cuatro concurrentes bajo pausa, el cierre sin levantar la pausa y la reanudación sin un cuarto envío. La retoma de una orden frenada con permiso, la misma clave y saldo, las sondas sin pausa y la apertura en modo normal tras dos órdenes agotadas se prueban solo en Kotlin (`OrderScenariosTest`, `CircuitBreakerTest` y `RecoveryScenariosTest`). La supervivencia de un aviso a un reinicio se prueba de punta a punta en SCN-006, no en SCN-009.

| Caso | Qué comprueba |
| --- | --- |
| SCN-001 y SCN-002 | Los ocho eventos de las cuatro visitas y el reloj a las 11:00:00, 11:00:01 y 11:05:00. Pantalla, `GET /api/v1/queue` y `GET /api/v1/alerts` contra los mismos valores escritos en la prueba |
| SCN-003 | Evento repetido, identificador reusado con otro contenido, respuesta perdida, reenvío con la misma clave e importación del archivo con un triage repetido |
| SCN-004 | Alta antes del triage, rechazada sin otro efecto |
| SCN-007 | Alerta de la quinta visita en C3, su repetición una hora después y la que completa un ascenso |
| Ejemplos | Escenario `queue`: la cola y las alertas de las 11:05 tal como las carga el servicio, y una atención iniciada desde el detalle. Escenario `saturation`: su alerta de las 10:55 y la siguiente a las 11:55 |
| SCN-032 | Otra página abre un turno: la consola lo avisa, detiene las acciones y lo muestra cuando la persona lo pide. Una lectura del turno anterior que llega después no cambia el turno visible. Un evento sin respuesta no se reenvía al turno que abrió la otra página |
| Visita completa | Triage preparado desde la cola, y alta y hospitalización desde los boxes en uso |
| W4 y W5 | El Plano es lo primero que se ve: cada persona en la sala de su categoría, la siguiente marcada, el detalle y el triage preparado desde ahí, y el box reservado con el nombre de quien lo espera |
| W5 | Con el simulador en «Éxito», tres clics seguidos sobre «Solicitar el siguiente box» envían una sola solicitud, con un intento, y la visita queda con su reserva |
| W5 y W7, CA5 | El caso CA5 desde la consola contra el simulador del producto: tres intentos, dos reintentos, reserva confirmada con su titular y sin aviso de pendiente. Solicitudes, Actividad y el historial del servicio dicen lo mismo |
| W5 y W7, CA6 | El caso CA6 desde la consola: tres intentos, duda pendiente con un solo aviso, sin cierre ofrecido y con las mismas cifras en pantalla y en el servicio |
| W6 | Caída, pausa, avance de dos horas con su aviso, llegada durante la pausa, restauración, conciliación y reanudación explícita. Los tres indicadores cambian por separado y coinciden con lo que informa el servicio |
| W7 | CA1 a CA4 y R7 desde Casos, cada uno con sus comprobaciones iguales a la evidencia del servicio. La jornada queda bloqueada con su motivo. Repetir CA1 abre otra ejecución y la primera se sigue leyendo con su evidencia. Comparación de ejecuciones y exportación |
| Importación | Archivo inválido sin cambio de turno, corrección y envío, y archivo con exactamente 2 MiB y 5000 líneas |
| Reproducción | Misma evidencia después de recargar, y rechazo de un evento que llega a una reproducción abierta en otra página |
| Borrador | Texto, foco y cursor conservados mientras el turno cambia |
| Acceso | Recorrido solo con teclado y foco visible, y ancho de 320 px y zoom al 200 % sin controles tapados en los tres dibujos de la cola, el detalle de una visita, todas las partes y las dos herramientas |
| SCN-010 | Dos recorridos completos: uno solo con teclado (Tab, Mayús+Tab, Enter, Escape, flechas y tipeo, sin ningún clic) y otro con toques en una pantalla de 320 px. Cada uno abre el turno, registra una llegada y un triage escribiendo sus campos, mueve el reloj por segundos, por paso y hasta una hora, activa la caída y el modo «Sin conexión» del simulador, pausa, restaura, concilia y reanuda con su confirmación, y ejecuta CA1 a CA6. Después de cada acción compara la pantalla con la API y con los valores que dan los criterios, escritos en la prueba |

Cada caso comprueba además que la página no viole la política de contenido, no falle en un script y no pida nada a otro servidor.

La consola no ofrece los escenarios `retry` ni `outage` al iniciar un turno. Los fallos del simulador se configuran en Solicitudes, la caída en Recuperación y los casos CA5 y CA6 se ejecutan en Casos. La jornada completa usa el archivo del desafío, que no está en el repositorio. Su comprobación hasta las 18:37 requiere ese archivo en una ruta privada.

## Límites conocidos

- El formulario solo admite categorías de 1 a 5, como el contrato. Los valores 0 y 6 se prueban contra la API.
- Los eventos y el reloj actúan sobre el turno activo de la sesión. El contrato no permite indicar el turno ni la revisión que la persona estaba viendo. La consola reduce el riesgo al detectar el cambio en la lectura siguiente, pero no lo elimina.
- Los códigos de rechazo que la consola traduce son `invalid_transition`, `event_id_conflict` y `time_regression`. Cualquier otro se muestra con su código.
