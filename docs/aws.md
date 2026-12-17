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

Están todas en `infra/compose.cloud.yaml`: puerto 8080 en todas las interfaces, reinicio automático, registros rotados, límites para la base, nombre público en lugar de `localhost`, sonda `/healthz` cerrada desde fuera, dirección del visitante tomada de la que añade CloudFront y contenedores sin salida a Internet. Las imágenes, las credenciales por archivo, los usuarios y los límites de los servicios no cambian. La mensajería queda apagada.

### Tramo interno

Entre CloudFront y la máquina el tráfico va en HTTP, sin cifrar, por la red del proveedor o entre sus direcciones públicas. Es una limitación aceptada para esta demo, que solo usa datos ficticios. `OriginLeg` elige el modo y no tiene valor por defecto:

| `OriginLeg` | Camino | Cuándo |
|---|---|---|
| `http` | Dirección pública de la máquina, filtrada por el grupo de seguridad | El único modo que admite el plan gratuito. Decisión registrada |
| `private` | Origen privado dentro de la red. Nadie más puede llegar a la máquina | No disponible: exige el plan Business, de pago. La validación lo rechaza mientras el plan sea el gratuito |

## Archivos

| Archivo | Contenido |
|---|---|
| `infra/foundation.json` | Presupuesto con alarmas y repositorios privados de imágenes |
| `infra/demo.json` | Red, máquina, dirección pública, permisos y retiro automático |
| `infra/compose.cloud.yaml` | Lo que cambia respecto de `compose.yaml` |
| `infra/machine.py` | Actualización, vuelta atrás, reparación, reinicio diario y prueba de restauración |
| `infra/Dockerfile` | Imagen que solo lleva esos archivos hasta la máquina |
| `infra/plan.json` | Fases, límites, precios con su fuente e inventario de imágenes |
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
| Total sin el plan gratuito, por comprobar | | | 47.255 CLP | 45.000 CLP | No se abre |

El peor caso suma un día de retiro tardío, el doble de imágenes guardadas, 10 GB de salida y un mes de la lista de acceso fuera del plan gratuito. Cada fila de `infra/plan.json` dice en `control` qué la acota:

- **Horas.** Dos mecanismos independientes eliminan la máquina en la fecha de retiro: una programación del proveedor y la propia máquina.
- **Procesador.** Los créditos `standard` frenan la máquina en vez de cobrar. El modo `unlimited` podría añadir miles de pesos.
- **Visitas.** El plan gratuito de tarifa plana cubre 1 millón de solicitudes y 100 GB al mes. Lo que pase de ahí no se cobra, sea cual sea la ruta pedida, pero el proveedor puede empeorar la entrega si el exceso se mantiene. `publish.py` se niega a abrir la dirección si el plan no figura activo.
- **Salida.** Los contenedores no pueden iniciar conexiones hacia Internet.

### Cuenta sin plan gratuito

El plan gratuito de CloudFront no está disponible para una cuenta que usa el nivel gratuito de AWS (AWS Free Tier). En ese caso cada visita se cobra y nada limita cuántas llegan. La última fila de la tabla supone el mismo tráfico que cubre el plan, con precios **por comprobar**, y **no cabe en el límite**. Por eso no hay modo de pago por uso: sin el plan, la dirección no se abre. La salida es pasar la cuenta a un plan de pago de AWS antes de ENT-00, y esa decisión es de quien tiene la cuenta.

### Datos confirmados

Consultados el 17 de diciembre de 2026 en la documentación pública del proveedor. Cada autorización vuelve a confirmar los precios.

| Qué | Valor | Fuente |
|---|---|---|
| Máquina `t3a.medium`, Linux, us-east-1 | 0,0376 USD por hora | https://aws.amazon.com/ec2/pricing/on-demand/ |
| Disco `gp3` | 0,08 USD por GB al mes | https://aws.amazon.com/ebs/pricing/ |
| Dirección IPv4 pública en uso | 0,005 USD por hora | https://aws.amazon.com/vpc/pricing/ |
| Imágenes guardadas | 0,10 USD por GB al mes | https://aws.amazon.com/ecr/pricing/ |
| Salida a Internet | 0,09 USD por GB. Fuente indirecta: es la página de otro servicio | https://aws.amazon.com/vpc/pricing/ |
| Lista de acceso web fuera del plan | 5 USD al mes, por horas, **hasta el 31 de enero de 2027**. Desde febrero cambia la forma de cobro | https://aws.amazon.com/waf/pricing/ |
| Tráfico de la máquina hacia CloudFront | No se cobra | https://aws.amazon.com/cloudfront/pricing/ |
| Cuota del plan gratuito | 1 millón de solicitudes y 100 GB al mes | https://docs.aws.amazon.com/AmazonCloudFront/latest/DeveloperGuide/flat-rate-pricing-plan.html |
| Lista de acceso web | Incluida en el plan, que exige exactamente una distribución y una lista | https://docs.aws.amazon.com/AmazonCloudFront/latest/DeveloperGuide/flat-rate-pricing-plan.html |
| Origen HTTP en el plan gratuito | Ninguna restricción documentada. El origen privado exige el plan Business | https://docs.aws.amazon.com/AmazonCloudFront/latest/DeveloperGuide/flat-rate-pricing-plan.html |
| Política de caché `4135ea2d-6df8-44a3-9df3-4b5a84be39ad` | `CachingDisabled` | https://docs.aws.amazon.com/AmazonCloudFront/latest/DeveloperGuide/using-managed-cache-policies.html |
| Política de caché `658327ea-f89d-4fab-a63d-7e88639e58f6` | `CachingOptimized` | https://docs.aws.amazon.com/AmazonCloudFront/latest/DeveloperGuide/using-managed-cache-policies.html |
| Política de origen `216adef6-5c7f-47e4-b989-5492eafa07d3` | `AllViewer` | https://docs.aws.amazon.com/AmazonCloudFront/latest/DeveloperGuide/using-managed-origin-request-policies.html |
| Nombre de la lista de direcciones de CloudFront | `com.amazonaws.global.cloudfront.origin-facing` | https://docs.aws.amazon.com/vpc/latest/userguide/working-with-aws-managed-prefix-lists.html |
| Esa lista como origen de una regla del grupo de seguridad | Admitida. Ocupa 55 de las 60 reglas del grupo | https://docs.aws.amazon.com/vpc/latest/userguide/working-with-aws-managed-prefix-lists.html |
| Docker Compose v2.40.3 | Publicada, con su suma | https://github.com/docker/compose/releases/tag/v2.40.3 |

### Por comprobar

1. Precio de un parámetro estándar de Parameter Store. La estimación supone que no se cobra.
2. Cambio de 1.000 CLP por dólar. Se usa el del día de la aprobación.
3. Impuesto del 19 %. Figura en el perfil de facturación.
4. Que el plan gratuito admita una distribución creada por plantilla.
5. Que la admita mientras la dirección está cerrada.
6. Cuándo termina un plan cancelado y desde cuándo se puede borrar la distribución. Los documentos del proveedor se contradicen, así que ENT-00 lo prueba.
7. Política administrada de encabezados de respuesta. No se usa ninguna: los encabezados los pone Nginx.
8. Que la lista de acceso web de CloudFront solo se pueda crear en us-east-1. Toda la definición usa esa región.

Los puntos 4, 5 y 6 se resuelven en ENT-00, con la dirección cerrada. Los precios de la última fila de la tabla de costos tampoco están comprobados.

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

1. Comprobar que la cuenta puede pedir el plan gratuito, antes de crear nada. Si la orden falla, no continuar: ver [Cuenta sin plan gratuito](#cuenta-sin-plan-gratuito). Cada cuenta admite además tres planes gratuitos como máximo:

```sh
python3 infra/publish.py eligible
```

2. Copiar lo aprobado a los parámetros y crear las alarmas y los repositorios. Después, confirmar la suscripción que llega al correo:

```sh
python3 infra/publish.py phase ENT-00 "$PRIVADO"
read -r -p "Correo personal para las alarmas: " CORREO
python3 infra/publish.py set "$PRIVADO" foundation AlertAddress="$CORREO"
python3 infra/publish.py change ENT-00 "$PRIVADO" foundation
```

3. Obtener los datos del proveedor y de Docker Compose. No se vuelven a consultar mientras la máquina exista, porque otra imagen del sistema la reemplaza:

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

4. Construir y subir las imágenes, como explica [Imágenes](#imágenes-inventario-y-escaneo):

```sh
python3 infra/publish.py push "$PRIVADO"
```

5. Crear la máquina con la dirección todavía cerrada y contratar el plan gratuito. Debe terminar en `Plan FREE: ACTIVE`. Si queda pendiente, repetir la última orden más tarde; si se rechaza, la prueba termina aquí y se continúa con el [desmontaje](#desmontaje):

```sh
python3 infra/publish.py set "$PRIVADO" demo Power=on PublicAccess=disabled
python3 infra/publish.py change ENT-00 "$PRIVADO" demo
python3 infra/publish.py plan
```

6. Esperar a que la máquina termine de arrancar, unos diez minutos, y hacer el ensayo de [restauración](#restauración-de-la-base). Requiere el complemento de Session Manager para la consola:

```sh
MAQUINA=$(python3 infra/publish.py output demo MachineId)
aws ssm start-session --target "$MAQUINA" --document-name AWS-StartInteractiveCommand \
  --parameters 'command=["sudo /usr/local/sbin/urgency-sync verify"]'
```

7. Abrir la dirección y comprobarla:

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
| Treinta `POST` seguidos a `/api/v1/sessions` y, enseguida, uno desde otra red, como un teléfono sin wifi | La primera red acaba en 429 y la otra no |
| Máquina sin pasar por CloudFront | Sin conexión |
| Memoria de los contenedores con `docker stats` en la consola | Anotarla. Si cabe con margen en 2 GB, la siguiente fase puede usar una máquina menor |

8. A la hora de retiro, comprobar que la máquina desapareció sin que nadie la borrara. La lista debe salir vacía:

```sh
aws ec2 describe-instances --query 'Reservations[].Instances[].InstanceId' \
  --filters Name=tag:project,Values=urgency-demo Name=instance-state-name,Values=pending,running,stopping,stopped
```

9. Cerrar la dirección el mismo día. Sin máquina, su antigua dirección IP puede pasar a otro cliente del proveedor:

```sh
python3 infra/publish.py set "$PRIVADO" demo Power=off PublicAccess=disabled
python3 infra/publish.py change ENT-00 "$PRIVADO" demo
```

10. Con la dirección cerrada, cancelar el plan y volver a contratarlo. La primera orden muestra si terminó de inmediato o en qué fecha termina: anotarlo, porque decide cómo será el desmontaje. La segunda debe terminar en `Plan FREE: ACTIVE`. Sin eso, ENT-04 no se puede abrir:

```sh
python3 infra/publish.py leave
python3 infra/publish.py plan
```

El borrado de la distribución no se prueba aquí: un borrado rechazado a medias dejaría el conjunto inservible para ENT-04. Se comprueba en el desmontaje.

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

2. Repetir el ensayo de restauración del paso 6 de ENT-00 y abrir la dirección:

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

2. Borrar el conjunto. `leave` muestra si el plan ya terminó o en qué fecha termina. Si el proveedor rechaza el borrado, repetirlo el día en que termine: desde entonces la lista de acceso se cobra:

```sh
python3 infra/publish.py remove demo
```

3. Revisar el gasto a las 24 y 72 horas y anotarlo en CLP. Las alarmas siguen activas mientras tanto.
4. Con el gasto final revisado, eliminar las alarmas y los repositorios con sus imágenes:

```sh
python3 infra/publish.py remove foundation
```
