# Publicación en AWS: preparación, costos y retiro

Estado: preparado y sin desplegar. Esta guía y los archivos de `infra/` no crean recursos ni autorizan gasto. Las órdenes que usan `aws` están escritas para quien tenga la autorización; ninguna se ha ejecutado contra una cuenta.

## Qué se publica

Una única dirección HTTPS, la que entrega API Gateway, delante de cuatro tareas privadas de ECS Fargate (web, Urgencia, Asignaciones y Camas) y una base PostgreSQL 18 privada.

| Tramo | Definición | Protección |
|---|---|---|
| Navegador a API Gateway | HTTP API con cuatro rutas: `GET /`, `GET /assets/*`, `GET /api/v1/*` y `POST /api/v1/*` | HTTPS con el certificado del proveedor, límite de frecuencia, cerrada por defecto |
| API Gateway a balanceador interno | Enlace privado con la VPC | HTTPS con un certificado propio cuyo nombre se verifica |
| Balanceador a web | Solo la tarea web es destino | HTTP dentro de la VPC, limitado por grupos de seguridad |
| Entre servicios | Nombres privados en `urgency.internal` | HTTP dentro de la VPC, un grupo de seguridad por servicio y credencial por destino |
| Servicios a base | Puerto 5432 desde los tres servicios Kotlin y la tarea de aprovisionamiento | TLS con verificación completa del servidor |

No hay cifrado extremo a extremo: los tramos del balanceador a web y entre servicios van en HTTP dentro de la red privada. La VPC no tiene salida ni entrada a Internet. Las imágenes, los registros y los secretos llegan por puntos de conexión privados.

Las tareas usan las mismas imágenes que `./dev up`, elegidas por digest. Cambian cuatro cosas: las credenciales llegan desde Secrets Manager como variables del proceso en vez de archivos, la conexión a la base exige TLS, la web reescribe al arrancar el nombre publicado y el DNS de su configuración, y los orígenes admitidos por Urgencia (`URGENCY_ALLOWED_ORIGINS`) pasan a ser la dirección pública. Esa última propiedad la implementa la tarea de sesiones; hasta integrarla no tiene efecto.

La sesión anónima vive en PostgreSQL, por lo que reemplazar una tarea no la pierde. Comprobarlo sobre la dirección pública corresponde a ENT-04.

## Archivos

| Archivo | Contenido |
|---|---|
| `infra/foundation.json` | Presupuesto con alarmas y repositorios privados de imágenes |
| `infra/network.json` | Red privada, flujos permitidos, balanceador interno y dirección pública |
| `infra/services.json` | Base, secretos, cuatro servicios y tarea de aprovisionamiento |
| `infra/probe.json` | Destino sintético para ENT-00 |
| `infra/restore.json` | Instancia separada para comprobar una copia |
| `infra/plan.json` | Fases, límites, precios supuestos e inventario de imágenes |
| `infra/validate.py` | Revisión sin red ni credenciales |

Las plantillas son CloudFormation en JSON. El proveedor guarda el estado, muestra los cambios antes de aplicarlos y retira cada conjunto completo, sin herramientas adicionales.

## Validación sin desplegar

```sh
python3 infra/validate.py
./gradlew infrastructureTest
```

La primera orden revisa referencias, exposición, flujos, permisos, etiquetas, costos e inventario. La segunda añade definiciones inseguras que deben rechazarse y un ensayo local: levanta las tareas tal como están escritas, en una red sin salida, contra un PostgreSQL que solo acepta TLS y cuyo administrador no es superusuario.

Esto no demuestra que el proveedor acepte las plantillas, que haya cuota o que la ruta pública funcione. Esa evidencia requiere una cuenta y una autorización.

## Certificados

- **Público.** Lo emite y renueva el proveedor para la dirección de API Gateway. No cubre el tramo interno.
- **Interno.** `InternalTransport` vale `https` por defecto y la plantilla se niega a crear la red sin `InternalCertificateArn` e `InternalServerName`. El certificado se solicita en Certificate Manager, en la misma región, para un nombre bajo control personal y con validación por DNS. Debe figurar como emitido antes de crear la red. Ese nombre no necesita resolver a ninguna dirección.
- **Excepción.** Sin un nombre verificable se puede usar `InternalTransport=http`. El tramo entre API Gateway y el balanceador queda entonces sin cifrar dentro de la red privada. Debe anotarse en la autorización antes de publicar.
- **Base.** `DatabaseCaCertificate` recibe la raíz pública regional `rds-ca-rsa2048-g1`, en PEM y codificada de nuevo en base64 en una sola línea.

## Costos en CLP

El gasto autorizado es cero. Las cifras son una estimación registrada el 17 de diciembre de 2026 a partir de `infra/plan.json`.

| Fase | Duración máxima | Estimación con impuesto | Límite de la fase |
|---|---|---|---|
| ENT-00, prueba de conectividad | 4 horas | 1.083 CLP | 5.000 CLP |
| ENT-04, demo completa | 168 horas | 37.719 CLP | 40.000 CLP |
| Total | | 38.802 CLP | 45.000 CLP |

Supuestos por confirmar antes de pedir cualquier autorización:

- **Precios.** Son precios públicos de lista de la región de referencia, anotados sin consultarlos ese día. Cada fila de `infra/plan.json` indica la página oficial donde confirmarla y lleva `confirmed: false`.
- **Cambio.** 1.000 CLP por dólar, un valor redondo de planificación. Usar el del día de la aprobación.
- **Impuesto.** 19 % sobre servicios digitales. Depende del perfil de facturación.
- **Enlace privado.** Se supone sin cargo por hora para una HTTP API.
- **Región.** `us-east-1` es solo la referencia de precios. Otra región cambia la estimación.
- **Consumo.** Las cantidades de tráfico, registros e imágenes son supuestos. Las de cómputo, base, secretos y puntos de conexión se cuentan en las plantillas.

El proveedor factura en dólares, así que el presupuesto de `infra/foundation.json` se fija en 45 USD y la plantilla no admite un valor mayor. Al cambio supuesto equivale al límite total. Avisa al 50 %, 80 % y 100 % del gasto real y al 100 % del previsto. Si el cambio confirmado supera los 1.000 CLP por dólar, hay que bajar ese máximo: la validación falla mientras no se haga.

Un presupuesto avisa con horas de retraso y no detiene recursos. El límite efectivo es la hora de retiro acordada.

## Autorizaciones

ENT-00 y ENT-04 se aprueban por separado, cada una con su archivo fuera del repositorio. Aprobar la prueba de conectividad no abre la publicación. El archivo recoge el límite, el horario y los precios confirmados, con una entrada en `usd` por cada fila de `infra/plan.json`:

```json
{
  "phase": "ENT-00", "approvedOn": "AAAA-MM-DD", "limitClp": 5000,
  "startsAt": "AAAA-MM-DDTHH:MM:SS-03:00", "retireAt": "AAAA-MM-DDTHH:MM:SS-03:00",
  "clpPerUsd": 0, "taxPercent": 0, "usd": {"fargate-vcpu": 0}
}
```

```sh
python3 infra/validate.py --phase ENT-00 --approval ARCHIVO
```

La orden falla si falta la aprobación de esa fase, si queda un precio sin confirmar, si el límite aprobado no cubre la estimación con esos precios o supera el de la fase, si el presupuesto excede el límite total al cambio confirmado, o si el retiro excede la duración prevista. No debe aplicarse nada mientras falle.

Antes de ENT-00 y de ENT-04 hay que comprobar además, en la cuenta personal: región, cuotas de Fargate y VPC, zonas que admiten el enlace privado, PostgreSQL 18 disponible y dirección personal para las alarmas. Los valores propios van en archivos de parámetros fuera del repositorio.

## ENT-00: prueba de conectividad

Usa la red definitiva con un destino que responde un texto sintético, sin base, secretos ni producto. Así se prueba la misma definición que se publicará.

1. Validar con `--phase ENT-00` y su aprobación.
2. Crear `foundation`, confirmar la suscripción de las alarmas y subir solo la imagen web.
3. Crear `network` con `PublicAccess=enabled` y después `probe`. Cada conjunto se crea con una revisión previa de cambios:

```sh
aws cloudformation create-change-set --change-set-type CREATE \
  --stack-name urgency-demo-network --change-set-name revision-1 \
  --template-body file://infra/network.json --parameters "file://$PARAMETROS/network.json"
aws cloudformation describe-change-set --stack-name urgency-demo-network --change-set-name revision-1
aws cloudformation execute-change-set --stack-name urgency-demo-network --change-set-name revision-1
```

`probe` y `services` necesitan además `--capabilities CAPABILITY_IAM`.

4. Comprobar y guardar, sin secretos:

| Comprobación | Resultado esperado |
|---|---|
| `GET /` y `GET /api/v1/probe` por HTTPS | 200 con `"probe":"urgency"`, el método y la ruta pedidos |
| `POST /api/v1/probe` | 200 con `"method":"POST"` |
| Campo `host` de la respuesta | Igual al nombre público. Si difiere, la web respondería 421 y hay que ajustar `PUBLIC_HOST` antes de ENT-04 |
| `GET /healthz` y `DELETE /api/v1/probe` | 404 de API Gateway |
| Dirección del balanceador y de la tarea desde fuera | Sin dirección pública ni conexión |
| Nombre interno equivocado en `InternalServerName` | La integración falla: el certificado se verifica |

5. Retirar `probe` y `network` a la hora acordada, confirmar que no quedan recursos y registrar duración y gasto reales.

Si no se autoriza o falla, la red queda pendiente y el desarrollo sigue en local.

## Imágenes: inventario y escaneo

`infra/plan.json` inventaría las cuatro imágenes propias y la de PostgreSQL, que solo ejecuta el aprovisionamiento. La validación contrasta la base, el puerto y el arranque con cada `Dockerfile`. Los componentes están fijados en los `gradle.lockfile` de cada servicio y en `web/package-lock.json`.

Los repositorios no permiten reemplazar una etiqueta y escanean cada imagen al subirla. Para publicar:

1. Partir de un commit con la verificación completa en verde y construir con `scripts/build-images.sh`.
2. Subir las cuatro imágenes con el commit como etiqueta. Copiar la de PostgreSQL por digest con `docker buildx imagetools create`.
3. Esperar el resultado con `aws ecr describe-image-scan-findings` y escribir el registro de la revisión, fuera del repositorio:

```json
{
  "commit": "COMMIT_DE_40_CARACTERES",
  "images": {"web": {"digest": "sha256:DIGEST", "scan": {"status": "COMPLETE", "critical": 0, "high": 0}}},
  "previous": null,
  "first": true
}
```

4. Ejecutar `python3 infra/validate.py --release ARCHIVO`. Exige las cinco imágenes con digest, escaneos terminados, ningún hallazgo crítico y una decisión explícita (`highAccepted`) si hay hallazgos altos. Desde la segunda revisión exige también la anterior completa y una copia de la base.

Antes de publicar, `python3 infra/validate.py --identity --terms LISTA` busca correos, cuentas, claves, rutas y los términos privados de la lista en los archivos y en el historial. La lista se guarda fuera del repositorio. `infrastructureTest` revisa los metadatos que cada imagen añade a su base.

## ENT-04: publicación

1. Validar con `--phase ENT-04`, su aprobación y `--release`.
2. Crear `foundation` y `network`, esta última con `PublicAccess=disabled`.
3. Crear `services` con los digests del registro. `DesiredCount` vale 0: se crean la base y los secretos, sin servicios en marcha.
4. Ejecutar una vez la tarea `ProvisionTask` en las subredes privadas, con los grupos `TaskGroup` y `ProvisionGroup` y sin dirección pública. Crea los roles y esquemas y se puede repetir. Exigir código de salida 0.
5. Actualizar `services` con `DesiredCount=1` y esperar cuatro servicios estables.
6. Actualizar `network` con `PublicAccess=enabled` y verificar la dirección: certificado, página, consultas, escrituras, dos navegadores con sesiones separadas, sesión conservada tras reemplazar la tarea de Urgencia y servicios internos inaccesibles.

La demo completa depende de las tareas funcionales que aún no están integradas. Hoy Camas rechaza toda petición sin la ejecución de prueba y no hay asignaciones que mostrar.

## Reversión

- **Automática.** Si una revisión nueva no queda sana, ECS vuelve a la última que lo estuvo. No actúa en la primera publicación, porque no hay revisión anterior.
- **Manual.** Aplicar `services` con los digests y los demás parámetros de `previous`. Los repositorios no borran imágenes, así que siguen disponibles.
- **Corte inmediato.** Aplicar `network` con `PublicAccess=disabled`. Cierra la dirección sin tocar los datos.
- **Base.** Volver a una imagen anterior no revierte SQL. Las migraciones deben ser compatibles con la revisión previa y antes de cada actualización se toma una copia manual.

Ensayo previsto en ENT-04, con datos ficticios: publicar la misma revisión con un digest cuya sonda falle, comprobar que ECS recupera la anterior y que la sesión sigue abierta, y registrar el tiempo.

## Restauración de la base

1. Crear `restore` con `SnapshotId`. Levanta una instancia privada distinta sin tocar la actual.
2. Comprobar en ella los tres esquemas, sus historiales de migración y un dato centinela.
3. Solo si es correcta, actualizar `services` con `RestoredDatabaseHost` igual a la salida del mismo nombre. Para volver atrás, vaciar el parámetro.

Las contraseñas de los servicios viajan en la copia. La del administrador también: si el proveedor la rotó después de la copia, hay que restablecerla antes de usar el aprovisionamiento sobre la instancia restaurada. La instancia adicional no está en la estimación y necesita su propia aprobación. El ensayo de restauración se hace antes de dar por buena la publicación.

## Desmontaje

En la fecha de `RetireBy`, o antes si se alcanza el límite:

1. Cerrar la dirección con `PublicAccess=disabled`.
2. Eliminar `probe` o `restore` si existen, y después `services`. La base deja una copia final.
3. Eliminar `network`. El orden es obligatorio: el proveedor no la borra mientras otro conjunto la use.
4. Decidir sobre las copias de la base. Se cobran mientras existan: los datos son ficticios, así que lo normal es borrarlas.
5. Eliminar `foundation`, que borra los repositorios con sus imágenes. Conservarlo hasta comprobar el gasto final, porque contiene las alarmas.
6. Buscar restos por la etiqueta `project=urgency-demo`, además de puntos de conexión, interfaces de red, copias, secretos en espera de borrado, registros, certificado interno y zona DNS.
7. Revisar el gasto a las 24 y 72 horas, y anotarlo en CLP.
