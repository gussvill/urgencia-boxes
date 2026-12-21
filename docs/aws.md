# Publicación en AWS: preparación, costos y retiro

Estado: la prueba corta y la publicación de la demo se hicieron el 20 de diciembre de 2026, ver [Resultado de ENT-00](#resultado-de-ent-00) y [Resultado de ENT-04](#resultado-de-ent-04). Esta guía y los archivos de `infra/` no crean recursos ni autorizan gasto por sí solos. Las órdenes que contactan al proveedor son para quien tenga la autorización.

## Qué se publica

Una sola máquina con el mismo Docker Compose del arranque local, detrás de una dirección HTTPS del proveedor (`https://….cloudfront.net`). No hay balanceador, base administrada, registro de imágenes, dominio propio ni dirección IP fija. La máquina no sale a Internet: solo alcanza el almacén de la demo, un bucket S3 cifrado.

| Tramo | Definición | Protección |
|---|---|---|
| Navegador a CloudFront | Distribución con el dominio y el certificado del proveedor | HTTPS. Cerrada hasta que se pide. Las visitas no se registran, ver [Registros](#registros) |
| CloudFront a la máquina | Puerto 8080 | El grupo de seguridad solo admite la lista de direcciones de CloudFront. El tramo va en HTTP, ver [Tramo interno](#tramo-interno) |
| Nginx a los tres servicios y a PostgreSQL | Redes internas de Compose, las mismas del arranque local | Sin puertos hacia fuera |
| Máquina al almacén | Punto de acceso de S3 dentro de la red, de tipo *gateway*, sin costo | La única salida del grupo de seguridad: HTTPS hacia la lista de direcciones de S3 de la región. La política del punto de acceso solo deja leer los archivos, la versión y las órdenes de la demo y los paquetes del sistema, borrar cada orden tomada y escribir las respuestas |
| Administración | Órdenes fijas que la máquina lee del almacén | Sin SSH, sin Session Manager y sin puertos de entrada |

La máquina lee cada cinco minutos, del almacén, la versión que deja `publish.py`: el nombre público y la suma de cada archivo que debe cargar. La fecha de retiro y el nombre del almacén son etiquetas de la propia máquina. Con eso:

- aplica una versión nueva o vuelve a la anterior sin cambiar de máquina ni de dirección;
- repara lo que no responde;
- responde las órdenes `verify`, `memory` y `restart`, una vez cada una, y deja la respuesta en el almacén;
- se apaga y se elimina un cuarto de hora antes de la fecha de retiro, o una hora después de arrancar si nunca recibió su fecha o su versión.

Todos los días a las 05:00 de Chile la base vuelve a su estado inicial. Las sesiones y los turnos abiertos a esa hora se pierden.

### Diferencias con el arranque local

Están todas en `infra/compose.cloud.yaml`: puerto 8080 en todas las interfaces, reinicio automático, registros rotados, límites para la base, nombre público en lugar de `localhost`, sonda `/healthz` cerrada desde fuera, dirección del visitante tomada de la que añade CloudFront y contenedores sin salida a Internet. PostgreSQL corre la misma imagen fijada en `compose.yaml`, cargada desde el almacén con el nombre `urgency-postgres:local`. Las demás imágenes, las credenciales por archivo, los usuarios y los límites de los servicios no cambian. La mensajería queda apagada.

### Tramo interno

Entre CloudFront y la máquina el tráfico va en HTTP, sin cifrar, por la red del proveedor o entre sus direcciones públicas. Es una limitación aceptada para esta demo, que solo usa datos ficticios. `OriginLeg` elige el modo y no tiene valor por defecto:

| `OriginLeg` | Camino | Cuándo |
|---|---|---|
| `http` | Dirección pública de la máquina, filtrada por el grupo de seguridad | El único modo que admite el plan gratuito. Decisión registrada |
| `private` | Origen privado dentro de la red. Nadie más puede llegar a la máquina | No disponible: exige el plan Business, de pago. La validación lo rechaza mientras el plan sea el gratuito |

### Registros

Todas las conexiones de la red de la máquina se guardan en un bucket propio de `foundation`, cifrado, sin acceso público y con reglas de caducidad. El almacén anota además cada solicitud que recibe en ese mismo bucket. CloudFront no registra las visitas: el proveedor rechaza el plan gratuito si la dirección tiene ese registro. Los registros de la red incluyen direcciones IP y se guardan hasta tres o cuatro días después de llegar: la regla los vence a las 24 horas, pero el proveedor redondea cada vencimiento a la medianoche UTC siguiente; como el bucket guarda versiones, el registro vencido queda como versión anterior, que se borra 24 horas después, también redondeado, y las reglas se aplican con algo de retraso. El paso 12 de [ENT-00](#ent-00-prueba-corta) lo comprueba con un listado de las versiones del bucket.

## Archivos

| Archivo | Contenido |
|---|---|
| `infra/foundation.json` | Presupuesto con alarmas, almacén cifrado con su propia clave y bucket de registros que se borran a los tres o cuatro días |
| `infra/demo.json` | Red con su registro de conexiones, punto de acceso al almacén, máquina, dirección pública, permisos y retiro automático |
| `infra/compose.cloud.yaml` | Lo que cambia respecto de `compose.yaml` |
| `infra/machine.py` | Carga de las imágenes, actualización, vuelta atrás, reparación, órdenes, reinicio diario y prueba de restauración |
| `infra/Dockerfile` | Imagen que solo lleva esos archivos hasta la máquina. Nunca corre |
| `infra/plan.json` | Fases, límites, precios con su fuente e inventario de imágenes |
| `infra/validate.py` | Revisión sin red ni credenciales |
| `infra/publish.py` | Órdenes de esta guía que usan varios documentos o comprueban lo publicado |
| `infra/session.sh` | Comienzo de cada bloque: carpeta privada, región y cuenta autorizada |

## Validación sin desplegar

```sh
python3 infra/validate.py
```

`./gradlew infrastructureTest` añade definiciones inseguras que deben rechazarse, ejecuta esta guía en orden con un proveedor simulado, un proceso por sección, y ensaya la máquina con contenedores locales: arranque, carga de archivos, restauración, actualización, vuelta atrás, órdenes, reinicio diario y retiro.

Esto no demuestra que el proveedor acepte las plantillas, que haya cuota ni que la dirección funcione. Esa evidencia requiere una cuenta y una autorización.

## Requisitos

- AWS CLI v2, Docker con `buildx`, Git, `curl` y Python 3.10 o posterior, además de lo que pide el arranque local para compilar.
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

- La etiqueta `project` aparece en Billing, Cost allocation tags, hasta 24 horas después de que exista el primer recurso que la lleva: el almacén, el bucket de registros y la clave de `foundation`. Por eso `foundation` se crea al menos un día antes de la ventana de ENT-00.
- Se activa en esa misma página o con el paso 3 de ENT-00. La activación tarda hasta 24 horas en reflejarse y el presupuesto cuenta el gasto desde entonces, no antes.
- `publish.py change` no enciende la máquina mientras la etiqueta no esté activa.
- Lo que no lleva la etiqueta no entra en el presupuesto: GuardDuty, que cobra a la cuenta, y lo que el proveedor no atribuya a la máquina, al almacén o a la clave. La tabla de costos lo incluye, pero las alarmas no lo ven.
- Si nadie más usa la etiqueta como etiqueta de costos, se desactiva después del desmontaje.

### Servicios de la cuenta que cobran por recurso

Algunos servicios cobran por cada máquina, disco o solicitud nuevos si están activos en la cuenta. `publish.py services` los revisa con llamadas de solo lectura antes de cada encendido. La cuenta propuesta se revisó el 17 de diciembre de 2026:

| Servicio | Estado revisado | Qué detiene la guía |
|---|---|---|
| GuardDuty | Activo, con eventos, consultas de nombres y registros de flujo, en la estimación | La vigilancia de procesos (`RUNTIME_MONITORING`) o de discos (`EBS_MALWARE_PROTECTION`), apagadas en la revisión, o la de las solicitudes al almacén (`S3_DATA_EVENTS`), que no se revisó |
| Inspector | Verificado apagado para EC2 y ECR | Activo para EC2. La demo no usa ECR |
| Config | Verificado sin grabadores | Un grabador activo |
| Security Hub | Verificado sin suscripción | Una suscripción |
| Backup | Verificado sin planes | Cualquier plan |

Si `services` se detiene: excluir la demo de ese servicio, o añadir su precio a `infra/plan.json` y volver a aprobar la fase. En una cuenta exclusiva GuardDuty estaría apagado salvo que alguien lo active, y la estimación lo incluye igual.

### Cuenta en el plan gratuito de AWS

AWS no permite contratar planes de tarifa plana de CloudFront a una cuenta que está en su plan gratuito (Free Tier). `publish.py eligible` lo comprueba y solo continúa con una cuenta en el plan de pago. Sin el plan gratuito de CloudFront cada visita se cobraría y nada limitaría cuántas llegan, así que la dirección no se abre: no hay modo de pago por uso.

Si una cuenta nueva quedara en el plan gratuito de AWS, la salida es pasarla al plan de pago antes de ENT-00 y repetir `eligible`. Esa decisión, con lo que implique para los créditos del plan gratuito, es de quien administra la cuenta.

Cada cuenta admite además tres planes gratuitos de CloudFront como máximo, y el límite no se puede ampliar. Antes de ENT-00, comprobar que queda uno libre.

## Costos en CLP

Esta guía no autoriza gasto: cada fase tiene su propia aprobación. Las cifras son una estimación registrada el 18 de diciembre de 2026 a partir de `infra/plan.json`, con impuesto, para una cuenta en el plan de pago: no descuentan el nivel gratuito ni créditos.

| Fase | Duración máxima | Estimación | Peor caso | Límite de la fase | `MonthlyLimitUsd` |
|---|---|---|---|---|---|
| ENT-00, prueba corta | 6 horas | 500 CLP | 8.555 CLP | 9.000 CLP | 5 USD |
| ENT-04, demo de la evaluación | 240 horas | 14.085 CLP | 25.671 CLP | 36.000 CLP | 20 USD |
| Total | | 14.585 CLP | 34.226 CLP | 45.000 CLP | |
| Total sin el plan gratuito, por comprobar | | | 52.290 CLP | 45.000 CLP | No se abre |

Las cantidades de cada fila de `infra/plan.json`, como horas, gigabytes, solicitudes o eventos, son supuestos de uso. El peor caso suma un día de retiro tardío, el doble de archivos guardados, 10 GB de salida, diez veces las solicitudes al almacén y a su clave, los registros de la red y lo que analiza GuardDuty, y un mes de la lista de acceso fuera del plan gratuito. Cada fila dice en `control` qué la acota:

- **Horas.** La máquina se elimina por dos caminos: ella misma, un cuarto de hora antes de la fecha de retiro, y una programación del proveedor, a esa hora. Se ejecutan por separado, pero leen la misma fecha aprobada. Si la máquina no recibe su fecha o su versión durante la primera hora, se retira sola.
- **Ventanas.** Cada fase se enciende en una sola ventana. Encender antes de la ventana cuenta las horas y el costo desde ese momento, y otra ventana de la misma fase es una nueva decisión. `publish.py` guarda la ventana usada en `windows.json`, en la carpeta privada.
- **Procesador.** Los créditos `standard` frenan la máquina en vez de cobrar. El modo `unlimited` podría añadir miles de pesos.
- **Visitas.** El plan gratuito de tarifa plana cubre 1 millón de solicitudes y 100 GB al mes. Lo que pase de ahí no se cobra, sea cual sea la ruta pedida, pero el proveedor puede empeorar la entrega si el exceso se mantiene. `publish.py` se niega a abrir la dirección si el plan no figura activo.
- **Salida.** La máquina solo abre conexiones hacia el almacén, por un punto de acceso sin costo y sin pasar por Internet. Los contenedores no pueden iniciar conexiones hacia fuera.
- **Almacén y registros.** Los archivos de cada commit se suben una vez. Los registros se borran a los tres o cuatro días de llegar, y el almacén se vacía con `publish.py empty` en el desmontaje.
- **Clave.** Una sola clave, que el proveedor borra una semana después de retirar `foundation`. ENT-00 cuenta como máximo esa semana, la anterior a su ventana y su día de retiro tardío.

La última fila supone el mismo tráfico que cubre el plan, cobrado con los precios de Sudamérica, de donde vendrían las visitas. Esos precios están **por comprobar** y la fila **no cabe en el límite**: ver [Cuenta en el plan gratuito de AWS](#cuenta-en-el-plan-gratuito-de-aws).

### Datos confirmados

Consultados el 17 de diciembre de 2026 en la documentación pública del proveedor. Cada autorización vuelve a confirmar los precios.

| Qué | Valor | Fuente |
|---|---|---|
| Máquina `t3a.medium`, Linux, us-east-1 | 0,0376 USD por hora | https://aws.amazon.com/ec2/pricing/on-demand/ |
| Disco `gp3` | 0,08 USD por GB al mes | https://aws.amazon.com/ebs/pricing/ |
| Dirección IPv4 pública en uso | 0,005 USD por hora | https://aws.amazon.com/vpc/pricing/ |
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

Los precios del almacén, de su clave, de los registros de la red y de GuardDuty no se consultaron para esta estimación: son supuestos, con la fuente donde confirmarlos.

| Partida | Precio usado | Fuente | Estado |
|---|---|---|---|
| `store-gb`, archivos del almacén y registros | 0,023 USD por GB al mes | https://aws.amazon.com/s3/pricing/ | Supuesto, por comprobar |
| `store-requests-thousand`, solicitudes al almacén, todas al precio de una escritura | 0,005 USD por mil | https://aws.amazon.com/s3/pricing/ | Supuesto, por comprobar |
| `network-logs-gb`, registros de conexiones de la red entregados al bucket | 0,25 USD por GB | https://aws.amazon.com/cloudwatch/pricing/ | Supuesto, por comprobar |
| `key-month`, clave propia del almacén | 1 USD al mes | https://aws.amazon.com/kms/pricing/ | Supuesto, por comprobar |
| `key-requests-10k`, solicitudes a esa clave | 0,03 USD por 10.000 | https://aws.amazon.com/kms/pricing/ | Supuesto, por comprobar |
| `threat-logs-gb`, registros de flujo y consultas de nombres analizados | 1 USD por GB | https://aws.amazon.com/guardduty/pricing/ | Supuesto, por comprobar |
| `threat-events-million`, eventos de llamadas al proveedor analizados | 4 USD por millón | https://aws.amazon.com/guardduty/pricing/ | Supuesto, por comprobar |

En ENT-04 la estimación supone 3 GB guardados, 20.000 solicitudes al almacén, sobre todo las lecturas de la máquina cada cinco minutos, 0,05 GB de registros de la red, tres cuartos de mes de la clave y 10.000 solicitudes a ella: 1.144 CLP. El peor caso, con el doble de archivos, diez veces lo demás y un mes de la clave: 3.050 CLP. En ENT-00, 156 y 749 CLP.

GuardDuty estaba activo en la cuenta revisada. Una máquina que solo habla con CloudFront y con el almacén genera pocos registros, y sus lecturas del almacén no son eventos de llamadas al proveedor. En ENT-04 la estimación supone 0,1 GB y 10.000 eventos, sobre todo las llamadas de quien publica: 167 CLP. El peor caso supone diez veces eso: 1.666 CLP. ENT-00 es la décima parte. Con los precios confirmados, la autorización corrige las cifras.

### Por comprobar

1. Cambio de 1.000 CLP por dólar. Se usa el del día de la aprobación.
2. Impuesto del 19 %. Figura en el perfil de facturación.
3. Comprobado en ENT-00: el plan gratuito admite una distribución creada por plantilla.
4. Comprobado en ENT-00: la admite mientras la dirección está cerrada.
5. Comprobado en ENT-00: con la dirección cerrada, un plan gratuito cancelado termina en segundos y se puede contratar de nuevo. Falta comprobar el borrado de la distribución, que ocurre en el desmontaje.
6. Política administrada de encabezados de respuesta. No se usa ninguna: los encabezados los pone Nginx.
7. Que la lista de acceso web de CloudFront solo se pueda crear en us-east-1. Toda la definición usa esa región.
8. Los precios del almacén, de su clave, de los registros de la red y de GuardDuty, y los de la última fila de la tabla de costos.
9. La forma de las respuestas que lee `publish.py`: el estado del plan, las funciones de GuardDuty, el estado de Inspector, el error de Security Hub sin suscripción, el estado de una clave retirada y el evento del retiro en CloudTrail. ENT-00 comprobó la del plan, la de GuardDuty y la del retiro. Si una no coincide, la orden se detiene sin cambiar nada.
10. Comprobado en ENT-00: los paquetes de Amazon Linux 2023, entre ellos Docker, llegan por el punto de acceso al almacén. Sus repositorios son buckets S3 de la región, `al2023-repos-<región>-de612dc2`, que la imagen del sistema pide con su nombre `dualstack`. Si no llegan, la máquina no tiene Docker y `inside verify` no recibe respuesta en el paso 7 de ENT-00.
11. Comprobado el 20 de diciembre de 2026: el plan gratuito rechaza una distribución con registro de visitas de CloudFront y la acepta sin él. La plantilla no lo incluye y la validación lo rechaza.
12. Comprobado en ENT-00: la programación deja su llamada en CloudTrail aunque la máquina ya se haya retirado. `retired` lo muestra.
13. Que el presupuesto acepte el filtro por etiqueta `CostFilters`, y qué partidas atribuye el proveedor a la etiqueta en una cuenta compartida.
14. Que la caducidad borre cada registro, su versión anterior y su marca de borrado tres o cuatro días después de llegar. El paso 12 de ENT-00 lo comprueba; si no se cumple, `remove foundation` espera.

Lo comprobado está en [Resultado de ENT-00](#resultado-de-ent-00). Lo que falta de los puntos 5 y 9 se resuelve en el desmontaje. El 14, al menos cinco días después de cerrar ENT-00. El 13, con la primera factura de una cuenta compartida.

### Presupuesto y alarmas

El presupuesto empieza de nuevo cada mes y mide lo que fija `BudgetScope`, ver [La cuenta](#la-cuenta). Si una fase toca dos meses en hora UTC, la validación exige que ambos presupuestos quepan en el límite aprobado. Avisa al 50 %, 80 % y 100 % del gasto real y al 100 % del previsto. **Las alarmas llegan con horas de retraso y no cortan nada.**

## Autorizaciones

ENT-00 y ENT-04 se aprueban por separado, cada una con su archivo. Aprobar la prueba no abre la publicación. Todo lo privado vive en una carpeta fuera del repositorio que solo su dueño puede abrir, y `publish.py` rechaza otra. Por defecto es `$HOME/urgencia-publicacion`; otra se indica con `export PRIVADO=<ruta>` antes de los bloques.

Quien administra la cuenta da su número, que se guarda solo en esa carpeta. Cada orden lo compara con la cuenta de las credenciales y nunca lo muestra:

```sh
export PRIVADO="${PRIVADO:-$HOME/urgencia-publicacion}"
mkdir -p -m 0700 "$PRIVADO"
printf 'Número de la cuenta autorizada: '; read -r CUENTA
printf '%s\n' "$CUENTA" > "$PRIVADO/cuenta.txt"
. infra/session.sh
```

Quien aprueba escribe `ENT-00.json` y, cuando corresponda, `ENT-04.json`, con un precio confirmado por cada fila de `infra/plan.json`:

```json
{
  "phase": "ENT-04", "approvedOn": "2026-12-20", "limitClp": 36000, "budgetUsd": 20, "originLeg": "http",
  "startsAt": "2026-12-21T20:00:00-03:00", "retireAt": "2026-12-31T20:00:00-03:00",
  "clpPerUsd": 1000, "taxPercent": 19,
  "usd": {"machine": 0.0376, "public-address": 0.005, "disk-gb": 0.08, "outbound-gb": 0.09, "firewall-month": 5,
          "store-gb": 0.023, "store-requests-thousand": 0.005, "network-logs-gb": 0.25, "key-month": 1, "key-requests-10k": 0.03,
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
- `release.json` no tiene la suma de cada archivo, el escaneo de cada imagen propia o la versión fijada de Compose con su suma;
- en una cuenta compartida, la etiqueta `project` no es todavía una etiqueta de costos activa.

`foundation` se puede crear antes de la ventana. La máquina se enciende dentro de ella. Cuando la máquina queda encendida, `change` deja su versión en el almacén; cuando queda apagada, la quita.

Antes de publicar se busca identidad en los archivos, en todas las referencias del repositorio y en su historial. `terminos.txt` lleva un término privado por línea. `publish.py push` repite esta búsqueda y no sube nada si encuentra algo:

```sh
. infra/session.sh
python3 infra/validate.py --identity --terms "$PRIVADO/terminos.txt"
```

## ENT-00: prueba corta

Usa la definición y las imágenes definitivas durante seis horas como máximo. Sirve para comprobar la dirección, los métodos, la memoria, la restauración, la llegada de los paquetes por el almacén y los dos caminos del retiro.

1. Antes de crear nada, comprobar que la cuenta puede pedir el plan gratuito y que ningún servicio de la cuenta cobra por los recursos de la demo fuera de la estimación. Si una orden se detiene, no continuar: ver [Cuenta en el plan gratuito de AWS](#cuenta-en-el-plan-gratuito-de-aws) y [Servicios de la cuenta](#servicios-de-la-cuenta-que-cobran-por-recurso):

```sh
. infra/session.sh
python3 infra/publish.py eligible
python3 infra/publish.py services
```

2. Copiar lo aprobado a los parámetros, elegir el alcance del presupuesto y crear las alarmas, el almacén con su clave y el bucket de registros. Budgets no pide confirmar el correo: revisar en su consola que el presupuesto tiene las cuatro alarmas con el correo indicado:

```sh
. infra/session.sh
python3 infra/publish.py phase ENT-00 "$PRIVADO"
printf 'Correo personal para las alarmas: '; read -r CORREO
printf 'Presupuesto de toda la cuenta (account) o solo de la demo (project): '; read -r ALCANCE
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

4. Obtener los datos del proveedor: la imagen del sistema, las listas de direcciones de CloudFront y de S3 en la región y la zona. No se vuelven a consultar mientras la máquina exista, porque otra imagen del sistema la reemplaza:

```sh
. infra/session.sh
python3 infra/publish.py set "$PRIVADO" demo \
  MachineImage="$(aws ssm get-parameter --query Parameter.Value --output text \
    --name /aws/service/ami-amazon-linux-latest/al2023-ami-kernel-default-x86_64)" \
  OriginPrefixList="$(aws ec2 describe-managed-prefix-lists --query 'PrefixLists[0].PrefixListId' --output text \
    --filters Name=prefix-list-name,Values=com.amazonaws.global.cloudfront.origin-facing)" \
  StorePrefixList="$(aws ec2 describe-managed-prefix-lists --query 'PrefixLists[0].PrefixListId' --output text \
    --filters Name=prefix-list-name,Values=com.amazonaws.us-east-1.s3)" \
  AvailabilityZone="$(aws ec2 describe-instance-type-offerings --query 'InstanceTypeOfferings[0].Location' --output text \
    --location-type availability-zone --filters Name=instance-type,Values=t3a.medium)"
```

5. Construir, escanear y subir las imágenes al almacén, como explica [Imágenes](#imágenes-inventario-y-escaneo):

```sh
. infra/session.sh
python3 infra/publish.py push "$PRIVADO"
```

6. Ya dentro de la ventana aprobada, crear la máquina con la dirección todavía cerrada y contratar el plan gratuito. `change` deja la versión en el almacén y la máquina la toma en su siguiente ronda. El plan debe terminar en `Plan FREE: ACTIVE`. Si queda pendiente, repetir la última orden más tarde; si se rechaza, la prueba termina aquí y se continúa con el [desmontaje](#desmontaje):

```sh
. infra/session.sh
python3 infra/publish.py set "$PRIVADO" demo Power=on PublicAccess=disabled
python3 infra/publish.py change ENT-00 "$PRIVADO" demo
python3 infra/publish.py plan
```

7. Esperar a que la máquina termine de arrancar, unos diez minutos, y hacer el ensayo de [restauración](#restauración-de-la-base). La orden queda en el almacén y la máquina la responde en su siguiente ronda: `inside` espera hasta quince minutos. Debe terminar en `Restored copy correct`. Si no llega respuesta, la máquina no logró instalar Docker o cargar sus archivos: no abrir la dirección y apagarla con el paso 10:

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
| `check limit` | Treinta `POST` seguidos a `/api/v1/sessions` desde aquí y treinta más, cada uno con otra dirección inventada en `X-Forwarded-For` | Los de aquí llegan a 429, y de los que inventan una dirección al menos 20 de 30 también. El límite devuelve una apertura cada 3 segundos, así que algunos 403 son normales; si la dirección inventada lo evitara, ninguno llegaría a 429. Con más de un segundo por envío pasan más de diez y la orden falla aunque el límite funcione: repetirla desde una conexión más rápida |
| `inside memory` | Memoria de los contenedores | Anotarla. Si cabe con margen en 2 GB, la siguiente fase puede usar una máquina menor |

9. Entre 20 y 40 minutos después de la hora de retiro, comprobar que la máquina desapareció sin que nadie la borrara y por qué camino. La máquina se apaga un cuarto de hora antes y la programación llama a la hora: deben figurar los dos. Si falta uno, el otro fue el único que actuó. Anotarlo y revisar G4 de los [controles](security/OPS-002-controls.md) antes de ENT-04:

```sh
. infra/session.sh
python3 infra/publish.py retired "$PRIVADO"
```

10. Cerrar la dirección el mismo día y quitar la versión del almacén. Sin máquina, su antigua dirección IP puede pasar a otro cliente del proveedor:

```sh
. infra/session.sh
python3 infra/publish.py set "$PRIVADO" demo Power=off PublicAccess=disabled
python3 infra/publish.py change ENT-00 "$PRIVADO" demo
```

11. Con la dirección cerrada, cancelar el plan y volver a contratarlo. La primera orden muestra si terminó de inmediato o en qué fecha termina: anotarlo, porque decide cómo será el desmontaje. La segunda debe terminar en `Plan FREE: ACTIVE`. Si el proveedor responde que hay un cambio en curso, o el plan queda en `SYNC_IN_PROGRESS`, repetirla un minuto después. Sin el plan activo, ENT-04 no se puede abrir:

```sh
. infra/session.sh
python3 infra/publish.py leave
python3 infra/publish.py plan
```

12. Al menos cinco días después de cerrar la dirección, comprobar que el bucket de registros no guarda nada de más de cuatro días. La orden lista todas las versiones y marcas de borrado del bucket, muestra cuántas hay y la edad de la más antigua, y termina con error si alguna pasa de cuatro días. Si ENT-04 empieza antes, hacerlo durante ENT-04; si ENT-04 no se va a hacer, antes del paso 4 del desmontaje. Si falla, los registros con direcciones IP duran más de lo que dice E7 de los [controles](security/OPS-002-controls.md): anotarlo y revisar la caducidad del bucket:

```sh
. infra/session.sh
python3 infra/publish.py logs
```

El borrado de la distribución no se prueba aquí: un borrado rechazado a medias dejaría el conjunto inservible para ENT-04. Se comprueba en el desmontaje.

La distribución, su plan y los archivos del almacén se conservan para ENT-04, que así usa la misma dirección. Si ENT-04 no se va a hacer, continuar con el [desmontaje](#desmontaje).

### Resultado de ENT-00

Hecha el 20 de diciembre de 2026 con las imágenes de la revisión `953aab6` y una máquina `t3a.medium`.

| Qué | Resultado |
|---|---|
| Plan gratuito | Activo con la distribución creada por plantilla y la dirección cerrada. El proveedor lo rechazó mientras la dirección tenía registro de visitas; se quitó ese registro |
| Paquetes del sistema | Llegaron por el punto de acceso al almacén y Docker quedó instalado |
| Restauración | `Restored copy correct`, 27 tablas iguales |
| Dirección | `check open`, `check private` y `check limit` sin fallas. En `check limit`, 17 de 30 envíos propios y 27 de 30 con una dirección inventada respondieron 429 |
| Consola | Recorrido de 18 pasos en un navegador, dos veces, y 21 vistas entre teléfono y escritorio sin desbordes |
| Memoria | Urgencia 211 de 768 MiB, Asignaciones 201 de 768, Camas 190 de 768, PostgreSQL 76 de 512 y la consola 3 de 128 |
| Arranque | El primero tardó más que el plazo de las sondas, porque la máquina parte sin créditos de CPU. La demo quedó sana después, pero la máquina no lo informó: se corrigió |
| Retiro | La máquina se apagó sola y la programación también llamó a la hora, con sus propios permisos. No quedó ninguna máquina |
| Fin del plan | Con la dirección cerrada, la cancelación terminó en segundos. El primer intento de contratarlo de nuevo llegó antes y se rechazó; el segundo lo dejó activo en menos de un minuto |

## Imágenes: inventario y escaneo

`infra/plan.json` inventaría las cuatro imágenes propias, PostgreSQL y `urgency-deploy`, que solo lleva cuatro archivos de este repositorio, no tiene programas y nunca corre. Los componentes están fijados en los `gradle.lockfile` de cada servicio y en `web/package-lock.json`. Las imágenes viajan como archivos del almacén: no hay registro de imágenes.

`publish.py push` hace lo siguiente:

1. Exige un árbol sin cambios y repite la búsqueda de identidad de [Autorizaciones](#autorizaciones).
2. Si el commit ya se subió, conserva sus archivos y solo lo vuelve a elegir: el registro de cada commit queda en el almacén y otro contenido necesita otro commit.
3. Compila y construye para `linux/amd64`, descarga PostgreSQL con el digest fijado en `compose.yaml` y comprueba la arquitectura real de las seis imágenes. Si una no corresponde, no sube ninguna. Las etiquetas `:local` quedan en esa plataforma: en un equipo con otra arquitectura, `./dev up` las reconstruye.
4. Guarda cada imagen como un archivo comprimido con `docker save` y escanea las cuatro propias con la versión de Trivy fijada por digest en `infra/plan.json`.
5. Descarga Docker Compose en la versión fijada en `infra/plan.json` y lo compara con la suma que publica su proyecto. Si no coincide, no sube nada.
6. Sube cada archivo al almacén, con su suma SHA-256 como nombre, y escribe `release.json` con las sumas, los hallazgos y las imágenes anteriores.

La máquina descarga del almacén cada archivo de su versión, comprueba su suma y solo entonces lo carga con `docker load`. Un archivo que no coincide no se usa. Todo eso ocurre antes de detener la versión que corre.

El escaneo revisa los paquetes del sistema operativo y las bibliotecas de cada imagen, y descarga su base de vulnerabilidades en el equipo de quien publica, nunca en la máquina. Los hallazgos críticos impiden publicar. Los altos y medios necesitan una decisión explícita: añadir a mano `"highAccepted": true` o `"mediumAccepted": true` en el `scan` de esa imagen. PostgreSQL, fijada por digest en su origen público, y `urgency-deploy`, sin programas, no pasan por ese escaneo.

## ENT-04: publicación

1. Con su propia autorización, revisar de nuevo los servicios de la cuenta, actualizar el presupuesto y, dentro de la ventana aprobada, volver a encender la máquina con la dirección cerrada. `push` no vuelve a subir un commit que ya está en el almacén:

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

### Resultado de ENT-04

La actualización a `309c61a`, que reemplazó a la versión publicada antes ese mismo día (`c3edb11`), se entregó el 20 de diciembre de 2026 a las 19:47 de Santiago, con `release` y la misma dirección de ENT-00.

| Qué | Resultado |
|---|---|
| Versión | `check release`: la máquina responde con las imágenes de `309c61a`. La dirección sirve `index-CK5lJ6Cd.js` e `index-C1wuiZ8s.css` |
| Continuidad | `check resumed`: la sesión abierta antes del cambio siguió vigente |
| Dirección | `check open` sin fallas: portada y salud 200, escritura sin sesión rechazada en JSON, ruta interna 404 y máquina inaccesible sin CloudFront. Un 504 de CloudFront durante la activación fue pasajero |
| Escaneo | Trivy 0.76.0 sin hallazgos críticos, altos ni medios en las cuatro imágenes propias y sin aceptaciones, con las bases UBI 10 |
| Criterios en la dirección pública | 22 de 22 comprobaciones contra `ejemplos_aceptacion.json`: CA1 a CA6, R7, la importación de `eventos.jsonl` (298 aceptadas, 9 duplicadas y 4 rechazadas), el corte de las 12:00 con sus 25 posiciones, las 11 alertas de saturación y 46 visitas en espera al cierre. Un recuento hecho sin el código del producto dio las mismas cifras |
| Jornada completa | Bloqueada con el motivo `Falta el archivo de jornada.`, porque este despliegue no entrega `URGENCY_JORNADA_FILE` ([operación](operacion.md)). La importación del mismo archivo cubre el contraste del día |
| Consola | Portada, apertura y cierre de sesión en Chromium, Firefox y WebKit; 20 vistas en escritorio y en teléfono sin desbordes ni infracciones de axe; límites de C1 a C5 al segundo |

El mismo día a las 23:42 se entregó `b0fdc83`, que muestra AWS con su logo «Powered by AWS» y actualiza el README. `check release` y `check open` terminaron sin fallas, Trivy no informó hallazgos críticos, altos ni medios, y las 22 comprobaciones de aceptación y la portada en los tres navegadores volvieron a pasar en la dirección pública. Los commits posteriores solo cambian documentación.

## Actualización

Con un commit nuevo y verificado, subir sus archivos y entregarlos a la máquina encendida. `release` hace las mismas revisiones que `change` sin tocar los conjuntos. La máquina toma la versión en su siguiente ronda, carga y comprueba los archivos, guarda una copia de la base, aplica la versión y responde de nuevo en unos minutos. `check release` espera hasta diez minutos a que responda con las imágenes elegidas:

```sh
. infra/session.sh
python3 infra/publish.py push "$PRIVADO"
python3 infra/publish.py release ENT-04 "$PRIVADO"
python3 infra/publish.py check release "$PRIVADO"
```

## Reversión

Vuelve a las imágenes anteriores, que siguen en el almacén, y a los datos que había justo antes de actualizar. Lo escrito después se pierde:

```sh
. infra/session.sh
python3 infra/publish.py back "$PRIVADO"
python3 infra/publish.py release ENT-04 "$PRIVADO"
python3 infra/publish.py check release "$PRIVADO"
```

No hay vuelta automática. Si una versión no queda sana, la máquina la reintenta cada cinco minutos hasta que alguien entrega otra.

Para cortar de inmediato, poner `PublicAccess=disabled` con `publish.py set` y aplicar el cambio con `change`. Cierra la dirección sin tocar los datos.

## Restauración de la base

La orden `verify` copia el volumen de la base, lo levanta en un contenedor separado y sin red, y compara el contenido de todas las tablas de los tres esquemas. Detiene la demo mientras copia, así que se hace con la dirección cerrada. Debe terminar en `Restored copy correct`.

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

2. Borrar el conjunto de la demo y vaciar el almacén. `leave` muestra si el plan ya terminó o en qué fecha termina. Si el proveedor rechaza el borrado, repetirlo el día en que termine: desde entonces la lista de acceso se cobra. Sin la demo dejan de llegar los registros de la red, y `empty` borra todas las versiones de los archivos del almacén:

```sh
. infra/session.sh
python3 infra/publish.py remove demo
python3 infra/publish.py empty
```

3. Revisar el gasto a las 24 y 72 horas y anotarlo en CLP. Las alarmas siguen activas mientras tanto.
4. Con el gasto final revisado y al menos cuatro días después de `empty`, eliminar las alarmas, el almacén, el bucket de registros y la clave, y comprobar que no queda nada. Cada solicitud al almacén, también las de `empty`, deja un registro en el bucket de registros, y el proveedor lo borra tres o cuatro días después de que llega, por el redondeo a medianoche UTC y el versionado. `remove foundation` mira primero ese bucket y, si aún quedan registros, se niega sin consultar el almacén, así que la negativa no alarga la espera: esperar al menos tres días más sin otras órdenes que usen el almacén y repetirlo. La clave espera una semana, sin uso, antes de que el proveedor la borre: `leftovers` la muestra con su fecha y no la cuenta como resto. `leftovers` busca la etiqueta `project=urgency-demo` y cuenta como propio solo lo que creó uno de los dos conjuntos: lo demás que lleve la etiqueta, como recursos ajenos de una cuenta compartida, solo lo cuenta y no lo toca. La lista del proveedor tarda unos minutos en olvidar lo borrado: si muestra algo recién borrado, repetirla más tarde:

```sh
. infra/session.sh
python3 infra/publish.py remove foundation
python3 infra/publish.py leftovers
```
