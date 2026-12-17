# Publicación en AWS: preparación, costos y retiro

Estado: preparado y sin desplegar. Esta guía y los archivos de `infra/` no crean recursos ni autorizan gasto. Las órdenes que contactan al proveedor son para quien tenga la autorización. Ninguna se ha ejecutado contra una cuenta.

## Qué se publica

Una sola máquina con el mismo Docker Compose del arranque local, detrás de una dirección HTTPS del proveedor (`https://….cloudfront.net`). No hay balanceador, base administrada, dominio propio ni dirección IP fija.

| Tramo | Definición | Protección |
|---|---|---|
| Navegador a CloudFront | Distribución con el dominio y el certificado del proveedor | HTTPS. Cerrada hasta que se pide |
| CloudFront a la máquina | Puerto 8080 | El grupo de seguridad solo admite la lista de direcciones de CloudFront. El tramo va en HTTP, ver [Tramo interno](#tramo-interno) |
| Nginx a los tres servicios y a PostgreSQL | Redes internas de Compose, las mismas del arranque local | Sin puertos hacia fuera |
| Administración | Consola de Session Manager | Sin SSH ni puertos de entrada |

La máquina lee cada cinco minutos el parámetro `/urgency-demo/release`, que escribe la plantilla con el nombre público, los digest de las imágenes y la fecha de retiro. Con eso:

- aplica una versión nueva o vuelve a la anterior sin cambiar de máquina ni de dirección;
- repara lo que no responde;
- se apaga y se elimina al llegar la fecha de retiro.

Todos los días a las 05:00 de Chile la base vuelve a su estado inicial. Las sesiones y los turnos abiertos a esa hora se pierden.

### Diferencias con el arranque local

Están todas en `infra/compose.cloud.yaml`: puerto 8080 en todas las interfaces, reinicio automático, registros rotados, límites para la base, nombre público en lugar de `localhost` y contenedores sin salida a Internet. Las imágenes, las credenciales por archivo, los usuarios y los límites de los servicios no cambian. La mensajería queda apagada.

### Tramo interno

Entre CloudFront y la máquina el tráfico va en HTTP, sin cifrar, por la red del proveedor o entre sus direcciones públicas. Es una limitación aceptada para esta demo, que solo usa datos ficticios. `OriginLeg` elige el modo y no tiene valor por defecto:

| `OriginLeg` | Camino | Cuándo |
|---|---|---|
| `http` | Dirección pública de la máquina, filtrada por el grupo de seguridad | Decisión registrada |
| `private` | Origen privado dentro de la red. Nadie más puede llegar a la máquina | Si se confirma que el plan gratuito lo admite. Se cambia en la autorización, sin editar la plantilla |

## Archivos

| Archivo | Contenido |
|---|---|
| `infra/foundation.json` | Presupuesto con alarmas y repositorios privados de imágenes |
| `infra/demo.json` | Red, máquina, dirección pública, permisos y retiro automático |
| `infra/compose.cloud.yaml` | Lo que cambia respecto de `compose.yaml` |
| `infra/machine.py` | Actualización, vuelta atrás, reparación, reinicio diario y prueba de restauración |
| `infra/Dockerfile` | Imagen que solo lleva esos archivos hasta la máquina |
| `infra/plan.json` | Fases, límites, precios supuestos e inventario de imágenes |
| `infra/validate.py` | Revisión sin red ni credenciales |
| `infra/publish.py` | Órdenes de esta guía que usan varios documentos |

## Validación sin desplegar

```sh
python3 infra/validate.py
```

`./gradlew infrastructureTest` añade definiciones inseguras que deben rechazarse, ejecuta esta guía en orden con un proveedor simulado y ensaya la máquina con contenedores locales: arranque, restauración, actualización, vuelta atrás y reinicio diario.

Esto no demuestra que el proveedor acepte las plantillas, que haya cuota ni que la dirección funcione. Esa evidencia requiere una cuenta y una autorización.

## Costos en CLP

El gasto autorizado es cero. Las cifras son una estimación registrada el 17 de diciembre de 2026 a partir de `infra/plan.json`, con impuesto.

| Fase | Duración máxima | Estimación | Peor caso | Límite de la fase | `MonthlyLimitUsd` |
|---|---|---|---|---|---|
| ENT-00, prueba corta | 6 horas | 387 CLP | 7.760 CLP | 9.000 CLP | 5 USD |
| ENT-04, demo de la evaluación | 240 horas | 13.012 CLP | 21.431 CLP | 36.000 CLP | 20 USD |
| Total | | 13.399 CLP | 29.191 CLP | 45.000 CLP | |

El peor caso suma un día de retiro tardío, el doble de imágenes guardadas, 10 GB de salida y un mes de la lista de acceso fuera del plan gratuito. Cada fila de `infra/plan.json` dice en `control` qué la acota:

- **Horas.** Dos mecanismos independientes eliminan la máquina en la fecha de retiro: una programación del proveedor y la propia máquina.
- **Procesador.** Los créditos `standard` frenan la máquina en vez de cobrar. El modo `unlimited` podría añadir miles de pesos.
- **Visitas.** El plan gratuito de tarifa plana no cobra excedentes, sea cual sea la ruta pedida. `publish.py` se niega a abrir la dirección si el plan no figura activo.
- **Salida.** Los contenedores no pueden iniciar conexiones hacia Internet.

### Por comprobar

No se consultó la documentación del proveedor al escribir esto. Antes de pedir una autorización hay que confirmar, en la página indicada:

| Qué | Dónde |
|---|---|
| Los seis precios de `infra/plan.json` | La página de `source` de cada fila |
| El plan gratuito no cobra excedentes, admite una distribución creada por plantilla y todavía cerrada, y su cuota mensual alcanza | https://aws.amazon.com/cloudfront/pricing/ |
| Si el plan gratuito admite un origen privado | https://aws.amazon.com/cloudfront/pricing/ |
| Si se puede borrar una distribución antes de que termine su plan | https://docs.aws.amazon.com/AmazonCloudFront/latest/DeveloperGuide/ |
| El tráfico de la máquina hacia CloudFront no se cobra | https://aws.amazon.com/ec2/pricing/on-demand/ |
| Los tres identificadores de políticas administradas de `infra/demo.json` y el nombre de la lista de direcciones | https://docs.aws.amazon.com/AmazonCloudFront/latest/DeveloperGuide/ |
| Que la versión de Docker Compose elegida existe | La orden que descarga su suma falla si no existe |
| Cambio de 1.000 CLP por dólar e impuesto del 19 % | Perfil de facturación, el día de la aprobación |

El plan exige exactamente una distribución y una lista de acceso web, por eso la plantilla incluye una lista sin reglas.

### Presupuesto y alarmas

El presupuesto cuenta todo el gasto de la cuenta y empieza de nuevo cada mes. Si una fase toca dos meses en hora UTC, la validación exige que ambos presupuestos quepan en el límite aprobado. Avisa al 50 %, 80 % y 100 % del gasto real y al 100 % del previsto. **Las alarmas llegan con horas de retraso y no cortan nada.**

## Autorizaciones

ENT-00 y ENT-04 se aprueban por separado, cada una con su archivo. Aprobar la prueba no abre la publicación. Todo lo privado vive en una carpeta fuera del repositorio:

```sh
export PRIVADO="$HOME/urgencia-publicacion"
mkdir -p -m 0700 "$PRIVADO"
```

Quien aprueba escribe `ENT-00.json` y, cuando corresponda, `ENT-04.json`, con un precio confirmado por cada fila de `infra/plan.json`:

```json
{
  "phase": "ENT-04", "approvedOn": "2026-12-20", "limitClp": 36000, "budgetUsd": 20, "originLeg": "http",
  "startsAt": "2026-12-21T20:00:00-03:00", "retireAt": "2026-12-31T20:00:00-03:00",
  "clpPerUsd": 1000, "taxPercent": 19,
  "usd": {"machine": 0.0376, "public-address": 0.005, "disk-gb": 0.08, "image-gb": 0.1, "outbound-gb": 0.09, "firewall-month": 5}
}
```

La fecha de retiro no tiene valor por defecto y la aprobación fija el máximo de horas. Un retiro después de las 21:00 del 31 de diciembre ya cuenta como enero en UTC.

`publish.py change` revisa la plantilla, la autorización, los parámetros y las imágenes antes de mostrar los cambios, y se detiene si:

- falta la aprobación de esa fase, está vencida o empieza más de siete días después de aprobarse;
- un precio queda fuera de la mitad o el doble del previsto, o el cambio fuera de 700 a 1.400 CLP;
- el peor caso con los precios confirmados no cabe en el límite aprobado;
- el retiro excede la duración de la fase;
- un parámetro falta, sobra, no cumple la plantilla o contradice lo aprobado;
- los digest que se aplican no son los del registro de imágenes.

Antes de publicar se busca identidad en los archivos, en todas las referencias del repositorio y en su historial. `terminos.txt` lleva un término privado por línea:

```sh
python3 infra/validate.py --identity --terms "$PRIVADO/terminos.txt"
```

## ENT-00: prueba corta

Usa la definición y las imágenes definitivas durante seis horas como máximo. Sirve para comprobar la dirección, los métodos, la memoria, la restauración y el retiro automático.

1. Copiar lo aprobado a los parámetros y crear las alarmas y los repositorios. Después, confirmar la suscripción que llega al correo:

```sh
python3 infra/publish.py phase ENT-00 "$PRIVADO"
read -r -p "Correo personal para las alarmas: " CORREO
python3 infra/publish.py set "$PRIVADO" foundation AlertAddress="$CORREO"
python3 infra/publish.py change ENT-00 "$PRIVADO" foundation
```

2. Obtener los datos del proveedor y de Docker Compose. No se vuelven a consultar mientras la máquina exista, porque otra imagen del sistema la reemplaza:

```sh
export AWS_DEFAULT_REGION=us-east-1
COMPOSE=v2.40.3
COMPOSE_URL="https://github.com/docker/compose/releases/download/$COMPOSE/docker-compose-linux-x86_64.sha256"
python3 infra/publish.py set "$PRIVADO" demo \
  ComposeVersion="$COMPOSE" \
  ComposeSha256="$(curl -fsSL "$COMPOSE_URL" | cut -d ' ' -f 1)" \
  MachineImage="$(aws ssm get-parameter --query Parameter.Value --output text \
    --name /aws/service/ami-amazon-linux-latest/al2023-ami-kernel-default-x86_64)" \
  OriginPrefixList="$(aws ec2 describe-managed-prefix-lists --query 'PrefixLists[0].PrefixListId' --output text \
    --filters Name=prefix-list-name,Values=com.amazonaws.global.cloudfront.origin-facing)" \
  AvailabilityZone="$(aws ec2 describe-instance-type-offerings --query 'InstanceTypeOfferings[0].Location' --output text \
    --location-type availability-zone --filters Name=instance-type,Values=t3a.medium)"
```

3. Construir y subir las imágenes, como explica [Imágenes](#imágenes-inventario-y-escaneo):

```sh
python3 infra/publish.py push "$PRIVADO"
```

4. Crear la máquina con la dirección todavía cerrada y contratar el plan gratuito. Debe terminar en `Plan FREE: ACTIVE`; si no, repetir la última orden más tarde:

```sh
python3 infra/publish.py set "$PRIVADO" demo Power=on PublicAccess=disabled
python3 infra/publish.py change ENT-00 "$PRIVADO" demo
python3 infra/publish.py plan
```

5. Esperar a que la máquina termine de arrancar, unos diez minutos, y hacer el ensayo de [restauración](#restauración-de-la-base). Requiere el complemento de Session Manager para la consola:

```sh
MAQUINA=$(python3 infra/publish.py output demo MachineId)
aws ssm start-session --target "$MAQUINA" --document-name AWS-StartInteractiveCommand \
  --parameters 'command=["sudo /usr/local/sbin/urgency-sync verify"]'
```

6. Abrir la dirección y comprobarla:

```sh
python3 infra/publish.py set "$PRIVADO" demo PublicAccess=enabled
python3 infra/publish.py change ENT-00 "$PRIVADO" demo
URL=$(python3 infra/publish.py output demo PublicUrl)
curl -sS -o /dev/null -w '%{http_code}\n' "$URL/"
curl -sS -w '\n%{http_code}\n' "$URL/api/v1/health"
curl -sS -o /dev/null -w '%{http_code}\n' -X POST "$URL/api/v1/sessions"
curl -sS -o /dev/null -w '%{http_code}\n' "$URL/actuator/health"
DIRECTA=$(python3 infra/publish.py output demo MachineAddress)
curl -sS --max-time 5 "http://$DIRECTA:8080/" || echo "Sin acceso directo"
```

| Comprobación | Resultado esperado |
|---|---|
| Página y salud de Urgencia | 200 |
| `POST` sin sesión ni token | Un rechazo en JSON de Urgencia, no una página de error de CloudFront |
| Ruta interna | 404 |
| Máquina sin pasar por CloudFront | Sin conexión |
| Memoria de los contenedores con `docker stats` en la consola | Anotarla. Si cabe con margen en 2 GB, la siguiente fase puede usar una máquina menor |

7. A la hora de retiro, comprobar que la máquina desapareció sin que nadie la borrara. La lista debe salir vacía:

```sh
aws ec2 describe-instances --query 'Reservations[].Instances[].InstanceId' \
  --filters Name=tag:project,Values=urgency-demo Name=instance-state-name,Values=pending,running,stopping,stopped
```

8. Cerrar la dirección el mismo día. Sin máquina, su antigua dirección IP puede pasar a otro cliente del proveedor:

```sh
python3 infra/publish.py set "$PRIVADO" demo Power=off PublicAccess=disabled
python3 infra/publish.py change ENT-00 "$PRIVADO" demo
```

La distribución y su plan se conservan para ENT-04, que así usa la misma dirección. Si ENT-04 no se va a hacer, continuar con el [desmontaje](#desmontaje).

## Imágenes: inventario y escaneo

`infra/plan.json` inventaría las cuatro imágenes propias y `urgency-deploy`, que solo lleva cuatro archivos de este repositorio. PostgreSQL se descarga de su origen público con el digest fijado en `compose.yaml`. Los componentes están fijados en los `gradle.lockfile` de cada servicio y en `web/package-lock.json`.

`publish.py push` hace lo siguiente:

1. Exige un árbol sin cambios. Cada imagen lleva como etiqueta el commit completo.
2. Compila y construye para `linux/amd64` y comprueba la arquitectura real de las cinco imágenes. Si una no corresponde, no sube ninguna. Las etiquetas `:local` quedan en esa plataforma: en un equipo con otra arquitectura, `./dev up` las reconstruye.
3. Sube las que falten. Las etiquetas no se pueden reemplazar: si el commit ya se subió, se conserva su imagen y otro contenido necesita otro commit.
4. Espera el escaneo de las cuatro imágenes propias y escribe `release.json` con los digest, los hallazgos y las imágenes anteriores. Los mismos digest quedan en los parámetros.

Los hallazgos críticos impiden publicar. Los altos y medios necesitan una decisión explícita: añadir a mano `"highAccepted": true` o `"mediumAccepted": true` en el `scan` de esa imagen. PostgreSQL no pasa por ese escaneo.

## ENT-04: publicación

1. Con su propia autorización, actualizar el presupuesto y volver a encender la máquina con la dirección cerrada:

```sh
python3 infra/publish.py phase ENT-04 "$PRIVADO"
python3 infra/publish.py change ENT-04 "$PRIVADO" foundation
python3 infra/publish.py push "$PRIVADO"
python3 infra/publish.py set "$PRIVADO" demo Power=on PublicAccess=disabled
python3 infra/publish.py change ENT-04 "$PRIVADO" demo
python3 infra/publish.py plan
```

2. Repetir el ensayo de restauración del paso 5 de ENT-00 y abrir la dirección:

```sh
python3 infra/publish.py set "$PRIVADO" demo PublicAccess=enabled
python3 infra/publish.py change ENT-04 "$PRIVADO" demo
curl -sS -o /dev/null -w '%{http_code}\n' "$URL/"
```

3. Verificar con dos navegadores que las sesiones están separadas, que una sesión sigue abierta después de reiniciar Urgencia y que los servicios internos no responden desde fuera.

La demo completa depende de las tareas funcionales que aún no están integradas.

## Actualización

Con un commit nuevo y verificado, subir sus imágenes y aplicar el cambio. La máquina guarda una copia de la base, aplica la versión y responde de nuevo en unos minutos:

```sh
python3 infra/publish.py push "$PRIVADO"
python3 infra/publish.py change ENT-04 "$PRIVADO" demo
```

## Reversión

Vuelve a las imágenes anteriores y a los datos que había justo antes de actualizar. Lo escrito después se pierde:

```sh
python3 infra/publish.py back "$PRIVADO"
python3 infra/publish.py change ENT-04 "$PRIVADO" demo
```

No hay vuelta automática. Si una versión no queda sana, la máquina la reintenta cada cinco minutos hasta que alguien aplica otra.

Para cortar de inmediato, poner `PublicAccess=disabled` con `publish.py set` y aplicar el cambio. Cierra la dirección sin tocar los datos.

## Restauración de la base

`urgency-sync verify` copia el volumen de la base, lo levanta en un contenedor separado y sin red, y compara el contenido de todas las tablas de los tres esquemas. Detiene la demo mientras copia, así que se hace con la dirección cerrada. Debe terminar en `Restored copy correct`.

Solo hay una copia, la anterior a la última actualización, y vive en el mismo disco. Si se pierde la máquina se pierden los datos, que son ficticios y vuelven a su estado inicial cada día.

## Desmontaje

En la fecha de retiro la máquina desaparece sola. El mismo día, una persona hace lo siguiente:

1. Cerrar la dirección, comprobar que no queda ninguna máquina y cancelar el plan:

```sh
python3 infra/publish.py set "$PRIVADO" demo Power=off PublicAccess=disabled
python3 infra/publish.py change ENT-04 "$PRIVADO" demo
aws ec2 describe-instances --query 'Reservations[].Instances[].InstanceId' \
  --filters Name=tag:project,Values=urgency-demo Name=instance-state-name,Values=pending,running,stopping,stopped
python3 infra/publish.py leave
```

2. Borrar el conjunto. El plan termina con el mes de facturación y es posible que la distribución no se pueda borrar antes. En ese caso, repetir la orden el primer día del mes siguiente, porque desde entonces la lista de acceso se cobra:

```sh
python3 infra/publish.py remove demo
```

3. Revisar el gasto a las 24 y 72 horas y anotarlo en CLP. Las alarmas siguen activas mientras tanto.
4. Con el gasto final revisado, eliminar las alarmas y los repositorios con sus imágenes:

```sh
python3 infra/publish.py remove foundation
```
