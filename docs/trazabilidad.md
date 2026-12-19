# Matriz de trazabilidad

Esta matriz une cada uno de los 15 requisitos y de los 40 escenarios del desafío con los casos de prueba que los verifican, por archivo y nombre exacto, y con el cierre de la tarea donde esos casos pasaron. Cada cierre es la ejecución completa de las suites requeridas por la tarea y sus dependencias, en una instancia aislada sin red y sobre el commit integrado que se indica. Los escenarios usan datos ficticios.

Estado de esta revisión: los 40 escenarios y los 15 requisitos están verificados. Todas las tareas que los cubren están integradas.

`TraceabilityMatrixTest` (en `app`, dentro de `./gradlew check`, sin red ni Docker) lee esta matriz y las fuentes de prueba. Falla si falta alguno de los 40 escenarios o de los 15 requisitos, si alguno no está verificado, si un escenario no nombra un caso declarado en el árbol con su identificador en el nombre, si un caso listado no existe en su archivo o si un caso del árbol con un identificador de escenario falta en la matriz. Para repetirla sola:

```sh
./gradlew :app:test --tests dev.urgencia.app.TraceabilityMatrixTest
```

## Estado

`verificado` significa que todas las tareas que cubren el escenario están integradas y que sus cierres tienen casos aprobados del escenario. Un requisito está verificado cuando lo están todos sus escenarios.

## Requisitos

| Requisito | Enunciado | Escenarios | Estado |
| --- | --- | --- | --- |
| REQ-001 | El jefe de turno ve la cola ordenada y quién excedió su objetivo. | SCN-001, SCN-006, SCN-016, SCN-019 | verificado |
| REQ-002 | El servicio procesa los eventos de cada persona sin duplicar efectos. | SCN-003, SCN-004 | verificado |
| REQ-003 | Quien espera demasiado sube de prioridad y queda registrado el motivo. | SCN-002, SCN-017, SCN-018 | verificado |
| REQ-004 | El servicio asigna un box a la persona que corresponde y evita asignarlo dos veces. | SCN-005, SCN-020, SCN-021, SCN-022, SCN-023, SCN-024 | verificado |
| REQ-005 | El jefe de turno recibe una alerta cuando hay demasiadas personas esperando. | SCN-007 | verificado |
| REQ-006 | Aislar sesiones y sus datos ficticios. | SCN-008, SCN-029, SCN-032 | verificado |
| REQ-007 | Reproducir el entorno Docker con almacenamiento durable. | SCN-009, SCN-030 | verificado |
| REQ-008 | Operar todos los escenarios desde la consola accesible. | SCN-010 | verificado |
| REQ-009 | Reanudar con seguridad tras dos horas de caída. | SCN-011, SCN-025, SCN-026, SCN-027, SCN-028, SCN-036 | verificado |
| REQ-010 | Probar la reentrega de eventos por Kafka en integración. | SCN-012 | verificado |
| REQ-011 | Verificar las API con Postman y Newman. | SCN-013 | verificado |
| REQ-012 | Contrastar la jornada con referencias independientes. | SCN-014, SCN-031 | verificado |
| REQ-013 | Preparar una publicación privada por defecto y reversible. | SCN-015 | verificado |
| REQ-014 | Demostrar cada transición, los reintentos y los excesos por turno con evidencia reproducible. | SCN-033, SCN-034, SCN-035 | verificado |
| REQ-015 | Probar arquitectura, eficacia de las pruebas, accesibilidad y carga en el entorno de integración. | SCN-037, SCN-038, SCN-039, SCN-040 | verificado |

## Escenarios

La referencia es el caso del enunciado o de las pruebas ampliadas: CA1 a CA6 y R7 del enunciado, T1 a T4 de límites temporales, B1 a B7 de camas y asignación, D1 y D2 de la caída de dos horas, X1, X2a y X2b de historial y métricas, CB1 de la protección del turno y Q1 a Q4 de arquitectura, mutación, accesibilidad y carga.

| Escenario | Requisito | Referencia | Qué se comprueba | Evidencia de cierre | Estado |
| --- | --- | --- | --- | --- | --- |
| SCN-001 | REQ-001 | CA1 | A las 11:05 la cola es PAC-103, PAC-104, PAC-101, PAC-102. | URG-003, WEB-001 | verificado |
| SCN-002 | REQ-003 | CA2 | PAC-104 sube una sola vez de C4 a C3 tras 245 min, con el motivo literal `escalada de C4 a C3: espera 245 min > 2 x 120 min`. | URG-003, WEB-001 | verificado |
| SCN-003 | REQ-002 | CA3 | Un evento repetido no duplica efectos. Se valida por recepción, un retroceso se rechaza sin cambiar la historia y un reingreso tras el cierre abre otra visita. | URG-002, MSG-001, WEB-001, QA-001 | verificado |
| SCN-004 | REQ-002 | CA4 | Un alta antes del triage se rechaza y queda informada. | URG-002, MSG-001, WEB-001, QA-001 | verificado |
| SCN-005 | REQ-004 | CA5 | Dos fallos y un éxito dejan un solo box asignado, con tres envíos bajo una clave. | URG-005, WEB-002, QA-001, QA-002 | verificado |
| SCN-006 | REQ-001 | CA6 | Sin respuesta de camas, la visita queda «pendiente de box», sigue en la cola y recibe una alerta. | URG-005, WEB-002, QA-001, QA-002 | verificado |
| SCN-007 | REQ-005 | R7 (S1) | Con cinco C3 en espera hay avisos de saturación solo a las 10:55 y a las 11:55. | URG-003, WEB-001 | verificado |
| SCN-008 | REQ-006 | Sesiones | Dos sesiones con el mismo paciente no se ven entre sí aunque una caiga o se reinicie. Un recurso ajeno es indistinguible de uno inexistente. | QA-001, QA-002 | verificado |
| SCN-009 | REQ-007 | Reinicio | Con Asignaciones cortada y Urgencia reiniciada, la cola, la clave, los intentos y los avisos sobreviven sin duplicados. | URG-005, QA-002 | verificado |
| SCN-010 | REQ-008 | Consola | Con teclado o con una pantalla táctil se operan eventos, reloj, fallos, recuperación y los seis casos. | WEB-002, QA-002 | verificado |
| SCN-011 | REQ-009 | D1 | Caída de camas de exactamente 7200 s, de 01:00 a 03:00, con reinicio a las 01:30 y otra llegada a las 02:00. La espera y el reloj avanzan 7200 s, se conservan la duda, el aviso y la pausa, y no hay cuarto envío. | URG-005, WEB-002, QA-001, QA-002 | verificado |
| SCN-012 | REQ-010 | Kafka | Una caída entre la confirmación en PostgreSQL y la del desplazamiento de Kafka no duplica visitas, avisos ni asignaciones al repetirse el mensaje. | MSG-001, QA-002 | verificado |
| SCN-013 | REQ-011 | Newman | Las colecciones públicas e internas pasan contra el mismo build. Falla si falta una, si hay un bloqueo o si la evidencia está vacía. | QA-001 | verificado |
| SCN-014 | REQ-012 | Jornada | La reproducción de las 311 filas da el corte de las 12:00 (25 posiciones, 152 aceptadas, 5 duplicadas, 4 rechazadas) y las 11 alertas del día. Despachar o avanzar en una reproducción da 409 sin efectos. | URG-003 | verificado |
| SCN-015 | REQ-013 | AWS | La publicación solo admite tráfico por la web, es reversible y tiene el presupuesto revisado. | OPS-002 | verificado |
| SCN-016 | REQ-001 | T1 | Un C2 a los 600 s no tiene alerta. A los 601 s tiene una. | URG-003 | verificado |
| SCN-017 | REQ-003 | T2 | C3, C4 y C5 suben una sola vez al superar el doble de su objetivo. | URG-003 | verificado |
| SCN-018 | REQ-003 | T3 | Un triage C3 de las 10:00 recibido a las 12:05 da un ascenso y un aviso con 125 min de espera. | URG-003 | verificado |
| SCN-019 | REQ-001 | T4 | Un inicio tardío conserva el aviso ya emitido y anota una corrección, sin exceso final. | URG-003 | verificado |
| SCN-020 | REQ-004 | B1 | Camas responde `POST /asignar` y `GET /estado` según el contrato oficial: 0 a 6 s, un 503 de cada cinco llamadas y el mismo box por clave, en los perfiles aislado y compartido. | URG-004 | verificado |
| SCN-021 | REQ-004 | B2 | Repetir una clave cuya respuesta se perdió devuelve la misma reserva, nunca dos. | URG-004 | verificado |
| SCN-022 | REQ-004 | B3 | Una respuesta a los 3 s se acepta y una posterior se concilia como tardía. | URG-005 | verificado |
| SCN-023 | REQ-004 | B4 | Dos solicitudes por el último box dejan un único titular, en el orden de la cola. | URG-005 | verificado |
| SCN-024 | REQ-004 | B5 | Si la atención ya empezó no hay más envíos y se concilia lo que estaba en vuelo. | URG-005 | verificado |
| SCN-025 | REQ-009 | B6 | Un reinicio en el primer o en el tercer intento deja a lo sumo dos o cero envíos. | URG-005 | verificado |
| SCN-026 | REQ-009 | B7 | Las ocho ternas de fallo recuperable y vencimiento (FFF a TTT) dejan un pendiente y una alerta por operación, con una clave y sin cuarto envío. | URG-005 | verificado |
| SCN-027 | REQ-009 | D1 | Tras la caída, una reserva inequívoca se reconoce una vez y una ausencia incierta conserva el pendiente y la alerta. Con una diferencia: el cierre definitivo y la autorización de una clave nueva no se ofrecen y se rechazan de forma explícita (`README.md`, «Diferencias con el contrato»). | URG-005, WEB-002, QA-002 | verificado |
| SCN-028 | REQ-009 | D2 | Una falta de capacidad después de un envío vencido conserva la duda. No prueba una ausencia ni una caída general. | URG-005, WEB-002, QA-002 | verificado |
| SCN-029 | REQ-006 | I0 | Sin token CSRF o con un propietario ajeno la escritura se rechaza, sin efectos en el turno ajeno. | SEC-001 | verificado |
| SCN-030 | REQ-007 | O1 | `./dev up` dos veces sobre un clon limpio deja imágenes sanas, roles aislados y datos conservados. | OPS-001 | verificado |
| SCN-031 | REQ-012 | F1 | Huellas de los cinco archivos, hora local normalizada, cuatro contratos separados y una base que compila con Wrapper, pruebas y cobertura. | URG-001 | verificado |
| SCN-032 | REQ-006 | S3 | Ninguna respuesta de un turno anterior cambia la vista activa de la consola. | WEB-001 | verificado |
| SCN-033 | REQ-014 | X1 | Cada transición conserva secuencia, instante, origen, destino, motivo y correlación, antes y después de reiniciar. Un rechazo o un duplicado no añade transiciones. | URG-002, WEB-002, QA-001 | verificado |
| SCN-034 | REQ-014 | X2a | En el corte aislado de las 11:05 hay tres visitas excedidas y 9900 s de exceso en dos lecturas, sin sumarlas. | URG-003, WEB-002, QA-001 | verificado |
| SCN-035 | REQ-014 | X2b | CA5 y CA6 en turnos propios dan tres intentos y dos reintentos cada uno, una reserva en CA5 y una alerta sin reserva en CA6. | URG-005, WEB-002, QA-001 | verificado |
| SCN-036 | REQ-009 | CB1 | La protección del turno (Resilience4j) se abre con las órdenes agotadas, admite una sola sonda tras 30 s reales y solo reanuda con permiso, la misma clave y saldo. | URG-005, WEB-002, QA-002 | verificado |
| SCN-037 | REQ-015 | Q1 | ArchUnit rechaza las dependencias del dominio hacia los adaptadores y entre servicios. | QA-001 | verificado |
| SCN-038 | REQ-015 | Q2 | PIT sobre prioridad, ascenso, intentos y saturación, sin supervivientes críticos. | QA-001 | verificado |
| SCN-039 | REQ-015 | Q3 | axe-core con Playwright sin infracciones graves ni críticas en escritorio y móvil. Con una diferencia: el escenario pedía además una revisión manual con teclado, zoom y lector de pantalla, que nadie hizo (`README.md`, «Limitaciones reales»). | QA-002 | verificado |
| SCN-040 | REQ-015 | Q4 | k6 con lectura p95 de la cola bajo 500 ms, cero cruces entre sesiones y recuperación tras el estrés. | QA-002 | verificado |

## Evidencia de cierre por tarea

En todos los cierres cada suite requerida terminó aprobada, con cero fallos, cero errores y cero casos omitidos, y sobre el mismo commit. Ningún resultado quedó bloqueado. Los cierres de URG-002, URG-003, URG-005, MSG-001, WEB-001, WEB-002, OPS-002, QA-001 y QA-002 ejecutaron `OfficialPackageContrastTest` con los dos archivos oficiales del desafío, que se entregan fuera del repositorio, y los de URG-003, URG-005, MSG-001, WEB-001, WEB-002, QA-001 y QA-002 también `scn014_theOfficialDayHasTheCutsAndTheAlertsOfItsExample`. Ninguno quedó omitido. Las cifras son los casos aprobados de cada suite. Los cierres de WEB-001 y WEB-002 midieron la consola anterior al rediseño; el de QA-002 ya midió la actual. La cifra de `newmanTest` es la de esa corrida y puede variar en otra: sus colecciones repiten una lectura hasta que el servicio termina, y cada repetición cuenta sus comprobaciones. Los casos `scn031_` de Kotlin tenían otro nombre en el cierre de URG-001: el identificador se añadió después, y el de los cuatro contratos comprueba ahora también la regla del desfase horario.

| Tarea | Commit integrado | Suites aprobadas (casos) |
| --- | --- | --- |
| URG-001 | b35a5c4c0f4cca7e8f99f516e134a039d80669fd | check 186, inputContractTest 165, koverVerify 2, koverXmlReport 1, webCheck 2, webCoverageVerify 2 |
| OPS-001 | b1a457f50dc8343f1027f979a916791762033030 | check 195, inputContractTest 185, koverVerify 2, koverXmlReport 1, startupTest 7, webCheck 5, webCoverageVerify 2 |
| SEC-001 | 6eef1a6b1098892526ebc0d56e23967a47178f8d | check 230, inputContractTest 214, koverVerify 2, koverXmlReport 1, securityTest 17, startupTest 7, webCheck 5, webCoverageVerify 2 |
| URG-002 | 50c87f0f1cddf3adb3c4346265cb09ff46a43ad5 | check 425, inputContractTest 293, koverVerify 2, koverXmlReport 1, postgresTest 43, securityTest 17, startupTest 7, webCheck 5, webCoverageVerify 2 |
| URG-003 | 22b9e46b36375761b599665a34b49ea07ca9f824 | check 599, inputContractTest 292, koverVerify 2, koverXmlReport 1, postgresTest 122, queueTest 70, replayTest 26, securityTest 17, startupTest 7, webCheck 5, webCoverageVerify 2 |
| URG-004 | 477687482172557db72b643372b2e6d7d11db458 | bedsContractTest 85, check 305, inputContractTest 216, koverVerify 2, koverXmlReport 1, securityTest 17, startupTest 7, webCheck 5, webCoverageVerify 2 |
| URG-005 | 62d4a61a57566155624e9527a437990b0ad236b8 | assignmentTest 126, bedsContractTest 99, check 827, inputContractTest 294, koverVerify 2, koverXmlReport 1, postgresTest 122, queueTest 70, recoveryTest 84, replayTest 26, securityTest 17, startupTest 7, webCheck 5, webCoverageVerify 2 |
| MSG-001 | 59fdb04cb8ff45c7ddf39aeb52ee2a5018f07028 | assignmentTest 126, bedsContractTest 99, check 885, inputContractTest 344, integrationTest 8, koverVerify 2, koverXmlReport 1, postgresTest 122, queueTest 70, recoveryTest 84, replayTest 26, securityTest 17, startupTest 7, webCheck 5, webCoverageVerify 2 |
| WEB-001 | c99faa8b1d5127430b7e6ff87bdfc607e9c97bf9 | check 599, componentTest 110, e2eTest 20, inputContractTest 292, koverVerify 2, koverXmlReport 1, postgresTest 122, queueTest 70, replayTest 26, securityTest 17, startupTest 7, webCheck 5, webCoverageVerify 2 |
| WEB-002 | 572db22e96a89488c7041be4fc887c0d8a3ef3d6 | acceptanceTest 19, assignmentTest 126, bedsContractTest 99, check 901, componentTest 177, e2eTest 28, inputContractTest 344, koverVerify 2, koverXmlReport 1, postgresTest 122, queueTest 70, recoveryTest 84, replayTest 26, securityTest 17, sessionTest 5, startupTest 7, webCheck 5, webCoverageVerify 2 |
| OPS-002 | f2be7fc4f882ab7cfeeadd3dfac7417869c778dc | check 449, infrastructureTest 41, inputContractTest 344, koverVerify 2, koverXmlReport 1, securityTest 17, startupTest 8, webCheck 5, webCoverageVerify 2 |
| QA-001 | 64357983b2761b6209c1cc56f690e112406dadaa | architectureTest 45, assignmentTest 133, bedsContractTest 113, check 1010, contractTest 112, inputContractTest 374, integrationTest 8, koverVerify 2, koverXmlReport 1, mutationTest 35, newmanTest 1120, postgresTest 136, queueTest 76, recoveryTest 87, replayTest 28, securityTest 17, startupTest 8, webCheck 5, webCoverageVerify 2 |
| QA-002 | 4f12c1622cd1c1aff5e5012c1aaf213f0aed56fb | acceptanceTest 19, accessibilityTest 13, architectureTest 45, assignmentTest 133, bedsContractTest 113, check 1034, componentTest 222, contractTest 112, e2eTest 41, inputContractTest 374, integrationTest 8, koverVerify 2, koverXmlReport 1, loadTest 7, mutationTest 35, newmanTest 1153, postgresTest 136, queueTest 76, recoveryTest 87, replayTest 28, securityTest 17, sessionTest 5, startupTest 8, stressTest 4, webCheck 5, webCoverageVerify 2 |

## Casos por escenario

Cada línea nombra un archivo y los casos que declara con el identificador del escenario en el nombre: métodos `scnNNN_` de Kotlin, métodos `test_scn_NNN_` de Python, bloques `describe` o recorridos `journey` y `scenario` cuyo título empieza por `SCN-NNN` y, en las suites que escriben su propio informe JUnit, el nombre del caso en ese informe: en `newmanTest` y `mutationTest`, la constante de Python que empieza por `SCN-NNN:`, y en `accessibilityTest`, `loadTest` y `stressTest`, el título que recibe `cases.check`. Las clases abstractas declaran casos que ejecutan dos clases concretas: una con almacenes en memoria y otra sobre PostgreSQL.

| Clase abstracta | En memoria (suite) | PostgreSQL (suite) |
| --- | --- | --- |
| `EventScenariosTest` | `EventProcessorTest` (`test`) | `PostgresEventProcessorTest` (`postgresTest`) |
| `QueueScenariosTest` | `QueueProcessorTest` (`queueTest`) | `PostgresQueueTest` (`postgresTest`) |
| `ReplayScenariosTest` | `ReplayImportTest` (`replayTest`) | `PostgresReplayTest` (`postgresTest`) |
| `OrderScenariosTest` | `OrdersTest` (`assignmentTest`) | `PostgresOrdersTest` (`recoveryTest`) |
| `AssignmentScenariosTest` | `AssignmentsTest` (`assignmentTest`) | `PostgresAssignmentsTest` (`recoveryTest`) |
| `RecoveryScenariosTest` | `AssignmentsAfterAStopTest` (`assignmentTest`) | `PostgresRecoveryTest` (`recoveryTest`) |

### SCN-001

- `app/src/test/kotlin/dev/urgencia/app/QueueScenariosTest.kt`: `scn001_theQueueIsOrderedByEffectiveCategoryThenTriageThenArrival`, `scn001_theQueueHasTheKeysOfTheContract`, `scn001_aPersonWhoHasArrivedButNotBeenTriagedWaitsOutsideTheQueue`, `scn001_aTieOnTheTriageInstantGoesToTheEarlierArrival`, `scn001_withinACategoryTheEarlierTriageGoesFirstEvenAfterALaterArrival`, `scn001_aSecondReadOfTheSameCutIsTheSameAndStoresNothing`, `scn001_theOverdueAlertIsTheSameWithOneTriageOrWithTheTriageRepeated`, `scn001_theQueueScenarioStartsAtElevenFiveWithTheFourPeopleOfTheIsolatedCase`
- `qa/e2e/console.test.mjs`: `SCN-001 SCN-002 orders the four visits and raises one of them a second after twice its target`, `SCN-001 SCN-002 starts the isolated example of 11:05 as the service loads it, and calls its first visit`
- `web/tests/component/scn_001_order.test.tsx`: `SCN-001 · W4 · the queue of the example at 11:05`

### SCN-002

- `app/src/test/kotlin/dev/urgencia/app/QueueRulesTest.kt`: `scn002_theReasonRoundsOnlyItsMinutesUp`
- `app/src/test/kotlin/dev/urgencia/app/QueueScenariosTest.kt`: `scn002_theReasonOfTheRiseIsLiteralAtTheCut`, `scn002_theRiseHappensOneSecondAfterTwiceTheTargetAndNotBefore`, `scn002_theRiseIsOneTransitionWithTheNextSequenceAndOneItemOfTheHistory`
- `qa/e2e/console.test.mjs`: `SCN-001 SCN-002 orders the four visits and raises one of them a second after twice its target`, `SCN-001 SCN-002 starts the isolated example of 11:05 as the service loads it, and calls its first visit`
- `web/tests/component/scn_002_escalation.test.tsx`: `SCN-002 · W4 · a long wait raises the category once`

### SCN-003

- `app/src/test/kotlin/dev/urgencia/app/EventScenariosTest.kt`: `scn003_sameKeyAfterARestartRepeatsTheFirstReply`, `scn003_sameEventUnderAnotherKeyIsADuplicateThatAddsNothing`, `scn003_sameKeyWithAnotherEventIsAConflictAndChangesNothing`, `scn003_aLateValidEventDoesNotMoveTheClockBack`, `scn003_aRunWithoutEventsStartsAtItsOriginWithEmptyLists`, `scn003_aRunWithoutEventsAnswersTheSameServerTimeWhateverTheClockDoes`, `scn003_aFirstRequestRefusedForTheClockLeavesTheServerTimeOfTheRunAsItWas`, `scn003_aKeyKeepsItsReplyWhenTheSessionStartsAnotherRun`, `scn003_aKeyUsedAgainWithAnotherEventAfterANewRunIsAConflict`, `scn003_aKeyOfOneSessionSaysNothingToAnotherSession`
- `app/src/test/kotlin/dev/urgencia/app/KafkaBaseProfileTest.kt`: `scn003_theConsumerIsOffByDefault`, `scn003_withoutTheProfileNoConsumerNoIntakeAndNoListenerContainerExist`, `scn003_withoutTheProfileSpringBootCreatesNothingOfKafkaNotEvenTheTemplateTheAdminOrTheFactories`, `scn003_theEventsKeepTheirRouteWithoutTheProfile`
- `app/src/test/kotlin/dev/urgencia/app/KafkaDeliveryTest.kt`: `scn003_theQueueTheAlertsTheReservationsAndTheRejectionsOfKafkaAreTheOnesOfHttp`, `scn003_aMessageForASessionThatHttpWouldRefuseIsSetAsideAndTheOffsetMovesOn`, `scn003_aMessageSentCompressedWithGzipIsAppliedByAConsumerThatHasNeitherLz4NorSnappy`, `scn003_theBrokerStoresTheMessagesOfATopicUncompressedAsTheComposeOneDoes`, `scn003_theApplicationStartsAndStaysReadyWhileTheBrokerIsAway`
- `app/src/test/kotlin/dev/urgencia/app/KafkaEventIntakeTest.kt`: `scn003_theSameMessageDeliveredAgainIsAnsweredWithTheFirstReplyAndChangesNothing`, `scn003_aRedeliveryAfterARestartOfTheConsumerStillChangesNothing`, `scn003_theSameReceiptWithOtherContentIsAnIdempotencyConflictThatChangesNothing`, `scn003_aRedeliveryIsAnsweredFromTheRecordEvenWhenTheRunIsNoLongerTheActiveOne`, `scn003_theReceiptsOfHttpAndOfKafkaAreOneNamespaceSoARetryOnTheOtherChannelChangesNothing`, `scn003_aSessionSeenJustUnderAnHourAgoStillTakesMessages`, `scn003_aSessionIdleForAnHourIsSetAsideAsExpiredAndNothingIsStored`, `scn003_aSessionOpenedFourHoursAgoIsSetAsideHoweverRecentlyItWasSeen`, `scn003_aMessageIsNotActivityOfTheSessionSoItDoesNotKeepItAlive`, `scn003_aRedeliveryForASessionThatExpiredIsSetAsideTooAsHttpAnswers401ToAnyRequest`, `scn003_theIntakeAcceptsTheSessionsThatTheRuleOfSessionsKeepsActiveAndNoOthers`, `scn003_aReceiptMayHoldATabAndTheUpperHalfOfLatin1AsAnHttpHeaderMay`, `scn003_theOtherControlCharactersAreNotAReceipt`
- `app/src/test/kotlin/dev/urgencia/app/KafkaEventListenerTest.kt`: `scn003_aRecordWithNoReceiptOrWithSeveralOrWithAnEmptyOneIsSetAsideAndAcknowledged`, `scn003_aReplyThatIsNotAnAcceptanceIsAcknowledgedToo`, `scn003_aMessageForASessionThatExpiredIsSetAsideAndAcknowledgedSoItIsNotRetried`, `scn003_theBytesOfTheReceiptAreReadAsLatin1LikeTheHeaderOfAnHttpRequest`, `scn003_twoReceiptsThatAreNotUtf8AndDifferInOneByteAreTwoReceiptsNotOne`
- `app/src/test/kotlin/dev/urgencia/app/KafkaIntegrationProfileTest.kt`: `scn003_theProfileCreatesTheIntakeTheListenerAndTheRunLookup`, `scn003_theProfileBringsSpringBootsKafkaConfigurationBackInWithTheTemplateAndTheAdmin`
- `qa/e2e/console.test.mjs`: `SCN-003 applies a repeated event once and refuses its identifier with another content`, `SCN-003 imports a file with its repeated triage, and shows the same replay after a reload`, `SCN-003 finds in the history an event whose answer was lost, without sending it again`, `SCN-003 resends an event that never arrived with the same key, and it applies once`
- `web/tests/component/scn_003_repeated_event.test.tsx`: `SCN-003 · E2 · the same event twice`, `SCN-003 · W8 · the answer of an event is lost`, `SCN-003 · W2 · a file that repeats a triage`

### SCN-004

- `app/src/test/kotlin/dev/urgencia/app/EventScenariosTest.kt`: `scn004_dischargeBeforeTriageIsRejectedOnceAndRepeatedAfterARestart`, `scn004_theOriginalDischargeSentAgainAfterCareStartsIsADuplicate`, `scn004_onlyADischargeWithANewIdClosesTheVisit`
- `app/src/test/kotlin/dev/urgencia/app/JdbcRunSessionsTest.kt`: `scn004_theSessionOfARunIsTheOneTheStoreLocksForTheDigestTheDatabaseGives`, `scn004_aRunThatTheDatabaseDoesNotKnowHasNoSessionAndLocksNothing`, `scn004_aSessionThatWasRemovedBetweenTheLookupAndTheLockIsNotThere`, `scn004_theRunTravelsAsAParameterOfTheStatement`
- `app/src/test/kotlin/dev/urgencia/app/KafkaDeliveryTest.kt`: `scn004_turnsOfTwoRunsInterleavedInOneTopicKeepTheOrderOfEachRun`
- `app/src/test/kotlin/dev/urgencia/app/KafkaEventIntakeTest.kt`: `scn004_theSameEventUnderAnotherReceiptIsReportedAsADuplicateAndAddsNoVisit`, `scn004_theReceptionOrderDecidesWhenTheTimeOfAnEventGoesBack`, `scn004_anEventThatArrivesBeforeItsPredecessorIsRejectedWhereverItsTimeFalls`, `scn004_turnsOfTwoRunsInterleavedInOnePartitionKeepTheOrderOfEachRun`, `scn004_theSameEventIdentifierInTwoRunsIsTwoEventsNotADuplicate`, `scn004_aRunThatTheSessionNoLongerActsOnIsNotTouchedByItsLateMessages`, `scn004_aMessageForARunNobodyOwnsIsSetAside`
- `app/src/test/kotlin/dev/urgencia/app/KafkaEventListenerTest.kt`: `scn004_aMessageThatIsSetAsideIsAcknowledgedSoThePartitionKeepsMoving`, `scn004_theKeyOfTheRecordIsTheRunAndNoOtherRunSeesTheMessage`
- `qa/e2e/console.test.mjs`: `SCN-004 refuses a discharge before the triage and changes nothing else`
- `web/tests/component/scn_004_early_discharge.test.tsx`: `SCN-004 · a discharge before the triage`

### SCN-005

- `app/src/test/kotlin/dev/urgencia/app/CaseRunAcceptanceTest.kt`: `scn005_ca5OrdersOneBoxWithThreeAttemptsUnderOneKeyAndEndsReserved`
- `app/src/test/kotlin/dev/urgencia/app/OrderScenariosTest.kt`: `scn005_threeAttemptsEndInOneReservationWithItsMetricsAndItsHistoryOnce`
- `app/src/test/kotlin/dev/urgencia/app/PostgresOrdersTest.kt`: `scn005_theSameResultDeliveredAtOnceCountsOnce`
- `assignments/src/test/kotlin/dev/urgencia/assignments/AssignmentScenariosTest.kt`: `scn005_ca5_twoFailuresAndASuccessReserveOnce`
- `assignments/src/test/kotlin/dev/urgencia/assignments/PostgresServiceTest.kt`: `scn005_anOrderGoesFromTheRequestToItsBoxAndBackAfterTwoFailures`
- `qa/e2e/distributed.test.mjs`: `SCN-005 an order that fails twice reserves one box once, and its repetition after a restart of Asignaciones changes nothing`

### SCN-006

- `app/src/test/kotlin/dev/urgencia/app/CaseRunAcceptanceTest.kt`: `scn006_ca6LeavesTheVisitPendingAndVisibleWithOneAlertAndNoReservation`
- `app/src/test/kotlin/dev/urgencia/app/OrderScenariosTest.kt`: `scn006_theAlertsOfTheQueueAndOfTheOrdersComeInTheOrderOfTheirInstants`, `scn006_anExhaustedOrderStaysInTheQueueWithOneAlert`
- `qa/e2e/distributed.test.mjs`: `SCN-006 I4 keeps the pending order of CA6, its clock, key, three attempts and one alert through a reload and restarts of Urgencia and PostgreSQL, and reconciles by POST in the same session`

### SCN-007

- `app/src/test/kotlin/dev/urgencia/app/QueueScenariosTest.kt`: `scn007_theAlertComesWhenTheFifthC3ArrivesAndAgainAfterAnHourWhileTheyStay`, `scn007_aSingleAdvanceAcrossTheHourEmitsTheRepeatAtItsOwnInstant`, `scn007_aDipBelowFiveAndBackDoesNotAlertBeforeTheHourIsOver`, `scn007_theRisesOfTheCountReachTheEndOfTheAlerts`, `scn007_theSaturationAlertHasNoPatientAndTheOverdueOnesDo`, `scn007_theRiseThatCompletesFiveC3AlertsAtItsOwnInstant`, `scn007_aC3ThatStartsInTheBatchOfTheRiseLeavesFourAndNoAlert`, `scn007_aVisitCountsForTheSaturationUntilItsCareStarts`, `scn007_theSaturationScenarioStartsAtTenFiftyFiveWithFiveC3AndTheAlertOfTheFifth`
- `app/src/test/kotlin/dev/urgencia/app/ReplayScenariosTest.kt`: `scn007_theReplayDatesTheAlertAtTheNextAdmittedEventNotAtTheRise`, `scn007_aBusyDayHasOneAlertPerHourAtTheNextAdmittedEvent`
- `qa/e2e/console.test.mjs`: `SCN-007 shows the saturation of the fifth visit in C3 and its repetition one hour later`, `SCN-007 shows the saturation that a raise to C3 completes`, `SCN-007 starts the saturation example with its alert of 10:55, and shows the next one an hour later`
- `web/tests/component/scn_007_saturation.test.tsx`: `SCN-007 · W4 · saturation alerts`

### SCN-008

- `qa/e2e/distributed.test.mjs`: `SCN-008 two sessions hold PAC-103 apart: the reservation of one and the outage of the other never cross, also after a restart`
- `qa/newman/suite.py`: `SCN-008: A y B contienen PAC-103, la caída de B no afecta a A, la reserva de A no aparece en B aunque Urgencia se reinicie y un recurso ajeno es indistinguible de uno inexistente`

### SCN-009

- `assignments/src/test/kotlin/dev/urgencia/assignments/RecoveryScenariosTest.kt`: `scn009_aResultThatCouldNotBeDeliveredSurvivesTheRestart`
- `qa/e2e/distributed.test.mjs`: `SCN-009 only the proxy is published, and the queue, key, attempts and alerts survive a cut from Asignaciones and a restart of Urgencia without duplicates`

### SCN-010

- `qa/e2e/console.test.mjs`: `SCN-010 an evaluator with the keyboard only operates events, the clock, failures, recovery and the six cases`, `SCN-010 an evaluator with a finger on a screen of 320 pixels operates the same with taps`
- `qa/e2e/distributed.test.mjs`: `SCN-010 a phone completes events, clock, failures, recovery and the six cases with taps, and each result matches the service`

### SCN-011

- `app/src/test/kotlin/dev/urgencia/app/OrderScenariosTest.kt`: `scn011_twoHoursOfOutageMoveTheClockAndKeepTheDoubtAndItsAlert`
- `qa/e2e/distributed.test.mjs`: `SCN-011 D1 moves the clock and the wait of PAC-103 exactly 7200 s through an outage, a restart at 01:30 and PAC-902 at 02:00`
- `qa/newman/suite.py`: `SCN-011: PAC-103 C2 de las 01:00 sigue visible tras reiniciar a las 01:30 y recibir PAC-902 C5 a las 02:00, a las 03:00 pasaron 7200 s, GET /estado vacío mantiene duda, aviso y pausa, y tras perder una respuesta solo se reconoce al titular inequívoco, sin cuarto envío`

### SCN-012

- `app/src/test/kotlin/dev/urgencia/app/KafkaDeliveryTest.kt`: `scn012_aCrashAfterTheCommitAndBeforeTheOffsetChangesNothingWhenTheMessagesComeAgain`, `scn012_aMessageThatCannotBeReadIsSetAsideAndTheMessagesBehindItAreApplied`
- `app/src/test/kotlin/dev/urgencia/app/KafkaEventIntakeTest.kt`: `scn012_rejectionsAreReportedInTheOrderOfReceptionAlsoAfterARedelivery`, `scn012_aMessageThatCannotBeReadIsSetAsideByItsCodeAndTheNextOneIsApplied`, `scn012_theBodyLimitIsTheOneOfHttpUnlessAnotherIsGiven`, `scn012_aSessionThatDisappearedBetweenTheLookupAndTheLockIsSetAside`
- `app/src/test/kotlin/dev/urgencia/app/KafkaEventListenerTest.kt`: `scn012_theOffsetIsAcknowledgedOnlyAfterTheDataTransactionHasCommitted`, `scn012_aCrashAfterTheCommitAndBeforeTheAcknowledgmentRedeliversWithoutNewEffects`, `scn012_aStorageFailureLeavesTheOffsetUnacknowledgedAndTheRetryAppliesTheMessage`
- `app/src/test/kotlin/dev/urgencia/app/KafkaIntegrationProfileTest.kt`: `scn012_theContainerReadsTheTopicOfTheGroupAndAcknowledgesEachRecordByItself`, `scn012_aFailureOfTheListenerRetriesTheRecordEverySecondAndNeverSkipsIt`, `scn012_theConsumerNeverCommitsOffsetsByItselfAndStartsFromTheBeginningOfAnUnknownGroup`

### SCN-013

- `qa/newman/suite.py`: `SCN-013: las siete colecciones del plan corrieron una vez contra los servicios de este build, completas, comprobadas y sin bloqueo, con la jornada aprobada, las copias intactas, las pruebas negativas cumplidas y sin secretos exportados`

### SCN-014

- `app/src/test/kotlin/dev/urgencia/app/ReplayScenariosTest.kt`: `scn014_theImportOfAFileAnswers202WithTheRunItOpenedAndMakesItTheActiveOne`, `scn014_theEvidenceKeepsTheOriginOfTheRunTheTotalsAndTheDigestOfTheFile`, `scn014_theNoonCutClosesAtTheFirstRowDatedAfterNoonAndTheFinalCutIsTheLastRow`, `scn014_aDayThatEndsBeforeNoonHasItsNoonCutAtTheEnd`, `scn014_theProjectionsOfTheEvidenceAreThoseOfTheLastRevisionOfTheReplay`, `scn014_theEvidenceOfAPreviousReplayStaysReadableAfterAnotherRunOpens`, `scn014_everyNewActionOnAReplayAnswers409AndChangesNothing`, `scn014_theLiveRunsKeepTheirOwnClockWhileAReplayIsImported`, `scn014_theImportOpensAnotherRunWhateverTheActiveRunHoldsAndEveryImportOpensItsOwn`, `scn014_theSameFileUnderTheSameKeyAnswersTheSameAndOpensNoRunAgain`, `scn014_anotherFileUnderTheSameKeyIsAConflictThatOpensNoRun`, `scn014_aKeyAlreadyUsedByAnEventOfTheSessionIsAConflictAndTheOtherWayRound`, `scn014_theKeyOfAnImportBelongsToItsSessionAlone`, `scn014_aRefusedFileDoesNotKeepItsKey`, `scn014_aFileWithTheOffsetOfSantiagoReplaysLikeTheSameFileWithoutZone`, `scn014_aRowWithAnotherOffsetRefusesTheWholeFileWith422`, `scn014_anEventThatWaitsForTheLockWhileTheRunBecomesAReplayAnswers409`, `scn014_anAdvanceThatWaitsForTheLockWhileTheRunBecomesAReplayAnswers409`, `scn014_aFileThatFailsWhileItIsAppliedLeavesNoRunBehindAndNoKey`, `scn014_theCutsAndTheEvidenceAreTheSameAfterARestart`, `scn014_theOfficialDayHasTheCutsAndTheAlertsOfItsExample`

### SCN-015

- `qa/tests/infrastructure.py`: `test_scn_015_one_closed_and_reversible_machine`, `test_scn_015_unsafe_definitions_are_rejected`, `test_scn_015_costs_have_a_limit_in_pesos`, `test_scn_015_release_is_tied_to_what_is_applied`, `test_scn_015_published_texts_carry_no_identity`, `test_scn_015_no_reference_carries_identity`, `test_scn_015_guide_can_be_followed_in_order`, `test_scn_015_published_containers_keep_the_verified_isolation`, `test_scn_015_rehearsal_of_the_machine`

### SCN-016

- `app/src/test/kotlin/dev/urgencia/app/QueueRulesTest.kt`: `scn016_theTargetsAreZeroSixHundredThirtySixHundredSeventyTwoHundredAndFourteenFourHundredSeconds`, `scn016_theOverdueInstantIsTheFirstSecondAfterTheTarget`
- `app/src/test/kotlin/dev/urgencia/app/QueueScenariosTest.kt`: `scn016_aStartAtTheTargetHasNoAlertAndOneSecondLaterItHasOne`, `scn016_theAlertOfAnOverdueVisitIsEmittedOnceHoweverOftenTheClockMoves`

### SCN-017

- `app/src/test/kotlin/dev/urgencia/app/QueueRulesTest.kt`: `scn017_onlyTheCategoriesThreeToFiveRiseAfterTwiceTheirTarget`
- `app/src/test/kotlin/dev/urgencia/app/QueueScenariosTest.kt`: `scn017_c3ToC5RiseOnceAtTheSecondOverTwiceTheirTargetAndC1AndC2NeverRise`, `scn017_aRiseAtTheInstantOfTheCareStartIsRecordedBeforeTheStartClosesTheWait`, `scn017_aStartAtTwiceTheTargetDoesNotRise`

### SCN-018

- `app/src/test/kotlin/dev/urgencia/app/QueueScenariosTest.kt`: `scn018_aTriageReceivedAfterTheLimitIsDetectedAtReceptionWithItsWait`

### SCN-019

- `app/src/test/kotlin/dev/urgencia/app/QueueScenariosTest.kt`: `scn019_aLateStartKeepsTheAlertAndNotesOneCorrectionWithTheRealWait`, `scn019_theCorrectionIsNotedOnceEvenWhenTheStartIsRepeatedOrTheVisitCloses`, `scn019_aStartThatIsReallyLateIsNotACorrection`, `scn019_aStartDatedExactlyAtTheTargetCorrectsTheAlert`, `scn019_aStartDatedExactlyAtTheLimitCorrectsTheRise`

### SCN-020

- `beds/src/test/kotlin/dev/urgencia/beds/BedSimulatorContractTest.kt`: `scn_020_normal_waits_fall_between_zero_and_six_seconds`, `scn_020_fast_mode_divides_every_wait_by_ten`, `scn_020_exactly_one_call_in_every_block_of_five_answers_503`, `scn_020_a_failed_call_has_no_effect_and_the_retry_with_the_same_key_succeeds`, `scn_020_the_same_seed_repeats_the_sequence_and_another_seed_changes_it`, `scn_020_the_sequence_of_a_turn_continues_after_a_restart_without_replaying_draws`, `scn_020_the_default_seed_clears_the_first_two_calls_of_the_startup_run`, `scn_020_success_mode_neither_waits_nor_fails`, `scn_020_fail_twice_fails_two_attempts_of_each_new_key_and_then_succeeds`, `scn_020_an_offline_turn_answers_503_and_has_no_readable_status_while_another_turn_works`, `scn_020_two_turns_with_the_same_patient_share_no_reservation_key_or_draw`, `scn_020_the_failure_sequence_of_a_turn_does_not_depend_on_calls_made_in_another_turn`, `scn_020_the_pause_of_the_service_really_sleeps`, `scn_020_an_offline_turn_answers_503_before_it_checks_the_identity_of_the_key`
- `beds/src/test/kotlin/dev/urgencia/beds/BedsHttpContractTest.kt`: `scn_020_both_routes_verify_the_internal_headers_for_every_turn`, `scn_020_an_authorized_assignment_returns_one_box_and_the_status_lists_it_without_the_key`, `scn_020_normal_mode_answers_503_with_an_empty_body_in_one_call_out_of_five`, `scn_020_turns_a_and_b_share_neither_the_reservation_nor_the_outage_of_the_same_patient`, `scn_020_requests_that_cannot_identify_a_reservation_never_reserve`, `scn_020_a_rejected_media_type_consumes_no_draw_of_the_turn`, `scn_020_any_key_the_official_package_accepts_is_accepted`, `scn_020_an_unreadable_content_type_is_judged_after_the_credential_like_any_other_wrong_type`, `scn_020_internal_controls_demand_the_service_credential_and_an_authorized_turn`
- `beds/src/test/kotlin/dev/urgencia/beds/BedsIsolatedContractTest.kt`: `scn_020_the_isolated_profile_serves_the_two_routes_without_any_header`, `scn_020_the_isolated_profile_refuses_the_internal_headers_on_both_routes_and_has_no_internal_controls`, `scn_020_a_request_that_is_not_json_is_a_client_error_that_reserves_nothing`
- `beds/src/test/kotlin/dev/urgencia/beds/BedsScenarioContractTest.kt`: `scn_020_an_unknown_scenario_is_not_served_by_the_isolated_profile`, `scn_020_a_restarted_shared_instance_keeps_the_turns_apart_and_keeps_verifying_the_headers`, `scn_020_a_store_that_fails_or_holds_a_corrupt_state_answers_503_instead_of_a_server_error`, `scn_020_a_patient_or_key_is_any_text_that_the_stored_state_can_keep`, `scn_020_a_run_list_accepts_only_well_formed_turn_names`

### SCN-021

- `beds/src/test/kotlin/dev/urgencia/beds/BedSimulatorContractTest.kt`: `scn_021_the_same_key_always_returns_the_same_box_without_a_second_holding`, `scn_021_a_key_with_another_patient_or_visit_is_rejected_and_nothing_changes`, `scn_021_a_rejected_key_does_not_consume_the_failure_sequence`, `scn_021_a_patient_never_holds_two_boxes_at_once`, `scn_021_a_lost_reply_keeps_the_reservation_and_the_repeated_key_returns_it`, `scn_021_the_withheld_reply_is_scaled_by_the_fast_mode`, `scn_021_no_capacity_refuses_new_keys_without_effect_and_is_not_an_outage`, `scn_021_running_out_of_boxes_reports_no_capacity_and_a_release_frees_the_lowest_box`, `scn_021_a_release_only_works_for_the_holder_of_that_key_visit_and_box`, `scn_021_a_reservation_made_without_a_visit_is_released_by_its_key_and_box`, `scn_021_a_stale_release_never_frees_a_box_that_another_visit_now_holds`, `scn_021_a_released_key_is_closed_and_never_recycled`, `scn_021_reservations_modes_and_boxes_survive_a_restart`, `scn_021_a_corrupt_stored_state_is_refused_instead_of_being_replaced`, `scn_021_the_stored_state_round_trips`, `scn_021_the_stored_state_keeps_any_text_the_official_package_accepts_as_patient_and_key`, `scn_021_the_stored_state_rejects_malformed_lines`, `scn_021_a_key_stays_bound_to_its_first_patient_after_an_unavailable_answer`, `scn_021_a_call_without_a_visit_repeats_a_reservation_made_with_one`, `scn_021_a_visit_named_later_completes_the_identity_of_a_key_that_had_none`, `scn_021_a_visit_named_while_the_first_call_is_waiting_completes_the_identity_of_the_key`, `scn_021_a_key_stays_bound_to_its_first_patient_after_a_no_capacity_answer`, `scn_021_a_key_is_bound_while_its_first_call_is_still_waiting`, `scn_021_two_simultaneous_calls_with_the_same_key_reserve_one_box`, `scn_021_two_simultaneous_calls_for_the_last_box_reserve_it_once`, `scn_021_two_simultaneous_calls_of_one_patient_with_different_keys_hold_one_box`, `scn_021_the_store_is_never_used_by_two_calls_at_once`
- `beds/src/test/kotlin/dev/urgencia/beds/BedsHttpContractTest.kt`: `scn_021_a_key_with_another_patient_is_rejected_with_409_and_discloses_no_reservation`, `scn_021_a_reply_lost_after_the_reservation_is_recovered_with_the_same_key`, `scn_021_a_key_that_ended_in_503_stays_bound_to_its_first_patient`, `scn_021_a_reservation_made_through_the_official_route_is_released_by_key_and_box`, `scn_021_one_key_and_patient_are_one_reservation_through_both_interfaces`, `scn_021_the_lack_of_capacity_is_a_409_with_its_own_code_and_not_an_outage`, `scn_021_the_extension_reserves_by_key_recovers_it_and_releases_only_for_the_holder`
- `beds/src/test/kotlin/dev/urgencia/beds/BedsInternalStoreContractTest.kt`: `scn_021_a_store_that_cannot_be_read_is_an_outage_on_every_private_route`, `scn_021_a_store_that_holds_a_corrupt_state_is_an_outage_on_every_private_route`, `scn_021_a_store_that_cannot_be_written_is_an_outage_for_the_calls_that_write`
- `beds/src/test/kotlin/dev/urgencia/beds/BedsScenarioContractTest.kt`: `scn_021_each_isolated_scenario_fails_on_its_own_and_leaves_the_others_untouched`
- `beds/src/test/kotlin/dev/urgencia/beds/RunStoreContractTest.kt`: `scn_021_the_memory_store_keeps_each_turn_apart`, `scn_021_the_database_store_reads_one_row_per_turn`, `scn_021_the_database_store_replaces_the_state_of_one_turn_in_a_single_statement`, `scn_021_only_a_shared_deployment_with_a_database_keeps_the_state_durable`

### SCN-022

- `app/src/test/kotlin/dev/urgencia/app/OrderScenariosTest.kt`: `scn022_aDoubtEndsOnlyWithAHolder`
- `assignments/src/test/kotlin/dev/urgencia/assignments/AssignmentScenariosTest.kt`: `scn022_b3_theLateAnswerIsADoubtThatALaterReadingConfirmsOnce`
- `assignments/src/test/kotlin/dev/urgencia/assignments/HttpGatewaysTest.kt`: `scn022_anAnswerCountsUpToTheLimitAndNotAfterIt`, `scn022_theLimitItselfIsStillInTime`

### SCN-023

- `app/src/test/kotlin/dev/urgencia/app/OrderScenariosTest.kt`: `scn023_aTabThatDidNotSeeTheLastRevisionOrdersNothing`
- `app/src/test/kotlin/dev/urgencia/app/OrdersApiTest.kt`: `scn023_theDispatchAnswersItsOrderAndTheOrderCanBeRead`
- `app/src/test/kotlin/dev/urgencia/app/PostgresOrdersTest.kt`: `scn023_tabsThatDispatchAtOnceGetOneOrder`, `scn023_theSameRequestSentAtOnceGetsTheSameOrder`
- `assignments/src/test/kotlin/dev/urgencia/assignments/AssignmentScenariosTest.kt`: `scn023_b4_twoOrdersForTheLastBoxHaveOneHolder`, `scn023_b4_twoAnswersThatNameTheSameBoxAtOnceLeaveOneHolder`, `scn023_b4_aBoxAlreadyHeldIsNeverGivenToASecondHolder`
- `assignments/src/test/kotlin/dev/urgencia/assignments/PostgresAssignmentsTest.kt`: `scn023_theDatabaseRefusesASecondHolderOfTheSameBox`

### SCN-024

- `app/src/test/kotlin/dev/urgencia/app/OrderScenariosTest.kt`: `scn024_aVisitInCareGetsNoMoreSendsAndItsAlertCloses`, `scn024_aBoxConfirmedAfterTheCareStartedElsewhereIsGivenBackOnce`
- `app/src/test/kotlin/dev/urgencia/app/OrdersApiTest.kt`: `scn024_thePrivateRoutesGiveThePermissionAndTakeTheResults`
- `assignments/src/test/kotlin/dev/urgencia/assignments/AssignmentScenariosTest.kt`: `scn024_b5_careThatStartedStopsEverySendAndKeepsTheResultInFlight`

### SCN-025

- `app/src/test/kotlin/dev/urgencia/app/PostgresOrdersTest.kt`: `scn025_twoResultsForOneBoxLeaveOneHolder`
- `assignments/src/test/kotlin/dev/urgencia/assignments/PostgresAssignmentsTest.kt`: `scn025_theDatabaseRefusesARepeatedOrAFourthAttempt`
- `assignments/src/test/kotlin/dev/urgencia/assignments/RecoveryScenariosTest.kt`: `scn025_b6_aStopInTheFirstAttemptLeavesAtMostTwoSends`, `scn025_b6_aStopInTheThirdAttemptLeavesNoSend`, `scn025_aStopBetweenCallsKeepsTheBudgetAndTheKey`

### SCN-026

- `app/src/test/kotlin/dev/urgencia/app/OrderScenariosTest.kt`: `scn026_theEightTriplesLeaveOnePendingAndOneAlertEach`
- `assignments/src/test/kotlin/dev/urgencia/assignments/AssignmentScenariosTest.kt`: `scn026_b7_theEightSequencesOfThreeFailuresExhaustTheBudget`
- `assignments/src/test/kotlin/dev/urgencia/assignments/PostgresServiceTest.kt`: `scn026_theProtectionAndThePendingOrderSurviveTheRestartOfTheService`

### SCN-027

- `app/src/test/kotlin/dev/urgencia/app/OrderScenariosTest.kt`: `scn027_withoutADefinitiveClosureThereIsNeverAnotherOrder`
- `assignments/src/test/kotlin/dev/urgencia/assignments/AssignmentScenariosTest.kt`: `scn027_noReadingEndsADoubtUnlessItNamesTheHolder`
- `assignments/src/test/kotlin/dev/urgencia/assignments/AssignmentsApiTest.kt`: `scn027_nobodyCanCloseAKeyForGoodNotEvenForADoubt`
- `assignments/src/test/kotlin/dev/urgencia/assignments/HttpGatewaysTest.kt`: `scn027_theExtensionReadsOneKeyAndTheOfficialInterfaceNeverDoes`
- `assignments/src/test/kotlin/dev/urgencia/assignments/RecoveryScenariosTest.kt`: `scn027_d1_afterTwoHoursTheUnambiguousReservationIsRecognisedAndTheDoubtStays`
- `qa/e2e/distributed.test.mjs`: `SCN-027 after an outage only an unambiguous reservation is recognised, once; an uncertain absence keeps the order pending with its alert, and no closure can be forged`

### SCN-028

- `app/src/test/kotlin/dev/urgencia/app/OrderScenariosTest.kt`: `scn028_aLackOfCapacityAsksForAnotherOrderAndADefinitiveErrorDoesNot`
- `assignments/src/test/kotlin/dev/urgencia/assignments/AssignmentScenariosTest.kt`: `scn028_d2_noCapacityAfterAnExpiredSendKeepsTheDoubt`

### SCN-029

- `qa/tests/security.py`: `test_scn_029_missing_csrf_or_foreign_owner_has_no_effect`, `test_scn_029_forged_internal_identity_is_ignored`, `test_scn_029_scenario_retries_stay_inside_their_session`

### SCN-030

- `qa/tests/startup.py`: `test_scn_030_web_base_images_are_pinned`, `test_scn_030_app_base_images_are_pinned`, `test_scn_030_assignments_base_images_are_pinned`, `test_scn_030_beds_base_images_are_pinned`, `test_scn_030_repeatable_startup`

### SCN-031

- `app/src/test/kotlin/dev/urgencia/app/OfficialContractTest.kt`: `scn031_fourContractsExistAsSeparateDocuments`, `scn031_officialDayIsRecognisedByItsFingerprintNotByNameOrSize`, `scn031_repositoryBaselineKeepsTheWrapperAndTheCoverageThresholds`
- `app/src/test/kotlin/dev/urgencia/app/ReferenceDocumentationTest.kt`: `scn031_documentationKeepsEachSuppliedFileNextToItsDigest`

### SCN-032

- `qa/e2e/console.test.mjs`: `SCN-032 drops a reading of the previous shift that arrives when the new one is visible`, `SCN-032 does not resend an event to the shift that another page started`
- `web/tests/component/scn_032_runs.test.tsx`: `SCN-032 · only the active run changes the view`, `SCN-032 · an action belongs to the run where it started`, `SCN-032 · the session decides what is visible`

### SCN-033

- `app/src/test/kotlin/dev/urgencia/app/EventScenariosTest.kt`: `scn033_dischargeAndHospitalizationCloseTheirVisitsAndTheHistorySurvivesARestart`, `scn033_aNewEpisodeOfTheSamePatientIsAnotherVisit`

### SCN-034

- `app/src/test/kotlin/dev/urgencia/app/CaseRunAcceptanceTest.kt`: `scn034_theExcessIsTheSameInTwoReadingsWithoutMovingTheClock`
- `app/src/test/kotlin/dev/urgencia/app/QueueScenariosTest.kt`: `scn034_theCutHasThreeExcessesAndNinetyNineHundredSecondsAgainstTheOriginalTarget`, `scn034_theExcessGrowsAtTheSecondAfterTheTargetAndAStartTakesTheVisitOutOfTheSum`, `scn034_anAdvanceOfMoreThanADayAnswers422AndChangesNothing`, `scn034_theAlertsAreThoseOfTheRevisionAnsweredWhenAnAdvanceCommitsBetweenTheReads`, `scn034_theHistoryIsThatOfTheRevisionAnsweredWhenAnAdvanceCommitsBetweenTheReads`

### SCN-035

- `app/src/test/kotlin/dev/urgencia/app/CaseRunAcceptanceTest.kt`: `scn035_twoCasesInTheSameSessionDoNotAddTheirAttemptsOrTheirVisits`
- `app/src/test/kotlin/dev/urgencia/app/PostgresOrdersTest.kt`: `scn035_aPauseAndADispatchThatRaceLeaveOneOfTheTwoOrders`
- `qa/newman/suite.py`: `SCN-035: CA5 y CA6 en turnos propios, con transiciones de operación sin duplicados e iguales tras reenviar el resultado y recargar`

### SCN-036

- `app/src/test/kotlin/dev/urgencia/app/OrderScenariosTest.kt`: `scn036_withTheProtectionOpenAResumeDoesNotLetTheHeldOrderGoOn`, `scn036_aProtectionThatOpensAgainTakesBackThePermissionsGivenBefore`, `scn036_afterTheVerifiedProbeAndTheResumeTheVisitOfTheOutageIsTheNextOne`, `scn036_theAnswerOfAProbeBelongsToItsActionAndASilenceDoesNot`
- `assignments/src/test/kotlin/dev/urgencia/assignments/AssignmentsApiTest.kt`: `scn036_theReconciliationSaysWhetherItProbed`
- `assignments/src/test/kotlin/dev/urgencia/assignments/CircuitBreakerTest.kt`: `scn036_normalOpensAfterTwoInARowAndAnOutageAfterOne`, `scn036_anAnswerBreaksTheRowButDoesNotClose`, `scn036_aRowCountedBeforeAnOutageOpensItOnce`, `scn036_theRowOfOneRunDoesNotCountForAnother`, `scn036_theProbeWaitsThirtyRealSecondsRoundedUp`, `scn036_theWaitIsRecoveredFromTheStoredDeadlineAndNeverGrows`, `scn036_changingTheDateOfTheComputerDoesNotShortenTheWait`, `scn036_onlyOneProbeRunsAndItsPlaceIsRecoveredIfItNeverEnds`, `scn036_aProbeClosesOrWaitsAgain`, `scn036_eachRunHasItsOwnProtection`, `scn036_theLibraryCountsTheRowOfEachModeAndOneProbe`
- `assignments/src/test/kotlin/dev/urgencia/assignments/HttpGatewaysTest.kt`: `scn036_onlyAValidListProvesThatTheBedSystemIsAvailable`
- `assignments/src/test/kotlin/dev/urgencia/assignments/RecoveryScenariosTest.kt`: `scn036_cb1_twoExhaustedInARowOpenInNormalAndOneInAnOutage`, `scn036_cb1_theProtectionSurvivesARestartAndIsProbedOnceAfterThirtyRealSeconds`, `scn036_cb1_theProbeThatClosesTheProtectionTellsUrgenciaBeforeItAnswers`, `scn036_cb1_aProbeThatFailsWaitsAnotherThirtySeconds`
- `qa/e2e/distributed.test.mjs`: `SCN-036 CB1 keeps the protection open through a restart, refuses early probes and lets one of several concurrent probes close it without lifting the pause`

### SCN-037

- `app/src/test/kotlin/dev/urgencia/app/ArchitectureTest.kt`: `scn037_theDomainReachesNoAdapterNoClassReachesAnotherServiceAndThePositiveControlPasses`
- `assignments/src/test/kotlin/dev/urgencia/assignments/ArchitectureTest.kt`: `scn037_theEngineReachesNoAdapterNoClassReachesAnotherServiceAndThePositiveControlPasses`
- `beds/src/test/kotlin/dev/urgencia/beds/ArchitectureTest.kt`: `scn037_theSimulationReachesNoAdapterNoClassReachesAnotherServiceAndThePositiveControlPasses`

### SCN-038

- `qa/mutation/gate.py`: `SCN-038: each of R3, R4, R5 and R7 has mutants in its report, the tests of each rule detect its controlled change and no mutant survives without a review`

### SCN-039

- `qa/isolated/shared.py`: `SCN-039 the queue, alerts, errors and recovery have no serious or critical violation on desktop and mobile, and the negative control is detected`

### SCN-040

- `qa/isolated/shared.py`: `SCN-040 a warm read keeps its p95 under 500 ms with no crossing or wrong answer in the nominal load and again after the stress`
