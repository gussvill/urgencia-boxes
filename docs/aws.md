# Publicación en AWS: preparación, costos y retiro

Estado: preparado y sin desplegar. Esta guía y los archivos de `infra/` no crean recursos ni autorizan gasto. Las órdenes que usan `aws` son para quien tenga la autorización; ninguna se ha ejecutado ni contrastado con una cuenta.

## Qué se publica

Una única dirección HTTPS, la que entrega API Gateway, delante de cuatro tareas privadas de ECS Fargate (web, Urgencia, Asignaciones y Camas) y una base PostgreSQL 18 privada.

| Tramo | Definición | Protección |
|---|---|---|
| Navegador a API Gateway | HTTP API con cuatro rutas: `GET /`, `GET /assets/*`, `GET /api/v1/*` y `POST /api/v1/*` | HTTPS con el certificado del proveedor, límite de frecuencia por ruta, cerrada por defecto |
| API Gateway a balanceador interno | Enlace privado con la VPC | HTTPS con un certificado propio cuyo nombre se verifica |
| Balanceador a web | Solo la tarea web es destino | HTTP dentro de la VPC, limitado por grupos de seguridad |
| Entre servicios | Nombres privados en `urgency.internal` | HTTP dentro de la VPC, un grupo de seguridad por servicio y credencial por destino |
| Servicios a base | Puerto 5432 desde los tres servicios Kotlin y las tareas de un solo uso | TLS con verificación completa del servidor |

No hay cifrado extremo a extremo: los tramos del balanceador a web y entre servicios van en HTTP dentro de la red privada. La VPC no tiene salida ni entrada a Internet. Las imágenes, los registros y los secretos llegan por puntos de conexión privados. Las tareas, la base y esos puntos de conexión están en una sola zona.

La sesión anónima vive en PostgreSQL, por lo que reemplazar una tarea no la pierde. Comprobarlo sobre la dirección pública corresponde a ENT-04.

### Diferencias con el arranque local

Las tareas usan las mismas imágenes que `./dev up`, elegidas por digest. Cambia lo siguiente:

| Aspecto | Local | Nube |
|---|---|---|
| Credenciales | Archivos montados | Variables del proceso, desde Secrets Manager |
| Conexión a la base | Red interna de Compose | TLS con `verify-full` y la raíz regional |
| Configuración de la web | La de la imagen | Reescribe al arrancar el nombre publicado, el DNS y el destino de Urgencia |
| Orígenes admitidos por Urgencia | Valor local | `URGENCY_ALLOWED_ORIGINS` con la dirección pública. La implementa la tarea de sesiones; hasta integrarla no tiene efecto |
| CPU y memoria | 1 CPU y 768 MB por servicio | 0,25 vCPU y 512 MB la web; 0,5 vCPU y 1 GB cada servicio Kotlin |
| `no-new-privileges` y `pids_limit` | Activos, con 256 procesos | No se definen en Fargate. Se mantienen el usuario 10001, la raíz de solo lectura y la ausencia de capacidades |
| Temporales | `tmpfs` en memoria | Volumen efímero de la tarea. Un contenedor inicial ajusta sus permisos y termina |
| Plazo inicial de la sonda (`start_period`) | 30 segundos | 60 segundos |
| Arquitectura | La del equipo | `linux/amd64` (X86_64) |

## Archivos

| Archivo | Contenido |
|---|---|
| `infra/foundation.json` | Presupuesto con alarmas y repositorios privados de imágenes |
| `infra/network.json` | Red privada, flujos permitidos, balanceador interno y dirección pública |
| `infra/services.json` | Base, secretos, cuatro servicios y tarea de aprovisionamiento |
| `infra/probe.json` | Destino sintético para ENT-00 |
| `infra/restore.json` | Tarea que marca y comprueba una copia, e instancia separada para restaurarla |
| `infra/plan.json` | Fases, límites, tráfico admitido, precios supuestos e inventario de imágenes |
| `infra/validate.py` | Revisión sin red ni credenciales |

Las plantillas son CloudFormation en JSON. El proveedor guarda el estado, muestra los cambios antes de aplicarlos y retira cada conjunto completo, sin herramientas adicionales.

## Validación sin desplegar

```sh
python3 infra/validate.py
./gradlew infrastructureTest
```

La primera orden revisa referencias, exposición, flujos, permisos, etiquetas, costos, tamaños e inventario. La segunda añade definiciones inseguras que deben rechazarse y un ensayo local: levanta las tareas tal como están escritas, en una red sin salida, contra un PostgreSQL que solo acepta TLS y cuyo administrador no es superusuario.

Esto no demuestra que el proveedor acepte las plantillas, que haya cuota o que la ruta pública funcione. Esa evidencia requiere una cuenta y una autorización.

## Costos en CLP

El gasto autorizado es cero. Las cifras son una estimación registrada el 17 de diciembre de 2026 a partir de `infra/plan.json`, con impuesto.

| Fase | Duración máxima | Estimación | Peor caso | Límite de la fase | `MonthlyLimitUsd` |
|---|---|---|---|---|---|
| ENT-00, prueba de conectividad | 4 horas | 1.702 CLP | 1.961 CLP | 5.000 CLP | 5 USD |
| ENT-04, demo completa | 120 horas | 29.925 CLP | 37.886 CLP | 40.000 CLP | 40 USD |
| Total | | 31.627 CLP | 39.847 CLP | 45.000 CLP | |

El peor caso supone que alguien mantiene las cuatro rutas en su límite de frecuencia durante toda la fase. La validación exige que quepa en el límite de esa fase. Con 168 horas no cabría, por eso la demo dura 120.

La estimación incluye las zonas DNS, las copias de la base durante siete días, un ensayo de restauración de cuatro horas y las tareas de un solo uso. Queda fuera el registro de un dominio, que es una decisión abierta descrita en [Certificados](#certificados).

Supuestos por confirmar antes de pedir cualquier autorización:

- **Precios.** Son precios públicos de lista de la región de referencia, anotados sin consultarlos ese día. Cada fila de `infra/plan.json` indica la página oficial donde confirmarla y lleva `confirmed: false`.
- **Cambio.** 1.000 CLP por dólar, un valor redondo de planificación. Con más de unos 1.055 CLP por dólar, el peor caso de ENT-04 ya no cabe y hay que acortar la fase.
- **Impuesto.** 19 % sobre servicios digitales. Depende del perfil de facturación.
- **Enlace privado.** Se supone sin cargo por hora para una HTTP API.
- **Solicitudes rechazadas.** Se supone que las que superan el límite de frecuencia no se cobran.
- **Tamaño de las respuestas.** 64 KB por respuesta de la API, sin medir.
- **Región.** `us-east-1` es solo la referencia de precios. Otra región cambia la estimación.
- **Consumo.** Las cantidades habituales de tráfico, registros e imágenes son supuestos. Las de cómputo, base, secretos y puntos de conexión se cuentan en las plantillas.

### Presupuesto y alarmas

`MonthlyLimitUsd` no tiene valor por defecto: se fija con el de la fase aprobada, 5 para ENT-00 y 40 para ENT-04. La plantilla no admite más de 40. Si el cambio confirmado supera los 1.000 CLP por dólar, se baja `budgetUsd` en la autorización hasta que el producto quepa en el límite aprobado.

El presupuesto cuenta todo el gasto de la cuenta en el mes. Avisa al 50 %, 80 % y 100 % del gasto real y al 100 % del previsto. **Las alarmas llegan con horas de retraso y no cortan nada.** Lo que limita el gasto es la frecuencia admitida en cada ruta y la hora de retiro acordada.

Los límites de frecuencia son aproximados: el proveedor los aplica como objetivo, no como un tope exacto. Son compartidos por todos los visitantes, así que una persona que abuse de la dirección también deja sin servicio a las demás.

## Certificados

- **Público.** Lo emite y renueva el proveedor para la dirección de API Gateway. No cubre el tramo interno.
- **Interno.** `InternalTransport` vale `https` por defecto y la plantilla se niega a crear la red sin `InternalCertificateArn` e `InternalServerName`. El certificado se solicita en Certificate Manager, en la misma región, y se valida por DNS. Debe figurar como emitido antes de crear la red. Su nombre no necesita resolver a ninguna dirección.
- **Base.** `DatabaseCaCertificate` recibe la raíz pública regional `rds-ca-rsa2048-g1`, en PEM y codificada de nuevo en base64 en una sola línea.

**Decisión abierta del titular.** El certificado interno exige controlar un dominio público. Hay que elegir una opción antes de ENT-00 y anotarla como `internalName` en la autorización:

| Opción | `internalName` | Costo | Consecuencia |
|---|---|---|---|
| Usar un dominio propio ya registrado | `owned` | La zona DNS, ya incluida | El tramo interno va cifrado y verificado |
| Registrar un dominio | `registered` | Unos 15 USD al año, 17.850 CLP con impuesto, por confirmar | Igual que la anterior. Queda fuera del límite de las fases y necesita su propio monto aprobado en `registrationClp` |
| No usar dominio | `http` | Ninguno | `InternalTransport=http`: el tramo entre API Gateway y el balanceador queda sin cifrar dentro de la red privada |

## Autorizaciones

ENT-00 y ENT-04 se aprueban por separado, cada una con su archivo fuera del repositorio. Aprobar la prueba de conectividad no abre la publicación. El archivo recoge el límite, el presupuesto, el horario y los precios confirmados, con una entrada en `usd` por cada fila de `infra/plan.json`:

```json
{
  "phase": "ENT-00", "approvedOn": "AAAA-MM-DD", "limitClp": 5000, "budgetUsd": 5,
  "internalName": "owned",
  "startsAt": "AAAA-MM-DDTHH:MM:SS-03:00", "retireAt": "AAAA-MM-DDTHH:MM:SS-03:00",
  "clpPerUsd": 0, "taxPercent": 0, "usd": {"fargate-vcpu": 0}
}
```

Los parámetros van en otra carpeta, también fuera del repositorio, con un archivo por conjunto (`network.json`, por ejemplo) en el formato de CloudFormation:

```json
[{"ParameterKey": "RetireBy", "ParameterValue": "AAAA-MM-DD"}]
```

```sh
python3 infra/validate.py --phase ENT-00 --approval "$AUTORIZACION" --parameters "$PARAMETROS"
```

La orden falla si:

- falta la aprobación de esa fase, está vencida o empieza más de siete días después de aprobarse;
- queda un precio sin confirmar o un dato con una forma incorrecta;
- el peor caso con los precios confirmados no cabe en el límite aprobado, o este supera el de la fase;
- el presupuesto supera el límite aprobado al cambio confirmado;
- el retiro excede la duración prevista;
- un parámetro falta, sobra, no cumple la plantilla o contradice lo aprobado (`MonthlyLimitUsd`, `RetireBy` e `InternalTransport`).

No debe aplicarse nada mientras falle, y se repite cada vez que cambie un archivo de parámetros. Los digest que aún no existen se escriben como `sha256:` y 64 ceros, y se reemplazan al subir las imágenes.

Antes de cada fase hay que comprobar además, en la cuenta personal: región, cuotas de Fargate y VPC, zonas que admiten el enlace privado, PostgreSQL 18 disponible y dirección personal para las alarmas.

## Órdenes comunes

Las fases usan estas funciones de Bash, desde la raíz del repositorio. `PARAMETROS` es la carpeta de parámetros de la fase.

```sh
# cambio CONJUNTO CREATE|UPDATE: muestra la revisión y solo la aplica si se confirma.
cambio() {
  local pila="urgency-demo-$1" revision respuesta fin=update permisos=()
  revision="revision-$(date +%Y%m%d%H%M%S)"
  [[ $2 == CREATE ]] && fin=create
  [[ $1 == probe || $1 == services || $1 == restore ]] && permisos=(--capabilities CAPABILITY_IAM)
  aws cloudformation create-change-set --change-set-type "$2" --stack-name "$pila" \
    --change-set-name "$revision" --template-body "file://infra/$1.json" \
    --parameters "file://$PARAMETROS/$1.json" "${permisos[@]}" &&
    aws cloudformation wait change-set-create-complete --stack-name "$pila" --change-set-name "$revision" &&
    aws cloudformation describe-change-set --stack-name "$pila" --change-set-name "$revision" --query Changes &&
    read -r -p "Escribir aplicar para continuar: " respuesta && [[ $respuesta == aplicar ]] &&
    aws cloudformation execute-change-set --stack-name "$pila" --change-set-name "$revision" &&
    aws cloudformation wait "stack-$fin-complete" --stack-name "$pila"
}

# retirar CONJUNTO
retirar() {
  aws cloudformation delete-stack --stack-name "urgency-demo-$1" &&
    aws cloudformation wait stack-delete-complete --stack-name "urgency-demo-$1"
}

# salida CONJUNTO NOMBRE
salida() {
  aws cloudformation describe-stacks --stack-name "urgency-demo-$1" \
    --query "Stacks[0].Outputs[?OutputKey=='$2'].OutputValue" --output text
}

# tarea CONJUNTO SALIDA: ejecuta una tarea de un solo uso y muestra sus códigos de salida.
tarea() {
  local grupo red id
  grupo=$(salida services Cluster)
  red="subnets=[$(salida network SubnetA)],assignPublicIp=DISABLED"
  red="$red,securityGroups=[$(salida network TaskGroup),$(salida network ProvisionGroup)]"
  id=$(aws ecs run-task --cluster "$grupo" --launch-type FARGATE --task-definition "$(salida "$1" "$2")" \
    --network-configuration "awsvpcConfiguration={$red}" --query 'tasks[0].taskArn' --output text) &&
    aws ecs wait tasks-stopped --cluster "$grupo" --tasks "$id" &&
    aws ecs describe-tasks --cluster "$grupo" --tasks "$id" \
      --query 'tasks[0].[stoppedReason, containers[].[name, exitCode]]'
}
```

`foundation` se crea una sola vez, al empezar ENT-00. Se actualiza para ENT-04 y se elimina al final del desmontaje, porque contiene las alarmas y las imágenes.

## ENT-00: prueba de conectividad

Usa la red definitiva con un destino que responde un texto sintético, sin base, secretos ni producto. Así se prueba la misma definición que se publicará.

1. Validar con `--phase ENT-00`, su autorización y sus parámetros. `MonthlyLimitUsd` vale 5.
2. Crear las alarmas y los repositorios, y comprobar en la consola que las alarmas apuntan a la dirección personal:

```sh
cambio foundation CREATE
```

3. Construir y subir solo la imagen web, como indica [Imágenes](#imágenes-inventario-y-escaneo). Anotar su digest en `ProbeImageDigest` y repetir la validación.
4. Crear la red con `PublicAccess=enabled` y después el destino:

```sh
cambio network CREATE
cambio probe CREATE
URL=$(salida network PublicUrl)
curl -sS "$URL/api/v1/probe"
for n in $(seq 120); do curl -s -o /dev/null -w '%{http_code}\n' "$URL/api/v1/probe"; done | sort | uniq -c
```

5. Comprobar y guardar, sin secretos:

| Comprobación | Resultado esperado |
|---|---|
| `GET /` y `GET /api/v1/probe` por HTTPS | 200 con `"probe":"urgency"`, el método y la ruta pedidos |
| `POST /api/v1/probe` | 200 con `"method":"POST"` |
| Campo `host` de la respuesta | Anotarlo: decide el valor de `PublicHost` en ENT-04 |
| 120 solicitudes seguidas a la misma ruta | Aparecen respuestas 429. Si no aparecen, el límite de frecuencia no actúa y no se sigue con ENT-04 |
| `GET /healthz` y `DELETE /api/v1/probe` | 404 de API Gateway |
| Dirección del balanceador y de la tarea desde fuera | Sin dirección pública ni conexión |
| Nombre interno equivocado en `InternalServerName` | La integración falla: el certificado se verifica |

6. A la hora acordada, retirar el destino y la red. `foundation` se conserva. Confirmar que no quedan otros recursos y registrar la duración y el gasto reales.

```sh
retirar probe
retirar network
```

Si no se autoriza o falla, la red queda pendiente y el desarrollo sigue en local. Si ENT-04 no se va a hacer, continuar con el [desmontaje](#desmontaje).

### Cómo fijar `PublicHost`

La web solo atiende el nombre que espera y responde 421 a cualquier otro. Qué nombre recibe depende de API Gateway y solo se sabe con la prueba:

| `host` observado en ENT-00 | Valor de `PublicHost` en ENT-04 |
|---|---|
| El nombre de la dirección pública | Vacío, el valor por defecto. Toma el de la red que se cree |
| El nombre del certificado interno | Ese mismo nombre |
| El nombre del balanceador | `salida network BalancerHost`, leído después de crear la red de ENT-04, porque cambia cada vez que se crea |
| `unexpected` u otro | No publicar hasta entenderlo |

## Imágenes: inventario y escaneo

`infra/plan.json` inventaría las cuatro imágenes propias y la de PostgreSQL, que solo ejecutan las tareas de un solo uso. La validación contrasta la base, el puerto y el arranque con cada `Dockerfile`. Los componentes están fijados en los `gradle.lockfile` de cada servicio y en `web/package-lock.json`.

Las tareas piden X86_64, así que las imágenes para publicar se construyen para `linux/amd64` aunque el equipo tenga otra arquitectura. En ese caso, las imágenes base de esa plataforma deben estar antes en la caché local. Sin la variable `URGENCY_IMAGE_PLATFORM`, el arranque local usa la plataforma del equipo, como siempre.

Los repositorios no permiten reemplazar una etiqueta y escanean cada imagen al subirla. Para publicar:

1. Partir de un commit con la verificación completa en verde, construir y subir. En ENT-00 basta con `web`:

```sh
COMMIT=$(git rev-parse HEAD)
REGISTRO=$(salida foundation WebRepository)
REGISTRO=${REGISTRO%/*}
./gradlew assemble webCheck
URGENCY_IMAGE_PLATFORM=linux/amd64 bash scripts/build-images.sh
aws ecr get-login-password | docker login --username AWS --password-stdin "$REGISTRO"
for servicio in web app assignments beds; do
  docker tag "urgency-$servicio:local" "$REGISTRO/urgency-$servicio:$COMMIT"
  docker push "$REGISTRO/urgency-$servicio:$COMMIT"
done
```

2. Copiar PostgreSQL solo para `linux/amd64`. `BASE` es la referencia con digest que figura en `infra/plan.json`:

```sh
PARTE=$(docker buildx imagetools inspect "$BASE" \
  --format '{{range .Manifest.Manifests}}{{if eq .Platform.Architecture "amd64"}}{{.Digest}}{{end}}{{end}}')
docker buildx imagetools create --prefer-index=false \
  --tag "$REGISTRO/urgency-postgres:$COMMIT" "postgres@$PARTE"
```

3. Leer de cada repositorio el digest y el resultado del escaneo:

```sh
for servicio in web app assignments beds postgres; do
  aws ecr wait image-scan-complete --repository-name "urgency-$servicio" --image-id "imageTag=$COMMIT"
  aws ecr describe-image-scan-findings --repository-name "urgency-$servicio" --image-id "imageTag=$COMMIT" \
    --query '[repositoryName, imageId.imageDigest, imageScanStatus.status, imageScanFindings.findingSeverityCounts]'
done
```

4. Escribir el registro de la revisión, fuera del repositorio. Las cinco imágenes son `web`, `app`, `assignments`, `beds` y `provision`, la de PostgreSQL:

```json
{
  "commit": "COMMIT_DE_40_CARACTERES",
  "images": {
    "web": {
      "digest": "sha256:DIGEST", "platform": "linux/amd64",
      "scan": {"status": "COMPLETE", "critical": 0, "high": 0, "medium": 0}
    }
  },
  "previous": null,
  "first": true
}
```

5. Ejecutar `python3 infra/validate.py --release "$REVISION"`. Exige las cinco imágenes con digest y plataforma, escaneos terminados, ningún hallazgo crítico y una decisión explícita (`highAccepted` o `mediumAccepted` con valor `true`) si hay hallazgos altos o medios. Desde la segunda revisión exige también la anterior completa, con `commit`, `images` y el nombre de la copia de la base en `snapshot`.

Antes de publicar, `python3 infra/validate.py --identity --terms "$LISTA"` busca correos, cuentas, claves, rutas, dominios, razones sociales y los términos privados de la lista en los archivos, en sus versiones anteriores y en los mensajes del historial. La lista se guarda fuera del repositorio. `infrastructureTest` revisa los metadatos que cada imagen añade a su base.

## ENT-04: publicación

1. Validar la fase con su propia autorización. `MonthlyLimitUsd` pasa a valer 40:

```sh
python3 infra/validate.py --phase ENT-04 --approval "$AUTORIZACION" --parameters "$PARAMETROS"
```

2. Actualizar el presupuesto, que ya existe desde ENT-00:

```sh
cambio foundation UPDATE
```

3. Subir las cinco imágenes, anotar sus digest en los parámetros y validar la revisión con `--release`.
4. Crear la red con `PublicAccess=disabled`. Después, fijar `PublicHost` según [lo observado en ENT-00](#cómo-fijar-publichost) y repetir la validación de la fase:

```sh
cambio network CREATE
```

5. Crear los servicios con `DesiredCount=0`, es decir, la base y los secretos sin servicios en marcha. Después, aprovisionar:

```sh
cambio services CREATE
tarea services ProvisionTask
```

La tarea crea los roles y esquemas y se puede repetir. Los dos contenedores deben terminar con código 0.

6. Cambiar `DesiredCount` a 1 y aplicar `cambio services UPDATE`. La orden termina cuando los cuatro servicios están estables.
7. Hacer el ensayo de [restauración](#restauración-de-la-base).
8. Cambiar `PublicAccess` a `enabled`, aplicar `cambio network UPDATE` y verificar la dirección: certificado, página, consultas, escrituras, dos navegadores con sesiones separadas, sesión conservada tras reemplazar la tarea de Urgencia y servicios internos inaccesibles.

La demo completa depende de las tareas funcionales que aún no están integradas. Hoy Camas rechaza toda petición sin la ejecución de prueba y no hay asignaciones que mostrar.

## Reversión

- **Automática.** Si una revisión nueva no queda sana, ECS vuelve a la última que lo estuvo. No actúa en la primera publicación, porque no hay revisión anterior.
- **Manual.** Aplicar `cambio services UPDATE` con los digest y los demás parámetros de `previous`. Los repositorios no borran imágenes, así que siguen disponibles.
- **Corte inmediato.** Aplicar `cambio network UPDATE` con `PublicAccess=disabled`. Cierra la dirección sin tocar los datos.
- **Base.** Volver a una imagen anterior no revierte SQL. Las migraciones deben ser compatibles con la revisión previa, y antes de cada actualización se toma la copia manual descrita abajo.

Ensayo previsto en ENT-04, con datos ficticios: publicar la misma revisión con un digest cuya sonda falle, comprobar que ECS recupera la anterior y que la sesión sigue abierta, y registrar el tiempo.

## Restauración de la base

La base no es accesible desde fuera y no hay consola remota. La comprobación la hace una tarea de un solo uso, con los mismos grupos de red que el aprovisionamiento y las contraseñas de los tres servicios, sin la del administrador. Se usa antes de cada actualización y en el ensayo de ENT-04.

1. Marcar la base actual. Con `SnapshotId` vacío y un `Sentinel` nuevo, `restore` crea solo la tarea. Al ejecutarla escribe en cada esquema un comentario con ese texto y un resumen de su historial de migraciones:

```sh
cambio restore CREATE
tarea restore CheckTask
```

2. Tomar la copia manual y esperar a que termine. Su nombre va en `snapshot` del registro de la revisión:

```sh
COPIA=urgency-demo-manual-$(date +%Y%m%d%H%M)
aws rds create-db-snapshot --db-instance-identifier "$(salida services DatabaseId)" \
  --db-snapshot-identifier "$COPIA" --tags Key=project,Value=urgency-demo
aws rds wait db-snapshot-available --db-snapshot-identifier "$COPIA"
```

3. Poner ese nombre en `SnapshotId`, sin cambiar `Sentinel`, y aplicar. Se crea una instancia privada distinta, sin tocar la actual. La misma tarea pasa a comparar en ella los tres esquemas, sus historiales y la marca:

```sh
cambio restore UPDATE
tarea restore CheckTask
```

Los dos contenedores deben terminar con código 0. Cualquier diferencia termina con error y el registro de la tarea nombra el esquema.

4. Si era un ensayo, ejecutar `retirar restore`. La instancia restaurada también deja una copia final, que se borra en el desmontaje.
5. Solo si hay que recuperar los datos, actualizar `services` con `RestoredDatabaseHost` igual a `salida restore RestoredDatabaseHost`. Para volver atrás, vaciar el parámetro. Mientras se use, `restore` no se retira.

La marca demuestra que la copia contiene los tres esquemas con su historial y que es posterior a la marca. No compara las filas de las tablas.

Las contraseñas de los servicios viajan en la copia. La del administrador también: si el proveedor la rotó después de la copia, hay que restablecerla antes de usar el aprovisionamiento sobre la instancia restaurada. La estimación cubre cuatro horas de instancia restaurada en total; usarla más tiempo necesita su propia aprobación.

## Desmontaje

En la fecha de `RetireBy`, o antes si se alcanza el límite:

1. Cerrar la dirección: `cambio network UPDATE` con `PublicAccess=disabled`.
2. Retirar los conjuntos en este orden, porque el proveedor no borra la red mientras otro la use. `restore` y `probe` solo si existen:

```sh
retirar restore
retirar services
retirar network
```

3. Borrar las copias de la base. Se cobran mientras existan y los datos son ficticios. Quedan las manuales y la copia final de cada instancia. El plazo es de siete días desde el retiro, que es lo que cubre la estimación; lo normal es borrarlas el mismo día. El borrado no se puede deshacer, así que primero se listan:

```sh
aws rds describe-db-snapshots --snapshot-type manual \
  --query "DBSnapshots[?starts_with(DBSnapshotIdentifier, 'urgency-demo-')].[DBSnapshotIdentifier, SnapshotCreateTime]"
aws rds delete-db-snapshot --db-snapshot-identifier NOMBRE_DE_LA_COPIA
```

4. Borrar el certificado interno y la zona DNS si se crearon para la demo.
5. Buscar restos por la etiqueta `project=urgency-demo`, además de puntos de conexión, interfaces de red, secretos en espera de borrado y registros.
6. Revisar el gasto a las 24 y 72 horas del retiro y anotarlo en CLP. Las alarmas siguen activas mientras tanto.
7. Con el gasto final revisado y sin restos, eliminar las alarmas y los repositorios con sus imágenes:

```sh
retirar foundation
```
