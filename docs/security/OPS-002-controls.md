# OPS-002 · Controles de seguridad de la publicación

Alcance: definición de `infra/` para publicar la demo en una sola máquina, cerrada y reversible (SCN-015). Las pruebas
viven en `qa/tests/infrastructure.py` (tarea Gradle `infrastructureTest`) y usan solo datos sintéticos, sin red, cuenta
ni credenciales del proveedor.

Estado: **D** = comprobado en la definición, con un caso negativo que la altera y debe rechazarse con su motivo exacto;
**L** = además ensayado con contenedores locales o con el proveedor simulado; **P** = pendiente de una cuenta autorizada
(ENT-00 o ENT-04). Un control **D** o **L** no acredita el comportamiento del proveedor.

## Exposición

| ID | Qué | Dónde | Cómo se prueba | Estado |
|---|---|---|---|---|
| E1 | Una sola dirección pública, HTTPS, cerrada y sin máquina por defecto | `demo.json`, `Distribution`, `PublicAccess`, `Power` | valores por defecto y condiciones exactas; se rechaza abrirla por defecto, admitir HTTP o añadir otro nombre | D, P |
| E2 | Solo las rutas previstas | `web/nginx.conf` | con la configuración real, las rutas internas no responden. El proveedor no cobra excedentes por las demás, ver G3 | L |
| E3 | Ningún recurso fuera de los revisados | las dos plantillas | lista cerrada de tipos y de propiedades por tipo, y una sola máquina, distribución, programación y grupo de seguridad | D |
| E4 | La máquina solo admite a CloudFront, en el puerto 8080, sin SSH | `demo.json`, `MachineGroup` | regla exacta; se rechazan otro puerto, una dirección abierta, una clave de acceso u otra interfaz. ENT-00 comprueba que no responde directamente | D, P |
| E5 | Los contenedores no inician conexiones hacia fuera y la máquina solo por HTTPS | `compose.cloud.yaml`, red `edge`; `MachineGroup` | topología resuelta por Compose, opción de la red creada y salida exacta del grupo | D, L, P |
| E6 | La web atiende solo el nombre publicado y el local de la sonda | `compose.cloud.yaml`, arranque de web | con la configuración real de Nginx, el nombre público da 200 y otros tres dan 421; `/healthz` responde a la máquina y da 404 con el nombre público | L, P |
| E7 | Sin registro de visitas | `demo.json`, `Distribution` y `Firewall` | se rechaza activarlo | D |
| E8 | Las respuestas de un visitante no llegan a otro | `demo.json`, reglas de caché | solo se guardan los archivos de `/assets/`; se rechaza guardar lo demás o los errores | D, P |
| E9 | El límite de aperturas de sesión cuenta a cada visitante, aunque envíe una dirección falsa | `nginx.conf`, `compose.cloud.yaml` | con la configuración publicada, una dirección llega al límite aunque cambie el comienzo de `X-Forwarded-For`, y otra no queda afectada. En el arranque local la cabecera no cambia nada, lo comprueba `securityTest` | L, P |
| E10 | La sesión funciona con el nombre publicado y continúa tras una actualización | `compose.cloud.yaml`, origen de Urgencia | el origen local da 403; el publicado abre la sesión con cookie `Secure`; la misma sesión sigue después de actualizar y termina con el reinicio diario | L, P |

## Transporte

| ID | Qué | Dónde | Cómo se prueba | Estado |
|---|---|---|---|---|
| T1 | El tramo entre CloudFront y la máquina es una decisión registrada | `OriginLeg` y `originLeg` de la autorización | sin valor por defecto; se rechazan un parámetro distinto de lo aprobado, otro destino y el modo `private`, que el plan gratuito no admite. En modo `http` va sin cifrar, ver limitaciones | D, P |

## Identidad y secretos

| ID | Qué | Dónde | Cómo se prueba | Estado |
|---|---|---|---|---|
| S1 | Las credenciales se generan en la máquina y no salen de ella | `scripts/runtime.py`, carpeta privada | el ensayo comprueba que ninguna salida las contiene y que el reinicio diario las conserva | L |
| S2 | La máquina solo lee su versión y sus repositorios, y el retiro solo elimina esa máquina | `MachineRole`, `RetirementRole` | cada rol se compara completo; se rechazan comodines, `NotAction`, otra entidad y un rol adicional | D |
| S3 | Los contenedores no alcanzan las credenciales de la máquina | `MachineDefaults` | testigo obligatorio y un solo salto; se rechaza relajarlos | D, P |
| S4 | Mismo endurecimiento que en local | `compose.cloud.yaml` | lista cerrada de diferencias entre las dos topologías que resuelve Compose | L |
| S5 | Sin identidad corporativa ni datos privados en recursos, textos y metadatos | `infra/`, documentos, imágenes | nombres y etiquetas de una lista cerrada. `--identity` recorre archivos, versiones anteriores, rutas, mensajes, autores y nombres en todas las ramas y etiquetas. Se prueba con repositorios sintéticos que la esconden en cada lugar | L |
| S6 | Solo secciones, funciones y tipos revisados en las plantillas | `validate.py` | se rechazan `Transform`, referencias dinámicas, secciones nuevas, `Retain` y nombres repetidos | D |

## Imágenes y reversión

| ID | Qué | Dónde | Cómo se prueba | Estado |
|---|---|---|---|---|
| R1 | Imágenes por digest, etiquetas inmutables y escaneo al subir | `foundation.json`, `demo.json` | patrones y atributos; el inventario coincide con cada `Dockerfile`; se rechaza un digest de ceros | D, P |
| R2 | Solo se aplica lo que está en el registro de imágenes, escaneado y con vuelta atrás | `validate.py`, `release.json` | se rechazan digest distintos de los registrados, escaneos incompletos, hallazgos críticos y hallazgos altos o medios sin decisión | D, P |
| R3 | Vuelta a las imágenes y los datos anteriores | `machine.py`, `publish.py back` | ensayo con una marca en la base: la actualización la conserva y la vuelta recupera lo que había antes. Una versión rota no reemplaza la copia buena | L, P |
| R4 | Restauración comprobable en un contenedor separado y sin red | `machine.py verify` | compara todas las filas de los tres esquemas; se comprueba que nota cada cambio | L, P |
| R5 | Un commit, una imagen | `publish.py push` | se rechaza un árbol con cambios; un commit ya subido conserva su imagen | L, P |
| R6 | Imágenes de la arquitectura de la máquina | `build-images.sh`, `publish.py push` | se comprueba la arquitectura real antes de mover etiquetas y antes de subir | L |
| R7 | Estado compartido que se recupera solo | `urgency-reset.timer`, `urgency-sync.timer` | el reinicio diario vacía la base y conserva las credenciales; la ronda de cinco minutos repara lo que no responde | L, P |

## Gasto y retiro

| ID | Qué | Dónde | Cómo se prueba | Estado |
|---|---|---|---|---|
| G1 | Límite de gasto en CLP por fase, con alarmas | `foundation.json`, `plan.json` | se rechazan un límite mayor, un valor por defecto, una alarma ausente, una fila sin control o una estimación sobre el límite | D, P |
| G2 | ENT-00 y ENT-04 se autorizan por separado | `validate.py --phase` | sin aprobación ambas fallan y una no abre la otra; se rechazan precios y cambios fuera de rango, aprobaciones vencidas y parámetros distintos | D |
| G3 | La dirección no se abre sin el plan gratuito activo. Condición previa: una cuenta fuera del nivel gratuito de AWS | `publish.py eligible`, `publish.py change` | con el proveedor simulado, una cuenta del nivel gratuito detiene la guía en su primer paso; sin plan, con el plan pendiente o con su cancelación programada sigue cerrada. Se rechaza planificar con otro plan | D, L, P |
| G4 | La máquina se elimina en la fecha aprobada sin nadie | `Retirement` y `urgency-sync` | fecha sin valor por defecto; se rechazan detenerla en vez de eliminarla, desactivar la programación u otra fecha. La máquina se apaga también si no puede leer su configuración | D, L, P |
| G5 | Un procesador ocupado no cobra más | `Machine`, créditos `standard` | se rechaza `unlimited` | D |

## Limitaciones conocidas

- En modo `http` el tramo entre CloudFront y la máquina va sin cifrar, con la cookie de sesión incluida. Es una decisión
  registrada para una demo con datos ficticios. El modo `private` cerraría la máquina a Internet, aunque también usa HTTP,
  pero exige el plan Business, de pago, y por eso la validación lo rechaza.
- La lista de direcciones de CloudFront es común a todos sus clientes. Otra distribución podría apuntar a la máquina, y
  entonces Nginx responde 421 porque el nombre no es el publicado.
- Después del retiro, la antigua dirección IP puede pasar a otro cliente. La guía cierra la distribución el mismo día.
- El certificado por defecto del proveedor admite versiones antiguas de TLS y no se puede cambiar sin dominio propio.
- Los contenedores de la red `edge` pueden resolver nombres, que es un camino estrecho hacia fuera.
- No hay usuarios ni contraseñas: cualquiera que conozca la dirección abre su propia sesión anónima. Los controles de
  [SEC-001](SEC-001-controls.md) le impiden leer o cambiar el turno de otra sesión, escribir sin el origen publicado y su
  token, y llegar a las rutas internas. Hoy solo puede crear turnos vacíos. La cola, las asignaciones y el historial aún no
  existen, y su aislamiento se probará al integrarlos.
- Una sola dirección no agota el límite común de aperturas, pero dos o más que insistan a la vez sí pueden. Mientras
  insistan nadie más abre sesiones, y las abiertas siguen funcionando. Las lecturas no tienen límite por dirección.
- Los visitantes que salen por la misma dirección, como los de una oficina, comparten su límite de aperturas.
- El límite por visitante confía en que CloudFront añade la dirección al final de `X-Forwarded-For`. No se ha comprobado
  contra el proveedor: lo hace ENT-00.
- Todo vive en una máquina, una zona y un disco. Solo hay una copia, la anterior a la última actualización.
- No hay vuelta automática a la versión anterior: una versión rota se reintenta hasta que alguien aplica otra.
- PostgreSQL y Docker Compose se descargan de su origen público, fijados por digest y por suma. No pasan por el escaneo.
- Las alarmas de gasto llegan con retraso y no cortan nada.
- El plan gratuito cubre 1 millón de solicitudes y 100 GB al mes. El exceso no se cobra, pero si se mantiene el proveedor
  puede empeorar la entrega. Un tercero podría provocarlo.
- `publish.py eligible` descarta las cuentas que no pueden pedir el plan. Que se conceda solo lo demuestra contratarlo.
- Los documentos del proveedor se contradicen sobre cuándo termina un plan cancelado. ENT-00 lo prueba y la guía sirve en
  los dos casos.
- Las plantillas no se han contrastado con el esquema del proveedor. Los precios, las condiciones del plan gratuito y los
  identificadores de las políticas se consultaron el 17 de diciembre de 2026. La guía separa lo confirmado, con su fuente,
  de los ocho puntos por comprobar.
- `--identity` encuentra patrones y los términos que reciba. Un nombre propio que no esté en la lista no se detecta. Una
  muestra inventada en una versión anterior de las pruebas figura como revisada en `validate.py`.
