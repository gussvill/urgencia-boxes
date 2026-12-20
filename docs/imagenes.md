# Inventario de imágenes

Estas son todas las imágenes que nombran los archivos del repositorio para construir, arrancar o publicar el producto, ni una más ni una menos. Las cuatro propias del producto se construyen aquí con `scripts/build-images.sh` y Compose nunca las descarga (`pull_policy: never`). Toda imagen que viene de un registro está fijada por versión y por digest sha256, así que su etiqueta no puede cambiar de contenido.

`imageInventoryTest` (`qa/tests/image_inventory.py`, sin red y sin el demonio de Docker) compara esta tabla con los archivos de Compose, también como Docker Compose los resuelve, los Dockerfile, `scripts/build-images.sh`, `infra/plan.json` (lo que sube la publicación y el revisor que usa) y la lista de imágenes que `docs/setup.md` manda traer. Falla si sobra o falta una imagen, si una imagen de un registro no lleva versión y digest o usa una etiqueta como `latest`, si la base de una imagen propia no es la de su Dockerfile o si una clase no corresponde al uso. Para repetirla sola:

```sh
./gradlew imageInventoryTest
```

## Entorno de ejecución

Los tres servicios usan Temurin 21 sobre UBI 10 Minimal. La web usa Nginx 1.26 con los parches de Red Hat para UBI 10. Las cuatro imágenes se fijan por digest y se revisan con Trivy después de incluir los artefactos de la aplicación. El resultado corresponde al contenido de cada imagen y a la base de avisos disponible al ejecutar el análisis.

## Clases

- `propia`: imagen del producto que construye `scripts/build-images.sh` desde su Dockerfile.
- `tercero`: imagen de un registro que ejecuta Docker Compose.
- `base`: imagen de un registro sobre la que se construye una imagen propia.
- `publicación`: imagen que solo prepara `infra/publish.py` para la máquina publicada en AWS.
- `herramienta`: imagen de un registro que usa la publicación para revisar las demás.

## Imágenes

| Imagen | Clase | Origen | Base | Uso |
| --- | --- | --- | --- | --- |
| `urgency-web:local` | propia | `web/Dockerfile` | `registry.access.redhat.com/ubi10/nginx-126:10.3@sha256:8ee0d86bc3400b99bacdf4643609e045010019ec5b8ae07cf1f41232bcbd102d` | Consola y proxy público: servicio `web` de `compose.yaml` y observador de `qa/newman/compose.qa.yaml` |
| `urgency-app:local` | propia | `app/Dockerfile` | `eclipse-temurin:21-jre-ubi10-minimal@sha256:2154870d112bfbc361a06abfa59dca0a3b82a7cc397f8998e170aef54be8ce81` | Urgencia: servicio `app` |
| `urgency-assignments:local` | propia | `assignments/Dockerfile` | `eclipse-temurin:21-jre-ubi10-minimal@sha256:2154870d112bfbc361a06abfa59dca0a3b82a7cc397f8998e170aef54be8ce81` | Asignaciones: servicio `assignments` |
| `urgency-beds:local` | propia | `beds/Dockerfile` | `eclipse-temurin:21-jre-ubi10-minimal@sha256:2154870d112bfbc361a06abfa59dca0a3b82a7cc397f8998e170aef54be8ce81` | Camas: servicios `beds` y `beds-official` (perfil `official-qa`) |
| `postgres:18@sha256:768da55bc59463b98ff61568830df30af8bd092a37cd58b96de65ce3ceb8b2a1` | tercero | Docker Hub | — | Base de datos: servicio `db` |
| `apache/kafka:4.2.2@sha256:1213eb3943d551e5ed1fca7a4e109001cee35770b66a02a0c37a8964efe09b69` | tercero | Docker Hub | — | Broker de eventos: servicio `kafka` (perfil `kafka`) |
| `registry.access.redhat.com/ubi10/nginx-126:10.3@sha256:8ee0d86bc3400b99bacdf4643609e045010019ec5b8ae07cf1f41232bcbd102d` | base | registry.access.redhat.com | — | Base de `urgency-web:local` |
| `eclipse-temurin:21-jre-ubi10-minimal@sha256:2154870d112bfbc361a06abfa59dca0a3b82a7cc397f8998e170aef54be8ce81` | base | Docker Hub | — | Base de las tres imágenes Kotlin |
| `urgency-deploy:local` | publicación | `infra/Dockerfile` | `scratch` | Archivos que la máquina publicada copia; no ejecuta nada |
| `urgency-postgres:local` | publicación | copia de `postgres:18@sha256:768da55bc59463b98ff61568830df30af8bd092a37cd58b96de65ce3ceb8b2a1` | — | Servicio `db` de `infra/compose.cloud.yaml`: la máquina no llega al registro y carga esta copia |
| `ghcr.io/aquasecurity/trivy:0.76.0@sha256:2416d1f74045b57274df1a340eee6b510cacd73c66a6ccb8da092b117eb7d222` | herramienta | GitHub Container Registry | — | Revisión de vulnerabilidades de las imágenes antes de publicarlas (`infra/plan.json`) |

Queda fuera de la tabla una imagen que ningún archivo nombra: `testcontainers/ryuk:0.14.0`, el contenedor auxiliar con el que Testcontainers borra los suyos al terminar. Lo elige la biblioteca, por etiqueta y sin digest, y solo lo usan las pruebas de Kotlin con contenedores (`postgresTest`, `recoveryTest` e `integrationTest`). El producto no lo ejecuta ni lo publica.

Las imágenes propias no tienen digest en el repositorio: se construyen en cada equipo a partir del mismo commit. La publicación registra el digest de cada imagen construida al subirla, como explica `docs/aws.md`.
