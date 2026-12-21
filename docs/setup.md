# Arranque local con Docker Compose

Esta guía describe cómo levantar el entorno local de forma reproducible, cómo comprobar que quedó sano y cómo detenerlo sin perder datos.

## Requisitos

- JDK 21. Gradle compila los tres servicios Kotlin con esa versión.
- Node.js con npm, para compilar la interfaz web con Vite.
- Python 3.11 o posterior. Lo usan `./dev` y la suite de arranque.
- Bash, que ejecuta `scripts/build-images.sh`.
- Docker Engine con Docker Compose v2 y buildx.

Las imágenes base (Temurin 21, nginx, PostgreSQL 18 y Kafka) se fijan por versión y digest. La construcción de las imágenes propias no usa red (`--pull=false` y `--network=none`), por lo que esas bases deben estar disponibles en la caché local de Docker antes del primer arranque. Compose nunca descarga las imágenes propias.

En un equipo que no las tiene, se traen una vez con red. Cada referencia es la de `app/Dockerfile`, `web/Dockerfile` y `compose.yaml`, y la etiqueta se añade porque la construcción sin red la busca por nombre:

```sh
for ref in \
  eclipse-temurin:21-jre-ubi10-minimal@sha256:2154870d112bfbc361a06abfa59dca0a3b82a7cc397f8998e170aef54be8ce81 \
  registry.access.redhat.com/ubi10/nginx-126:10.3@sha256:8ee0d86bc3400b99bacdf4643609e045010019ec5b8ae07cf1f41232bcbd102d \
  postgres:18@sha256:768da55bc59463b98ff61568830df30af8bd092a37cd58b96de65ce3ceb8b2a1 \
  apache/kafka:4.2.2@sha256:1213eb3943d551e5ed1fca7a4e109001cee35770b66a02a0c37a8964efe09b69
do
  docker pull "$ref" && docker tag "${ref%%:*}@${ref#*@}" "${ref%@*}"
done
```

Las pruebas de Kotlin con contenedores usan además `testcontainers/ryuk:0.14.0`, que Testcontainers trae por su cuenta la primera vez (ver `docs/imagenes.md`). Sin red, esa imagen también debe estar en la caché.

## Alcance

El arranque deja en marcha:

- `urgency-web:local`: nginx con la interfaz compilada. Es el único servicio que publica un puerto, `127.0.0.1:8080`. Solo reenvía al servicio de Urgencia las rutas y métodos públicos bajo `/api/v1` y deniega Actuator, las rutas internas y Camas. Solo atiende `http://127.0.0.1:8080` y `http://localhost:8080`; con cualquier otro nombre en `Host` responde 421.
- `urgency-app:local` (Urgencia, puerto interno 8080), `urgency-assignments:local` (Asignaciones, 8082) y `urgency-beds:local` (Camas, 8081). Cada servicio tiene su imagen, su sonda de salud y sus migraciones Flyway.
- PostgreSQL 18 con la base `urgency` y el volumen `pgdata`. Cada servicio usa su propio par esquema y rol: `urgency` con `urgency_app`, `assignments` con `assignments_app` y `beds` con `beds_app`. El administrador de la base solo se usa para aprovisionar.
- Redes internas separadas para la API, el despacho, la simulación, los eventos, cada esquema de datos y el perfil de QA oficial. La base y el broker no se exponen al host.

Todos los contenedores propios se ejecutan con el usuario 10001, sistema de archivos raíz de solo lectura, temporales en memoria, sin capacidades añadidas y con límites de memoria, CPU y procesos.

La asignación de box de Urgencia está en `docs/asignaciones.md`, Camas simula reservas por turno (ver «Límites de Camas») y Urgencia recibe eventos de un tema de Kafka con el perfil `kafka` (ver `docs/mensajeria.md`), pero que el arranque quede sano no demuestra esas funciones.

## Primer arranque

```sh
./dev up
```

En un clon limpio, `./dev up`:

1. Genera siete valores aleatorios distintos en un directorio privado fuera del checkout: el indicado por `URGENCY_SECRETS_DIR` o, si no se define, `$HOME/.config/urgency-demo`. Los archivos son `db-admin`, `db-app`, `db-assignments`, `db-beds`, `app-token`, `assignments-token` y `beds-token`.
2. Construye las cuatro imágenes locales, salvo que `URGENCY_PREBUILT=true` indique que ya están construidas.
3. Aprovisiona de forma idempotente los esquemas y los roles, y restringe los privilegios de `PUBLIC`.
4. Levanta los servicios y espera sus sondas con un plazo acotado.

Cada servicio recibe solo las claves que necesita, como archivos montados que Spring lee con `configtree`. Las claves nunca se pasan por argumentos ni por variables de entorno, no se registran y no se copian a las imágenes. No guarde ese directorio en el repositorio.

## Segundo arranque

Ejecute otra vez `./dev up` en el mismo equipo. El comando reutiliza las claves existentes y el mismo volumen `pgdata`. Flyway valida las migraciones ya aplicadas en lugar de repetirlas, y los datos escritos antes siguen disponibles. Si algo falla, el comando termina con error y conserva el volumen.

## Recuperación de claves faltantes

Si existe el volumen de la base pero faltan archivos de claves, `./dev up` se detiene antes de arrancar los servicios, no modifica el volumen e informa que hay credenciales pendientes de recuperar. Lo mismo ocurre si el conjunto de claves está incompleto.

Para continuar, restaure los siete archivos originales en el mismo directorio, con permisos de lectura solo para su usuario, y vuelva a ejecutar `./dev up`. No genere claves nuevas para un volumen existente: la base conserva las credenciales originales.

Si las claves originales se perdieron, la única salida es descartar los datos locales a propósito. Esa decisión borra todo lo guardado: detenga el entorno con `./dev down`, elimine el volumen `pgdata` del proyecto `urgency-demo` con `docker volume rm urgency-demo_pgdata` y arranque de nuevo.

## Perfiles

- Base, sin broker: es el arranque por defecto. Urgencia sigue disponible aunque falten Asignaciones, Camas o Kafka.
- `kafka`: `URGENCY_KAFKA_ENABLED=true ./dev up` añade un broker Kafka en la red interna de eventos, sin puertos hacia el host, y activa en Urgencia el consumidor del tema `urgency.events` (ver `docs/mensajeria.md`). Sin este perfil Urgencia no crea consumidor, plantilla ni administrador de Kafka.
- `official-qa`: levanta `beds-official`, la misma imagen de Camas en modo aislado (`BEDS_SCOPE=isolated`), con almacén efímero y el escenario de `BEDS_SCENARIO` (`success` si no se define). Solo se conecta a la red `official_qa`, sin puertos al host, sin credenciales, sin base de datos y sin Flyway. Su sonda es `/actuator/health/readiness`, no `/estado`, para que un escenario `offline` siga contando como instancia viva. `BEDS_SEED`, `BEDS_FAST_MODE` y `BEDS_CAPACITY` también llegan a esta instancia y a `beds`. La suite de arranque lo usa con `offline` y con el escenario por defecto. Para levantarlo a mano después de `./dev up`: `docker compose --profile official-qa up -d --wait beds-official`.

## Límites de Camas

- Camas no es accesible desde el host ni a través de la web. Solo Asignaciones la consume, por la red interna de simulación.
- En modo compartido (`BEDS_SCOPE=shared`), `GET /estado` y `POST /asignar` exigen las cabeceras internas `X-Run-Id` y `X-Service-Token`, cada una una sola vez. Solo se aceptan los turnos que lista `BEDS_TEST_RUN_ID` (nombres separados por comas; la suite de arranque define `ops-startup` y `ops-startup-b`) y los turnos de sesión (`run-` seguido de un UUID, o un UUID canónico en minúsculas sin prefijo), con el máximo y la ventana de `docs/beds-simulator.md`. Cualquier otro turno recibe 403.
- Cada turno es un simulador independiente: sus reservas, su modo y su secuencia de fallos no se comparten con otro turno, aunque repitan paciente o clave. El estado de cada turno se guarda en la base (esquema `beds`), así que un reinicio conserva las reservas: la suite de arranque lo comprueba reiniciando la pila y leyendo `GET /estado` de dos turnos.
- Con el modo normal, `POST /asignar` espera de 0 a 6 segundos y una llamada de cada cinco responde 503. La misma clave devuelve siempre el mismo box. El detalle, los modos, la semilla y el modo rápido están en `docs/beds-simulator.md`.
- En modo aislado, Camas rechaza cualquier petición que traiga `X-Run-Id` o `X-Service-Token`, y no tiene credencial de servicio, de modo que cualquier petición a `/internal/**` responde 403 `{"code":"forbidden"}` con cualquier método y tipo de contenido, antes de llegar a una ruta.
- Que la red permita llegar a la sonda de Camas no concede permiso de negocio: la autorización la decide el propio servicio.

## Comprobación

```sh
curl -fsS http://127.0.0.1:8080/healthz
curl -fsS http://127.0.0.1:8080/api/v1/health
docker compose ps
```

`/healthz` mide la web. `/api/v1/health` responde `{"status":"ok"}` cuando Urgencia está lista y 503 con `{"code":"not_ready"}` cuando no lo está; no informa detalles de otros servicios ni de la infraestructura. `docker compose ps` debe mostrar los servicios como `healthy` y un único puerto publicado en `127.0.0.1:8080`.

La verificación completa usa Gradle: `./gradlew startupTest` ejecuta dos arranques en un proyecto Compose aislado, escribe y relee un dato centinela sintético, compara el volumen y el historial de migraciones, prueba que cada rol rechaza la lectura y la escritura en esquemas ajenos y comprueba los perfiles `kafka` y `official-qa`.

`./gradlew securityTest` levanta otro proyecto Compose aislado y comprueba las sesiones, la propiedad de los turnos, los límites, las credenciales de servicio y la forma de los errores. Los controles y sus valores están en [SEC-001](security/SEC-001-controls.md). Las dos tareas publican `127.0.0.1:8080`: ejecute antes `./dev down` si el entorno local está en marcha.

`./gradlew infrastructureTest` revisa la definición de la publicación en AWS y ensaya la máquina con contenedores locales, sin cuenta ni credenciales. Reconstruye las imágenes `:local` y usa el puerto 8080, así que necesita la demo local detenida. La publicación se describe en [aws.md](aws.md).

## Parada sin pérdida de datos

```sh
./dev down
```

Detiene y elimina los contenedores de todos los perfiles y conserva el volumen `pgdata` y las claves. El siguiente `./dev up` recupera los mismos datos. No use `docker compose down -v` ni borre el directorio de claves si quiere conservar los datos.
