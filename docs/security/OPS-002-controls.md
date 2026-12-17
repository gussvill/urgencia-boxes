# OPS-002 · Controles de seguridad de la publicación

Alcance: definición de `infra/` para una publicación privada y reversible (SCN-015). Las pruebas viven en
`qa/tests/infrastructure.py` (tarea Gradle `infrastructureTest`) y usan solo datos sintéticos, sin red, cuenta
ni credenciales del proveedor.

Estado: **D** = comprobado en la definición, con un caso negativo que la altera y debe rechazarse; **L** = además
ensayado con contenedores locales; **P** = pendiente de una cuenta autorizada (ENT-00 o ENT-04). Un control **D** o
**L** no acredita el comportamiento del proveedor.

## Exposición

| ID | Qué | Dónde | Cómo se prueba | Estado |
|---|---|---|---|---|
| E1 | Una sola dirección pública, HTTPS y cerrada por defecto | `network.json`, `Api` y `PublicAccess` | una única HTTP API en todas las plantillas; valor por defecto `disabled`; se rechaza una segunda API, abrirla por defecto o admitir otros orígenes | D, P |
| E2 | Solo las cuatro rutas previstas | `network.json`, rutas | conjunto exacto; se rechaza `$default` | D, P |
| E3 | Ningún recurso con entrada o salida propia a Internet | todas las plantillas | lista cerrada de tipos de recurso y de propiedades por tipo: una puerta de enlace, una dirección fija, una función o una propiedad no revisada hacen fallar la validación | D |
| E4 | Balanceador interno, tareas y base sin dirección pública | `network.json`, `services.json`, `probe.json`, `restore.json` | atributo de cada recurso y caso negativo de cada clase | D, P |
| E5 | Solo los flujos de red revisados, en ambos sentidos | grupos de seguridad | conjunto exacto de origen, destino y puerto para entrada y salida; cada componente queda unido a su propio grupo; se rechazan reglas abiertas y la salida por defecto | D, P |
| E6 | La web atiende solo el nombre publicado | `services.json`, arranque de web | con la configuración real de Nginx, el nombre público da 200 y otros cuatro dan 421; la sonda del balanceador da 200 | L |
| E7 | Límite de frecuencia y registro de acceso sin dirección IP, cookies ni cuerpos | `network.json`, `Stage` | límites acotados y lista cerrada de campos | D |

## Transporte

| ID | Qué | Dónde | Cómo se prueba | Estado |
|---|---|---|---|---|
| T1 | HTTPS verificado entre la dirección pública y el balanceador | `network.json`, `PrivateHttps`, `Listener`, `Integration` | valor por defecto `https`, regla que exige certificado y nombre, y verificación de ese nombre | D, P |
| T2 | TLS con verificación completa hacia la base | `services.json` | contra un servidor que solo acepta TLS, todas las conexiones de los tres servicios figuran cifradas | L, P |

## Identidad y secretos

| ID | Qué | Dónde | Cómo se prueba | Estado |
|---|---|---|---|---|
| S1 | Ninguna credencial escrita: las genera el proveedor | `services.json` | se rechaza un valor fijo en un secreto, en la base o en una variable | D |
| S2 | Cada tarea lee solo sus secretos y su repositorio | roles de ejecución | los secretos permitidos por el rol son exactamente los que usa la tarea; solo las tareas pueden asumir el rol | D |
| S3 | Los procesos no tienen permisos en la cuenta ni consola remota | tareas y servicios | ausencia de rol de aplicación y de ejecución remota | D |
| S4 | El aprovisionamiento funciona sin superusuario y se puede repetir | `services.json`, `ProvisionTaskDefinition` | dos ejecuciones seguidas y propietario de cada esquema; ninguna salida contiene una credencial | L |
| S5 | Sin identidad corporativa ni datos privados en recursos, textos y metadatos | `infra/`, documentos, imágenes | nombres y etiquetas de una lista cerrada; búsqueda de correos, cuentas, claves, rutas, dominios y razones sociales. El historial y los términos privados se revisan con `--identity` antes de publicar | L |

## Imágenes, reversión y gasto

| ID | Qué | Dónde | Cómo se prueba | Estado |
|---|---|---|---|---|
| R1 | Imágenes por digest, etiquetas inmutables y escaneo al subir | `foundation.json`, `services.json` | patrón de los parámetros y atributos de cada repositorio; el inventario coincide con cada `Dockerfile` | D, P |
| R2 | Sin revisión publicable con escaneo incompleto, hallazgos críticos o sin vuelta atrás | `validate.py --release` | once registros alterados deben rechazarse | D, P |
| R3 | Vuelta automática a la última revisión sana | servicios | atributo de cada servicio; el comportamiento se ensaya en ENT-04 | D, P |
| R4 | Copias diarias, copia final y restauración en una instancia separada | `services.json`, `restore.json` | atributos de la base; el ensayo se hace en ENT-04 | D, P |
| R5 | Contenedores sin privilegios, con raíz de solo lectura y sin capacidades | tareas | atributos de cada contenedor y arranque real con ellos. La única excepción es el contenedor inicial que prepara los temporales y termina | L |
| G1 | Límite de gasto en CLP, con alarmas y tope en la plantilla | `foundation.json`, `plan.json` | las cantidades y la clase de la base se contrastan con las plantillas; se rechaza un tope mayor, una alarma ausente o una estimación sobre el límite | D, P |
| G2 | ENT-00 y ENT-04 se autorizan por separado | `validate.py --phase` | sin aprobación ambas fallan; la aprobación de una no abre la otra; se rechazan precios sin confirmar, límites insuficientes y retiros tardíos | D |

## Limitaciones conocidas

- Los tramos del balanceador a web y entre servicios usan HTTP dentro de la red privada.
- En la nube las credenciales llegan como variables del proceso. En local llegan como archivos.
- La regla E6 supone que API Gateway conserva el nombre público en `Host`. Solo ENT-00 puede confirmarlo.
- Las plantillas no se han contrastado con el esquema del proveedor. Los nombres de propiedades se comparan con una
  lista propia; un valor no admitido se detectaría al crear la revisión de cambios o al aplicarla.
- Los puntos de conexión privados están en una sola zona para reducir el costo. Si esa zona falla, no se pueden
  iniciar tareas nuevas.
- Las credenciales entre servicios se entregan a cada tarea, pero exigirlas corresponde a la tarea de sesiones y
  credenciales.
