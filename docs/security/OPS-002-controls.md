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
| E6 | La web atiende solo el nombre publicado y los dos de las sondas de salud: `127.0.0.1:8080` y las direcciones de la subred privada en el puerto 8080 | `services.json`, arranque de web y `PublicHost` | con la configuración real de Nginx, el nombre público da 200 y otros cuatro dan 421; la sonda del balanceador da 200. Con otro nombre en `PublicHost`, solo se atiende ese. Se rechaza un valor por defecto o un patrón abiertos | L, P |
| E7 | Registro de acceso sin dirección IP, cookies ni cuerpos | `network.json`, `Stage` | lista cerrada de campos | D |
| E8 | Límite de frecuencia propio en cada ruta pública | `network.json`, `Stage`; `plan.json`, `traffic` | los límites de la plantilla son los del plan; se rechaza subirlos, quitar los de una ruta o un valor general mayor | D, P |
| E9 | El destino de ENT-00 no repite texto peligroso | `probe.json` | solo repite nombre, ruta y esquema con caracteres seguros; comillas y etiquetas dan `unexpected` y la respuesta sigue siendo un JSON válido | L |

## Transporte

| ID | Qué | Dónde | Cómo se prueba | Estado |
|---|---|---|---|---|
| T1 | HTTPS verificado entre la dirección pública y el balanceador | `network.json`, `PrivateHttps`, `Listener`, `Integration` | valor por defecto `https`, regla que exige certificado y nombre, y verificación de ese nombre | D, P |
| T2 | TLS con verificación completa hacia la base | `services.json`, `restore.json` | se exige `verify-full` con la raíz indicada en los tres servicios y en las tareas de un solo uso; se rechazan `require`, `prefer`, `verify-ca`, `disable`, la falta de la raíz y los parámetros añadidos a la dirección. Contra un servidor que solo acepta TLS, todas las conexiones de los tres servicios figuran cifradas | D, L, P |

## Identidad y secretos

| ID | Qué | Dónde | Cómo se prueba | Estado |
|---|---|---|---|---|
| S1 | Ninguna credencial escrita: las genera el proveedor | `services.json` | se rechaza un valor fijo en un secreto o en la base. Las variables en claro salen de una lista cerrada, con su valor esperado: un nombre nuevo, una dirección con credenciales o una orden de arranque distinta hacen fallar la validación | D |
| S2 | Cada tarea lee solo sus secretos y su repositorio | roles de ejecución | acciones y recursos exactos, sin importar cómo se escriban; se rechazan listas con comodín, `NotAction`, `NotResource` y comodines dentro de `Fn::Sub` o `Fn::Join`; solo las tareas pueden asumir el rol | D |
| S3 | Los procesos no tienen permisos en la cuenta ni consola remota | tareas y servicios | ausencia de rol de aplicación y de ejecución remota | D |
| S4 | El aprovisionamiento funciona sin superusuario y se puede repetir | `services.json`, `ProvisionTaskDefinition` | dos ejecuciones seguidas y propietario de cada esquema; ninguna salida contiene una credencial | L |
| S5 | Sin identidad corporativa ni datos privados en recursos, textos y metadatos | `infra/`, documentos, imágenes | nombres y etiquetas de una lista cerrada; búsqueda de correos, cuentas, claves, rutas, dominios y razones sociales, sin distinguir mayúsculas y comparando el dominio completo. `--identity` añade los términos privados, las versiones anteriores de cada archivo, sus rutas y los mensajes y autores del historial. Se prueba con un repositorio sintético que contiene un archivo ya borrado | L |
| S6 | Solo secciones, funciones y tipos revisados en las plantillas | `validate.py` | se rechazan `Transform`, `Fn::Transform`, referencias dinámicas, secciones nuevas, puntos de conexión a otros servicios, `Retain` y una copia como origen de la base fuera de `restore.json` | D |

## Imágenes, reversión y gasto

| ID | Qué | Dónde | Cómo se prueba | Estado |
|---|---|---|---|---|
| R1 | Imágenes por digest, etiquetas inmutables y escaneo al subir | `foundation.json`, `services.json` | patrón de los parámetros, repositorio propio exacto y atributos de cada repositorio; el inventario coincide con cada `Dockerfile` y un arranque con otra forma falla | D, P |
| R2 | Sin revisión publicable con escaneo incompleto, hallazgos críticos, hallazgos altos o medios sin decisión, otra plataforma o sin vuelta atrás | `validate.py --release` | registros alterados y con tipos incorrectos, que deben rechazarse con un mensaje | D, P |
| R3 | Vuelta automática a la última revisión sana | servicios | atributo de cada servicio; el comportamiento se ensaya en ENT-04 | D, P |
| R4 | Copias diarias, copia final y restauración comprobable en una instancia separada, sin abrir otro acceso | `services.json`, `restore.json` | atributos de la base. La tarea de comprobación se ensaya en local: marca, compara y falla si cambia el historial. La copia y la restauración del proveedor se prueban en ENT-04 | D, L, P |
| R5 | Contenedores sin privilegios, con raíz de solo lectura y sin capacidades | tareas | atributos de cada contenedor y arranque real con ellos. La única excepción es el contenedor inicial que prepara los temporales y termina | L |
| R6 | Imágenes para publicar en una plataforma fija | `scripts/build-images.sh`, tareas | con la variable, cada construcción pide `linux/amd64`; sin ella, el arranque local no cambia. Se rechaza otra arquitectura en las tareas | D |
| G1 | Límite de gasto en CLP por fase, con alarmas y tope en la plantilla | `foundation.json`, `plan.json` | las cantidades y la clase de la base se contrastan con las plantillas; se rechaza un presupuesto mayor que el límite de su fase, un valor por defecto, una alarma ausente o una estimación sobre el límite | D, P |
| G3 | El peor caso de la dirección pública cabe en el límite de la fase | `plan.json`, `validate.py` | todas las rutas en su límite durante toda la fase; se rechaza un tráfico o un tamaño de respuesta que lo superen. Los archivos de la web se miden en el ensayo | D, L, P |
| G2 | ENT-00 y ENT-04 se autorizan por separado | `validate.py --phase` | sin aprobación ambas fallan; la aprobación de una no abre la otra; se rechazan precios que no sean números positivos, límites insuficientes, aprobaciones vencidas, retiros tardíos y parámetros distintos de lo aprobado | D |

## Limitaciones conocidas

- Los tramos del balanceador a web y entre servicios usan HTTP dentro de la red privada.
- En la nube las credenciales llegan como variables del proceso. En local llegan como archivos.
- No se sabe qué nombre entrega API Gateway en `Host`. ENT-00 lo registra y `PublicHost` se ajusta antes de ENT-04.
- La dirección pública no tiene cortafuegos de aplicación (WAF) ni autorización en sus rutas. Los límites de frecuencia
  son aproximados y compartidos: quien abuse de la dirección puede dejar sin servicio a los demás visitantes.
- Las alarmas de gasto llegan con retraso y no ejecutan acciones. No hay corte automático por presupuesto.
- El peor caso de G3 supone que las solicitudes rechazadas no se cobran y que cada respuesta de la API ocupa 64 KB.
- La comprobación de una copia compara esquemas, historiales de migración y una marca, no las filas de las tablas.
- `--identity` encuentra patrones y los términos que reciba. Un nombre propio que no esté en la lista no se detecta. Una
  muestra inventada en una versión anterior de las pruebas figura como revisada en `validate.py`.
- Las plantillas no se han contrastado con el esquema del proveedor. Los nombres de propiedades se comparan con una
  lista propia; un valor no admitido se detectaría al crear la revisión de cambios o al aplicarla.
- Las tareas, la base y los puntos de conexión privados están en una sola zona para reducir el costo. Si esa zona
  falla, la demo deja de funcionar.
- Las credenciales entre servicios se entregan a cada tarea, pero exigirlas corresponde a la tarea de sesiones y
  credenciales.
