# Mensajería: entrega de eventos por Kafka

Este documento describe cómo Urgencia recibe eventos de un tema de Kafka cuando se activa el perfil de integración, qué mensaje espera, cuándo confirma su posición en el tema, qué hace con una reentrega y qué aparta sin detener los mensajes siguientes. Las reglas de los eventos están en `docs/eventos.md` y las de la cola en `docs/cola.md`.

## Reglas

- El consumidor existe solo en el perfil de integración: `URGENCY_KAFKA_ENABLED=true` (propiedad `urgency.kafka.enabled`), que `compose.yaml` pasa a Urgencia y que `URGENCY_KAFKA_ENABLED=true ./dev up` activa junto con el broker del perfil `kafka`. Con el valor por defecto, `false`, Urgencia no crea plantilla, administrador, fábricas de productor y consumidor ni registro de escuchadores de Kafka: `Application` excluye la configuración de Kafka de Spring Boot y `KafkaIntakeConfiguration` la importa solo con el perfil activo. Sin perfil tampoco hay consumidor, receptor ni contenedor de escucha, y Urgencia no necesita broker para arrancar ni para responder. Con el perfil activo y el broker ausente, Urgencia arranca y su readiness no cambia: el consumidor reintenta conectar sin detener nada.
- Un mensaje entra por el mismo procesador de eventos que `POST /api/v1/events` (`EventProcessor.record`). Un mensaje y una petición que llevan el mismo evento tienen, una vez dentro del procesador, los mismos efectos: la misma validación del evento, el mismo orden de recepción, la misma cola, las mismas alertas, las mismas reservas y los mismos rechazos de las reglas de visita. Lo que HTTP decide antes de llegar al procesador no se repite igual: el mensaje no pasa por la cookie, el token CSRF, la cuota de escrituras ni el límite de la capa HTTP, y lo que no se puede aplicar se aparta con un código en lugar de contestarse con un estado (ver «Lo que se aparta»). La vigencia de la sesión sí se exige, con la misma regla.
- La posición (offset) se confirma después de que la transacción de los datos se confirmó, nunca antes. La escribe el propio escuchador con confirmación manual inmediata; el consumidor no confirma posiciones por su cuenta. Si el proceso se detiene entre la confirmación de los datos y la de la posición, el mensaje vuelve a llegar tras el reinicio y no cambia nada: ni cuenta otra línea, ni repite visitas, avisos ni reservas.
- Un fallo al guardar no confirma la posición y repite el mismo mensaje cada segundo hasta que el guardado resulta, sin saltarlo ni pasar al siguiente. Un mensaje que no se puede leer no es un fallo de guardado: se aparta (ver más abajo) y la posición sí se confirma.
- Los mensajes de una corrida llevan su identificador como clave del registro, de modo que van a una misma partición y se aplican en el orden en que llegaron. Los de corridas distintas pueden mezclarse en una partición o repartirse entre varias: cada corrida conserva su propio orden de recepción y un evento con el mismo `event_id` en dos corridas son dos eventos.
- La identidad de la recepción no es el `event_id`: va en la cabecera `Idempotency-Key` del registro, con las mismas reglas que la de HTTP: una sola, de 1 a 256 caracteres. Los bytes de la cabecera se leen como ISO-8859-1, como el servidor lee las cabeceras de una petición, de modo que los mismos bytes dan la misma clave por los dos canales y bytes distintos nunca dan la misma; una clave con letras fuera de ASCII escrita en UTF-8 es, por tanto, un carácter por byte. Se admite el tabulador y se rechaza cualquier otro carácter de control (códigos 0 a 31 y 127). Es la clave de idempotencia de la sesión, la misma que comparten HTTP, las importaciones y los escenarios. Repetir un mensaje con su clave y su contenido devuelve la respuesta guardada y no cambia nada; la misma clave con otro contenido responde `idempotency_conflict`; el mismo evento con otra clave se registra como `duplicate`, una línea más que se informa.
- Una clave que la sesión ya guardó se contesta con lo guardado aunque la sesión haya empezado después otra corrida. Una clave nueva solo se aplica si la corrida del mensaje es la corrida activa de su sesión, como en HTTP.
- La sesión de la corrida debe estar vigente por la regla que aplica HTTP (`Sessions.isActive`): vista hace menos de 60 minutos y abierta hace menos de 4 horas. Si no lo está, el mensaje se aparta con `session_expired`, también si es la reentrega de una clave ya guardada, porque HTTP contestaría 401 a cualquier petición de esa sesión. Un mensaje no cuenta como uso de la sesión: no renueva `last_seen_at` (el escuchador no escribe en la sesión), de modo que quien solo escribe en el tema no mantiene viva una sesión que nadie usa. La mantiene viva lo que se hace por HTTP y, en cualquier caso, termina a las 4 horas de abrirse. El borrado de las sesiones vencidas con sus corridas lo hace, como siempre, la apertura de otra sesión.
- El mensaje no pasa por la cookie, el token CSRF, la cuota de escrituras ni el límite de tamaño de la capa HTTP. El tamaño se limita igual que allí: `urgency.limits.body` (16 KiB). La corrida la dice la clave del registro; quien puede escribir en el tema puede escribir en cualquier corrida, y la red `events` que lo une a Urgencia es interna.
- El consumidor no trae los códecs lz4 ni snappy: `app/build.gradle.kts` excluye `lz4-java` y `snappy-java` de `kafka-clients`, cuya última versión (4.4.0) los declara con vulnerabilidades conocidas. Por eso el broker guarda los mensajes sin comprimir (`compression.type=uncompressed`, en `compose.yaml` y en el broker de las pruebas) y recomprime lo que le llegue, de modo que el consumidor nunca lee un lote lz4 o snappy; un productor puede enviar sin comprimir o con gzip, que trae el JDK.

## Mensaje

| Parte del registro | Contenido |
| --- | --- |
| Clave | El `runId` de la corrida (1 a 128 caracteres entre letras, cifras, `_` y `-`) |
| Cabecera `Idempotency-Key` | La identidad de la recepción, una sola |
| Valor | El mismo JSON que `POST /api/v1/events`, en UTF-8 y con zona explícita |

Configuración, en `application.properties` y sustituible por variables de entorno:

| Propiedad | Valor por defecto |
| --- | --- |
| `urgency.kafka.enabled` | `false` |
| `urgency.kafka.topic` | `urgency.events` |
| `urgency.kafka.group` | `urgency-app` |
| `spring.kafka.bootstrap-servers` | `kafka:9092` en Compose (`SPRING_KAFKA_BOOTSTRAP_SERVERS`) |

El grupo empieza por el principio del tema si no tiene posición guardada (`auto-offset-reset=earliest`).

## Lo que se aparta

Un mensaje que no se puede aplicar ahora ni nunca se aparta con un código, no se guarda y su posición se confirma, de modo que no detiene la partición. El registro de Urgencia anota solo el código (o el estado de la respuesta), la partición y la posición: nunca la clave de la recepción ni el cuerpo.

| Código | Causa |
| --- | --- |
| `run_required` | La clave del registro falta o no es un identificador |
| `idempotency_key_required` | La cabecera falta, está repetida, vacía, supera 256 caracteres o tiene un carácter de control distinto del tabulador |
| `malformed_body` | El valor falta, no es UTF-8, no es un único objeto JSON o repite claves |
| `payload_too_large` | El valor supera el límite de 16 KiB |
| `invalid_event` | El objeto no cumple el esquema del evento (campos, tipo, fecha con zona, categoría, box) |
| `run_not_found` | Ninguna sesión tiene esa corrida |
| `session_expired` | La sesión de la corrida lleva una hora sin uso o 4 horas abierta, la regla de HTTP. No se guarda nada y la sesión no se renueva |
| `run_not_active` | La corrida no es la activa de su sesión y la clave no estaba guardada |

Lo que el procesador responde con otro estado, por ejemplo `idempotency_conflict` o `replay_read_only`, no se aparta: es la respuesta que HTTP daría, no cambia nada y la posición se confirma. Un rechazo de las reglas de visita (`invalid_transition`, `time_regression`, `event_id_conflict`) es una línea recibida, queda en el historial en el orden de recepción y se informa una sola vez aunque el mensaje vuelva a llegar.

## Almacenamiento

No hay tablas nuevas. La corrida de un mensaje se busca en `run` con el identificador como parámetro enlazado y su sesión se lee y se bloquea en `web_session` con el almacén de sesiones (`JdbcRunSessions`); el resto usa las tablas de `docs/eventos.md`. La transacción que bloquea la sesión, comprueba su vigencia y la corrida activa y aplica el evento es una sola, y el procesador se une a ella.

El perfil `kafka` de Compose no tiene almacenamiento durable (`docs/security/OPS-001-controls.md`): al recrear el contenedor se pierden el tema, los mensajes y las posiciones. No se añade ningún volumen. La base de datos es la fuente de verdad: lo recibido está en `received_event` y la clave de cada recepción en `session_action`, así que un tema que se pierde no pierde eventos aplicados, y un tema que vuelve a entregar mensajes ya aplicados no cambia nada. Los mensajes que no llegaron a aplicarse antes de perder el broker no se reconstruyen desde la base.

## Pruebas

```sh
./gradlew test integrationTest
```

`test` ejecuta, sin broker ni base de datos, la regla de vigencia de la sesión en sus dos límites (`SessionsActiveRuleTest`), la entrada de mensajes sobre el almacén en memoria con un reloj inyectado (`KafkaEventIntakeTest`), el escuchador y el orden entre guardado y confirmación (`KafkaEventListenerTest`), la búsqueda y el bloqueo de la sesión de la corrida (`JdbcRunSessionsTest`) y el cableado: sin perfil el contexto no tiene plantilla, administrador, fábricas, propiedades ni registro de escuchadores de Kafka (`KafkaBaseProfileTest`), y con perfil el contenedor lee el tema, confirma de forma manual y su manejador de errores repite cada segundo sin fin (`KafkaIntegrationProfileTest`, que lee el reintento del manejador instalado en el contenedor).

`integrationTest` ejecuta las clases con la etiqueta `integration` de `app`. `KafkaDeliveryTest` levanta un Kafka real con la imagen de `compose.yaml` y una base de datos PostgreSQL real, y necesita Docker. `KafkaDeliveryTest` no forma parte de `test`, y `integrationTest` no cuenta para la cobertura.

Las pruebas se identifican por escenario con el prefijo `scnNNN_` del nombre del método:

- SCN-003: `scn003_*` en `KafkaEventIntakeTest`, `KafkaEventListenerTest`, `KafkaBaseProfileTest`, `KafkaIntegrationProfileTest` y `KafkaDeliveryTest` (una reentrega aplica una vez, la clave se comparte con HTTP, la cola, las alertas, las reservas y los rechazos de Kafka son los de HTTP, el arranque sin broker, la sesión vencida que HTTP rechazaría con 401, la lectura de la clave de recepción, un lote gzip que el consumidor aplica sin códecs lz4 ni snappy y el tema que el broker guarda sin comprimir).
- SCN-004: `scn004_*` en `KafkaEventIntakeTest`, `KafkaEventListenerTest`, `JdbcRunSessionsTest` y `KafkaDeliveryTest` (orden por corrida con turnos mezclados en varias particiones, desorden de negocio, aislamiento entre corridas).
- SCN-012: `scn012_*` en `KafkaEventIntakeTest`, `KafkaEventListenerTest`, `KafkaIntegrationProfileTest` y `KafkaDeliveryTest` (caída entre la confirmación de los datos y la de la posición, repetición tras el reinicio, rechazos en orden de recepción, mensaje ilegible apartado).

## Límites conocidos

- La autenticación del broker no se acredita (`docs/security/OPS-001-controls.md`, R5). El mensaje confía en la corrida de su clave.
- El rechazo de un alta prematura es el de las reglas de visita: una línea `rejected` con `invalid_transition`. No hay cola de mensajes muertos: lo apartado deja solo una línea del registro con su código y su posición.
- Un fallo de guardado que nunca se resuelve detiene la partición del mensaje, por diseño: el mensaje no se salta y no se confirman posiciones posteriores de esa partición. La concurrencia del contenedor es 1 (no se configura `spring.kafka.listener.concurrency`): un solo hilo atiende todas las particiones asignadas a la instancia y es el que espera entre reintentos, de modo que el fallo también puede retrasar o impedir que avancen las demás particiones de la instancia, no solo la del mensaje que falla.
- El tema de Compose se crea solo cuando algo lo pide, con una partición. Las pruebas lo crean con las particiones que necesitan.
- Las posiciones viven en el broker, que en Compose no es durable. Con otro grupo o con un broker nuevo, el tema se lee desde el principio y la idempotencia hace inofensiva la repetición.
