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
- se apaga y se elimina un cuarto de hora antes de la fecha de retiro.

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
| `infra/publish.py` | Órdenes de esta guía que usan varios documentos o comprueban lo publicado |
| `infra/session.sh` | Comienzo de cada bloque: carpeta privada, región y cuenta autorizada |

## Validación sin desplegar

```sh
python3 infra/validate.py
```

`./gradlew infrastructureTest` añade definiciones inseguras que deben rechazarse, ejecuta esta guía en orden con un proveedor simulado, un proceso por sección, y ensaya la máquina con contenedores locales: arranque, restauración, actualización, vuelta atrás, reinicio diario y retiro.

Esto no demuestra que el proveedor acepte las plantillas, que haya cuota ni que la dirección funcione. Esa evidencia requiere una cuenta y una autorización.

## Requisitos

- AWS CLI v2 con el complemento de Session Manager, Docker con `buildx`, Git, `curl` y Python 3.10 o posterior, además de lo que pide el arranque local para compilar.
- Un perfil de la AWS CLI con acceso a la cuenta autorizada. Su nombre no se escribe en el repositorio: se elige en la terminal con `export AWS_PROFILE=<perfil-autorizado>` antes de empezar.
- La carpeta privada de [Autorizaciones](#autorizaciones), con el número de la cuenta autorizada.

Cada bloque empieza con `. infra/session.sh`. Fija la región `us-east-1`, se detiene si falta `AWS_PROFILE` y comprueba que las credenciales son de la cuenta autorizada. Cada orden de `publish.py` lo vuelve a comprobar antes de llamar al proveedor, así que un bloque no depende de variables de otro y se puede repetir en otra terminal.

## La cuenta

### Exclusiva o compartida

La demo debe vivir en una cuenta exclusiva, sin otra carga. `BudgetScope` decide qué cuenta el presupuesto y no tiene valor por defecto:

| `BudgetScope` | Cuenta | Qué mide el presupuesto |
|---|---|---|
| `account` | Exclusiva de la demo | Todo el gasto de la cuenta, sin filtro. Si después se le agrega otra carga, el presupuesto deja de servir para la demo |
| `project` | Compartida con otras cargas | Solo lo que lleva la etiqueta `project=urgency-demo`, desde que es una etiqueta de asignación de costos activa |

El presupuesto de la demo se llama `urgency-demo-monthly`. Crearlo, cambiarlo o borrarlo no toca ni reemplaza otros presupuestos de la cuenta.

En una cuenta compartida:

- La etiqueta `project` aparece en Billing, Cost allocation tags, hasta 24 horas después de que exista el primer recurso que la lleva: los repositorios de `foundation`. Por eso `foundation` se crea al menos un día antes de la ventana de ENT-00.
- Se activa en esa misma página o con el paso 3 de ENT-00. La activación tarda hasta 24 horas en reflejarse y el presupuesto cuenta el gasto desde entonces, no antes.
- `publish.py change` no enciende la máquina mientras la etiqueta no esté activa.
- Lo que no lleva la etiqueta no entra en el presupuesto: GuardDuty, que cobra a la cuenta, y lo que el proveedor no atribuya a la máquina. La tabla de costos lo incluye, pero las alarmas no lo ven.
- Si nadie más usa la etiqueta como etiqueta de costos, se desactiva después del desmontaje.

### Servicios de la cuenta que cobran por recurso

Algunos servicios cobran por cada máquina, disco o imagen nuevos si están activos en la cuenta. `publish.py services` los revisa con llamadas de solo lectura antes de cada encendido. La cuenta propuesta se revisó el 17 de diciembre de 2026:

| Servicio | Estado revisado | Qué detiene la guía |
|---|---|---|
| GuardDuty | Activo, con eventos, consultas de nombres y registros de flujo, en la estimación | La vigilancia de procesos (`RUNTIME_MONITORING`) o de discos (`EBS_MALWARE_PROTECTION`), apagadas en la revisión |
| Inspector | Verificado apagado para EC2 y ECR | Cualquiera de los dos activo |
| Config | Verificado sin grabadores | Un grabador activo |
| Security Hub | Verificado sin suscripción | Una suscripción |
| Backup | Verificado sin planes | Cualquier plan |

Si `services` se detiene: excluir la demo de ese servicio, o añadir su precio a `infra/plan.json` y volver a aprobar la fase. En una cuenta exclusiva GuardDuty estaría apagado salvo que alguien lo active, y la estimación lo incluye igual.

### Cuenta en el plan gratuito de AWS

AWS no permite contratar planes de tarifa plana de CloudFront a una cuenta que está en su plan gratuito (Free Tier). `publish.py eligible` lo comprueba y solo continúa con una cuenta en el plan de pago. Sin el plan gratuito de CloudFront cada visita se cobraría y nada limitaría cuántas llegan, así que la dirección no se abre: no hay modo de pago por uso.

Si una cuenta nueva quedara en el plan gratuito de AWS, la salida es pasarla al plan de pago antes de ENT-00 y repetir `eligible`. Esa decisión, con lo que implique para los créditos del plan gratuito, es de quien administra la cuenta.

Cada cuenta admite además tres planes gratuitos de CloudFront como máximo, y el límite no se puede ampliar. Antes de ENT-00, comprobar que queda uno libre.

## Costos en CLP

El gasto autorizado es cero. Las cifras son una estimación registrada el 17 de diciembre de 2026 a partir de `infra/plan.json`, con impuesto, para una cuenta en el plan de pago: no descuentan el nivel gratuito ni créditos.

| Fase | Duración máxima | Estimación | Peor caso | Límite de la fase | `MonthlyLimitUsd` |
|---|---|---|---|---|---|
| ENT-00, prueba corta | 6 horas | 404 CLP | 7.926 CLP | 9.000 CLP | 5 USD |
| ENT-04, demo de la evaluación | 240 horas | 13.179 CLP | 23.097 CLP | 36.000 CLP | 20 USD |
| Total | | 13.583 CLP | 31.023 CLP | 45.000 CLP | |
| Total sin el plan gratuito, por comprobar | | | 49.087 CLP | 45.000 CLP | No se abre |

Las cantidades de cada fila de `infra/plan.json`, como horas, gigabytes o eventos, son supuestos de uso. El peor caso suma un día de retiro tardío, el doble de imágenes guardadas, 10 GB de salida, diez veces los registros y eventos que analiza GuardDuty y un mes de la lista de acceso fuera del plan gratuito. Cada fila dice en `control` qué la acota:

- **Horas.** La máquina se elimina por dos caminos: ella misma, un cuarto de hora antes de la fecha de retiro, y una programación del proveedor, a esa hora. Se ejecutan por separado, pero leen la misma fecha aprobada. Si la máquina no logra leer su versión durante la primera hora, se retira sola.
- **Ventanas.** Cada fase se enciende en una sola ventana. Encender antes de la ventana cuenta las horas y el costo desde ese momento, y otra ventana de la misma fase es una nueva decisión. `publish.py` guarda la ventana usada en `windows.json`, en la carpeta privada.
- **Procesador.** Los créditos `standard` frenan la máquina en vez de cobrar. El modo `unlimited` podría añadir miles de pesos.
- **Visitas.** El plan gratuito de tarifa plana cubre 1 millón de solicitudes y 100 GB al mes. Lo que pase de ahí no se cobra, sea cual sea la ruta pedida, pero el proveedor puede empeorar la entrega si el exceso se mantiene. `publish.py` se niega a abrir la dirección si el plan no figura activo.
- **Salida.** Los contenedores no pueden iniciar conexiones hacia Internet.

La última fila supone el mismo tráfico que cubre el plan, cobrado con los precios de Sudamérica, de donde vendrían las visitas. Esos precios están **por comprobar** y la fila **no cabe en el límite**: ver [Cuenta en el plan gratuito de AWS](#cuenta-en-el-plan-gratuito-de-aws).

### Datos confirmados

Consultados el 17 de diciembre de 2026 en la documentación pública del proveedor. Cada autorización vuelve a confirmar los precios.

| Qué | Valor | Fuente |
|---|---|---|
| Máquina `t3a.medium`, Linux, us-east-1 | 0,0376 USD por hora | https://aws.amazon.com/ec2/pricing/on-demand/ |
| Disco `gp3` | 0,08 USD por GB al mes | https://aws.amazon.com/ebs/pricing/ |
| Dirección IPv4 pública en uso | 0,005 USD por hora | https://aws.amazon.com/vpc/pricing/ |
| Imágenes guardadas | 0,10 USD por GB al mes | https://aws.amazon.com/ecr/pricing/ |
| Salida a Internet | 0,09 USD por GB. Fuente indirecta: es la página de otro servicio | https://aws.amazon.com/vpc/pricing/ |
| Lista de acceso web fuera del plan | 5 USD al mes, por horas, **hasta el 31 de enero de 2027**. Desde febrero cambia la forma de cobro y la validación rechaza un retiro posterior | https://aws.amazon.com/waf/pricing/ |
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

### Supuestos

GuardDuty estaba activo en la cuenta revisada. Su precio no se consultó para esta estimación: es un supuesto, con la fuente donde confirmarlo.

| Partida | Precio usado | Fuente | Estado |
|---|---|---|---|
| `threat-logs-gb`, registros de flujo y consultas de nombres analizados | 1 USD por GB | https://aws.amazon.com/guardduty/pricing/ | Supuesto, por comprobar |
| `threat-events-million`, eventos de llamadas al proveedor analizados | 4 USD por millón | https://aws.amazon.com/guardduty/pricing/ | Supuesto, por comprobar |

Una máquina que solo habla con CloudFront y con el proveedor genera pocos registros. En ENT-04 la estimación supone 0,1 GB y 10.000 eventos, sobre todo las lecturas de su versión cada cinco minutos: 167 CLP. El peor caso supone diez veces eso: 1.666 CLP. ENT-00 es la décima parte. Con el precio confirmado, la autorización corrige la cifra.

### Por comprobar

1. Precio de un parámetro estándar de Parameter Store. La estimación supone que no se cobra.
2. Cambio de 1.000 CLP por dólar. Se usa el del día de la aprobación.
3. Impuesto del 19 %. Figura en el perfil de facturación.
4. Que el plan gratuito admita una distribución creada por plantilla.
5. Que la admita mientras la dirección está cerrada.
6. Cuándo termina un plan cancelado y desde cuándo se puede borrar la distribución. Los documentos del proveedor se contradicen, así que ENT-00 lo prueba.
7. Política administrada de encabezados de respuesta. No se usa ninguna: los encabezados los pone Nginx.
8. Que la lista de acceso web de CloudFront solo se pueda crear en us-east-1. Toda la definición usa esa región.
9. Los precios de GuardDuty y los de la última fila de la tabla de costos.
10. La forma de las respuestas que lee `publish.py`: el estado del plan, las funciones de GuardDuty, el estado de Inspector, el error de Security Hub sin suscripción y el evento del retiro en CloudTrail. Si una no coincide, la orden se detiene sin cambiar nada.
11. Que la salida de `aws ssm start-session` se pueda leer sin terminal. `check limit` y `check release` la leen.
12. Que la programación deje su llamada en CloudTrail aunque la máquina ya se haya retirado. `retired` lo muestra.
13. Que el presupuesto acepte el filtro por etiqueta `CostFilters`, y qué partidas atribuye el proveedor a la etiqueta en una cuenta compartida.

Los puntos 4 a 6 y 10 a 12 se resuelven en ENT-00. El 13, con la primera factura de una cuenta compartida.

### Presupuesto y alarmas

El presupuesto empieza de nuevo cada mes y mide lo que fija `BudgetScope`, ver [La cuenta](#la-cuenta). Si una fase toca dos meses en hora UTC, la validación exige que ambos presupuestos quepan en el límite aprobado. Avisa al 50 %, 80 % y 100 % del gasto real y al 100 % del previsto. **Las alarmas llegan con horas de retraso y no cortan nada.**

## Autorizaciones

ENT-00 y ENT-04 se aprueban por separado, cada una con su archivo. Aprobar la prueba no abre la publicación. Todo lo privado vive en una carpeta fuera del repositorio que solo su dueño puede abrir, y `publish.py` rechaza otra. Por defecto es `$HOME/urgencia-publicacion`; otra se indica con `export PRIVADO=<ruta>` antes de los bloques.

Quien administra la cuenta da su número, que se guarda solo en esa carpeta. Cada orden lo compara con la cuenta de las credenciales y nunca lo muestra:

```sh
export PRIVADO="${PRIVADO:-$HOME/urgencia-publicacion}"
mkdir -p -m 0700 "$PRIVADO"
read -r -p "Número de la cuenta autorizada: " CUENTA
printf '%s\n' "$CUENTA" > "$PRIVADO/cuenta.txt"
. infra/session.sh
```

Quien aprueba escribe `ENT-00.json` y, cuando corresponda, `ENT-04.json`, con un precio confirmado por cada fila de `infra/plan.json`:

```json
{
  "phase": "ENT-04", "approvedOn": "2026-12-20", "limitClp": 36000, "budgetUsd": 20, "originLeg": "http",
  "startsAt": "2026-12-21T20:00:00-03:00", "retireAt": "2026-12-31T20:00:00-03:00",
  "clpPerUsd": 1000, "taxPercent": 19,
  "usd": {"machine": 0.0376, "public-address": 0.005, "disk-gb": 0.08, "image-gb": 0.1, "outbound-gb": 0.09, "firewall-month": 5,
          "threat-logs-gb": 1, "threat-events-million": 4}
}
```

La fecha de retiro no tiene valor por defecto y la aprobación fija el máximo de horas. Un retiro después de las 21:00 del 31 de diciembre ya cuenta como enero en UTC.

`publish.py change` revisa la plantilla, la autorización, los parámetros y las imágenes antes de mostrar los cambios, y se detiene si:

- falta la aprobación de esa fase, está vencida o empieza más de siete días después de aprobarse;
- un precio queda fuera de la mitad o el doble del previsto, o el cambio fuera de 700 a 1.400 CLP;
- el peor caso con los precios confirmados no cabe en el límite aprobado, contando las horas desde el encendido si la máquina se enciende antes de su ventana;
- el retiro excede la duración de la fase, o un precio solo se conoce hasta una fecha anterior;
- la fase ya estuvo encendida en otra ventana;
- un parámetro falta, sobra, no cumple la plantilla o contradice lo aprobado;
- los digest que se aplican no son los del registro de imágenes;
- en una cuenta compartida, la etiqueta `project` no es todavía una etiqueta de costos activa.

`foundation` se puede crear antes de la ventana. La máquina se enciende dentro de ella.

Antes de publicar se busca identidad en los archivos, en todas las referencias del repositorio y en su historial. `terminos.txt` lleva un término privado por línea. `publish.py push` repite esta búsqueda y no sube nada si encuentra algo:

```sh
. infra/session.sh
python3 infra/validate.py --identity --terms "$PRIVADO/terminos.txt"
```

## ENT-00: prueba corta

Usa la definición y las imágenes definitivas durante seis horas como máximo. Sirve para comprobar la dirección, los métodos, la memoria, la restauración y los dos caminos del retiro.

1. Antes de crear nada, comprobar que la cuenta puede pedir el plan gratuito y que ningún servicio de la cuenta cobra por los recursos de la demo fuera de la estimación. Si una orden se detiene, no continuar: ver [Cuenta en el plan gratuito de AWS](#cuenta-en-el-plan-gratuito-de-aws) y [Servicios de la cuenta](#servicios-de-la-cuenta-que-cobran-por-recurso):

```sh
. infra/session.sh
python3 infra/publish.py eligible
python3 infra/publish.py services
```

2. Copiar lo aprobado a los parámetros, elegir el alcance del presupuesto y crear las alarmas y los repositorios. Budgets no pide confirmar el correo: revisar en su consola que el presupuesto tiene las cuatro alarmas con el correo indicado:

```sh
. infra/session.sh
python3 infra/publish.py phase ENT-00 "$PRIVADO"
read -r -p "Correo personal para las alarmas: " CORREO
read -r -p "Presupuesto de toda la cuenta (account) o solo de la demo (project): " ALCANCE
python3 infra/publish.py set "$PRIVADO" foundation AlertAddress="$CORREO" BudgetScope="$ALCANCE"
python3 infra/publish.py change ENT-00 "$PRIVADO" foundation
```

3. Solo en una cuenta compartida: cuando la etiqueta `project` aparezca en Billing, hasta 24 horas después del paso anterior, activarla como etiqueta de costos y comprobarla. Si la primera orden la rechaza porque aún no aparece, repetir más tarde:

```sh
# Solo en una cuenta compartida
. infra/session.sh
aws ce update-cost-allocation-tags-status --cost-allocation-tags-status TagKey=project,Status=Active
python3 infra/publish.py label
```

4. Obtener los datos del proveedor y de Docker Compose. No se vuelven a consultar mientras la máquina exista, porque otra imagen del sistema la reemplaza:

```sh
. infra/session.sh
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

5. Construir y subir las imágenes, como explica [Imágenes](#imágenes-inventario-y-escaneo):

```sh
. infra/session.sh
python3 infra/publish.py push "$PRIVADO"
```

6. Ya dentro de la ventana aprobada, crear la máquina con la dirección todavía cerrada y contratar el plan gratuito. Debe terminar en `Plan FREE: ACTIVE`. Si queda pendiente, repetir la última orden más tarde; si se rechaza, la prueba termina aquí y se continúa con el [desmontaje](#desmontaje):

```sh
. infra/session.sh
python3 infra/publish.py set "$PRIVADO" demo Power=on PublicAccess=disabled
python3 infra/publish.py change ENT-00 "$PRIVADO" demo
python3 infra/publish.py plan
```

7. Esperar a que la máquina termine de arrancar, unos diez minutos, y hacer el ensayo de [restauración](#restauración-de-la-base) por Session Manager. Debe terminar en `Restored copy correct`:

```sh
. infra/session.sh
python3 infra/publish.py inside verify
```

8. Abrir la dirección y comprobarla. Cada `check` muestra `ok` o `WRONG` por comprobación y termina con error si alguna no se cumple:

```sh
. infra/session.sh
python3 infra/publish.py set "$PRIVADO" demo PublicAccess=enabled
python3 infra/publish.py change ENT-00 "$PRIVADO" demo
python3 infra/publish.py check open
python3 infra/publish.py check limit
python3 infra/publish.py inside memory
```

| Orden | Comprobación | Resultado esperado |
|---|---|---|
| `check open` | Página y salud de Urgencia | 200 |
| `check open` | `POST` sin sesión ni token | Un rechazo en JSON de Urgencia, no una página de error de CloudFront |
| `check open` | Ruta interna | 404 |
| `check open` | Máquina sin pasar por CloudFront | Sin conexión |
| `check limit` | Treinta `POST` seguidos a `/api/v1/sessions` desde aquí y, enseguida, uno desde la máquina, que sale por otra dirección | Los de aquí acaban en 429 y el de la máquina no |
| `inside memory` | Memoria de los contenedores | Anotarla. Si cabe con margen en 2 GB, la siguiente fase puede usar una máquina menor |

9. Entre 20 y 40 minutos después de la hora de retiro, comprobar que la máquina desapareció sin que nadie la borrara y por qué camino. La máquina se apaga un cuarto de hora antes y la programación llama a la hora: deben figurar los dos. Si falta uno, el otro fue el único que actuó. Anotarlo y revisar G4 de los [controles](security/OPS-002-controls.md) antes de ENT-04:

```sh
. infra/session.sh
python3 infra/publish.py retired "$PRIVADO"
```

10. Cerrar la dirección el mismo día. Sin máquina, su antigua dirección IP puede pasar a otro cliente del proveedor:

```sh
. infra/session.sh
python3 infra/publish.py set "$PRIVADO" demo Power=off PublicAccess=disabled
python3 infra/publish.py change ENT-00 "$PRIVADO" demo
```

11. Con la dirección cerrada, cancelar el plan y volver a contratarlo. La primera orden muestra si terminó de inmediato o en qué fecha termina: anotarlo, porque decide cómo será el desmontaje. La segunda debe terminar en `Plan FREE: ACTIVE`. Sin eso, ENT-04 no se puede abrir:

```sh
. infra/session.sh
python3 infra/publish.py leave
python3 infra/publish.py plan
```

El borrado de la distribución no se prueba aquí: un borrado rechazado a medias dejaría el conjunto inservible para ENT-04. Se comprueba en el desmontaje.

La distribución y su plan se conservan para ENT-04, que así usa la misma dirección. Si ENT-04 no se va a hacer, continuar con el [desmontaje](#desmontaje).

## Imágenes: inventario y escaneo

`infra/plan.json` inventaría las cuatro imágenes propias y `urgency-deploy`, que solo lleva cuatro archivos de este repositorio. PostgreSQL se descarga de su origen público con el digest fijado en `compose.yaml`. Los componentes están fijados en los `gradle.lockfile` de cada servicio y en `web/package-lock.json`.

`publish.py push` hace lo siguiente:

1. Exige un árbol sin cambios y repite la búsqueda de identidad de [Autorizaciones](#autorizaciones). Cada imagen lleva como etiqueta el commit completo.
2. Compila y construye para `linux/amd64` y comprueba la arquitectura real de las cinco imágenes. Si una no corresponde, no sube ninguna. Las etiquetas `:local` quedan en esa plataforma: en un equipo con otra arquitectura, `./dev up` las reconstruye.
3. Sube las que falten. Las etiquetas no se pueden reemplazar: si el commit ya se subió, se conserva su imagen y otro contenido necesita otro commit.
4. Espera el escaneo de las cuatro imágenes propias y escribe `release.json` con los digest, los hallazgos y las imágenes anteriores. Los mismos digest quedan en los parámetros.

El escaneo es el básico del registro: según el proveedor, revisa los paquetes del sistema operativo de la imagen y no las bibliotecas de Java o JavaScript, que dependen de los archivos de bloqueo. Los hallazgos críticos impiden publicar. Los altos y medios necesitan una decisión explícita: añadir a mano `"highAccepted": true` o `"mediumAccepted": true` en el `scan` de esa imagen. PostgreSQL no pasa por ese escaneo.

## ENT-04: publicación

1. Con su propia autorización, revisar de nuevo los servicios de la cuenta, actualizar el presupuesto y, dentro de la ventana aprobada, volver a encender la máquina con la dirección cerrada:

```sh
. infra/session.sh
python3 infra/publish.py services
python3 infra/publish.py phase ENT-04 "$PRIVADO"
python3 infra/publish.py change ENT-04 "$PRIVADO" foundation
python3 infra/publish.py push "$PRIVADO"
python3 infra/publish.py set "$PRIVADO" demo Power=on PublicAccess=disabled
python3 infra/publish.py change ENT-04 "$PRIVADO" demo
python3 infra/publish.py plan
```

2. Cuando la máquina termine de arrancar, repetir el ensayo de restauración, abrir la dirección y comprobarla:

```sh
. infra/session.sh
python3 infra/publish.py inside verify
python3 infra/publish.py set "$PRIVADO" demo PublicAccess=enabled
python3 infra/publish.py change ENT-04 "$PRIVADO" demo
python3 infra/publish.py check open
```

3. Comprobar como dos navegadores que las sesiones están separadas, que una sesión sigue abierta después de reiniciar Urgencia y que las rutas internas no responden desde fuera. Las cookies de prueba quedan en la carpeta privada:

```sh
. infra/session.sh
python3 infra/publish.py check sessions "$PRIVADO"
python3 infra/publish.py inside restart
python3 infra/publish.py check resumed "$PRIVADO"
python3 infra/publish.py check private
```

La demo completa depende de las tareas funcionales que aún no están integradas.

## Actualización

Con un commit nuevo y verificado, subir sus imágenes y aplicar el cambio. La máquina guarda una copia de la base, aplica la versión y responde de nuevo en unos minutos. `check release` espera hasta diez minutos a que responda con las imágenes elegidas:

```sh
. infra/session.sh
python3 infra/publish.py push "$PRIVADO"
python3 infra/publish.py change ENT-04 "$PRIVADO" demo
python3 infra/publish.py check release "$PRIVADO"
```

## Reversión

Vuelve a las imágenes anteriores y a los datos que había justo antes de actualizar. Lo escrito después se pierde:

```sh
. infra/session.sh
python3 infra/publish.py back "$PRIVADO"
python3 infra/publish.py change ENT-04 "$PRIVADO" demo
python3 infra/publish.py check release "$PRIVADO"
```

No hay vuelta automática. Si una versión no queda sana, la máquina la reintenta cada cinco minutos hasta que alguien aplica otra.

Para cortar de inmediato, poner `PublicAccess=disabled` con `publish.py set` y aplicar el cambio. Cierra la dirección sin tocar los datos.

## Restauración de la base

`urgency-sync verify` copia el volumen de la base, lo levanta en un contenedor separado y sin red, y compara el contenido de todas las tablas de los tres esquemas. Detiene la demo mientras copia, así que se hace con la dirección cerrada. Debe terminar en `Restored copy correct`.

Solo hay una copia, la anterior a la última actualización, y vive en el mismo disco. Si se pierde la máquina se pierden los datos, que son ficticios y vuelven a su estado inicial cada día.

## Desmontaje

En la fecha de retiro la máquina desaparece sola. El mismo día, una persona hace lo siguiente:

1. Cerrar la dirección, comprobar que no queda ninguna máquina de la demo y cancelar el plan:

```sh
. infra/session.sh
python3 infra/publish.py set "$PRIVADO" demo Power=off PublicAccess=disabled
python3 infra/publish.py change ENT-04 "$PRIVADO" demo
python3 infra/publish.py machines
python3 infra/publish.py leave
```

2. Borrar el conjunto. `leave` muestra si el plan ya terminó o en qué fecha termina. Si el proveedor rechaza el borrado, repetirlo el día en que termine: desde entonces la lista de acceso se cobra:

```sh
. infra/session.sh
python3 infra/publish.py remove demo
```

3. Revisar el gasto a las 24 y 72 horas y anotarlo en CLP. Las alarmas siguen activas mientras tanto.
4. Con el gasto final revisado, eliminar las alarmas y los repositorios con sus imágenes, y comprobar que no queda nada. `leftovers` busca la etiqueta `project=urgency-demo` y cuenta como propio solo lo que creó uno de los dos conjuntos: lo demás que lleve la etiqueta, como recursos ajenos de una cuenta compartida, solo lo cuenta y no lo toca. La lista del proveedor tarda unos minutos en olvidar lo borrado: si muestra algo recién borrado, repetirla más tarde:

```sh
. infra/session.sh
python3 infra/publish.py remove foundation
python3 infra/publish.py leftovers
```
