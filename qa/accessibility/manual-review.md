# Revisión manual de accesibilidad (QA-002, SCN-039)

axe-core (`accessibilityTest`) encuentra solo una parte de los problemas. El cierre de QA-002 exige además cuatro
revisiones que hace una persona: teclado, lector de pantalla, zoom y un móvil físico. Esta guía dice qué revisar y
cómo dejar cada resultado. Nadie más que quien hizo la revisión llena estos datos: no se copian de una ejecución
automática ni se dan por aprobados sin haberlos visto.

## Dónde las lee el cierre

`plan/fabrica/gates.py`, función `manual_results` (líneas 541-557), llamada solo para QA-002 (línea 1021):

- El registro de cierre de la tarea lleva `manual_checks` con exactamente cuatro claves: `keyboard`,
  `screen_reader`, `zoom` y `physical_mobile`.
- Cada clave apunta a un archivo con `{"path": "evidencia/...", "sha256": "..."}`. La ruta es relativa a la raíz del
  plan, debe empezar por `evidencia/` y no puede ser un enlace simbólico. El sha256 es el del archivo tal como queda.
- Cada archivo es un objeto JSON sin claves repetidas que:
  - repite los campos de vínculo del registro de cierre con el mismo valor y tipo: `project`, `revision`,
    `plan_run_id`, `manifest_sha256`, `control`, `run_id`, `integrated_commit` e `integrated_tree`;
  - lleva `check` igual a su clave y `status` igual a `"passed"`;
  - lleva `checked_at` con zona horaria, no posterior a `done_at` del registro;
  - lleva `reviewer`, `device` y `observed` con texto no vacío. No sirven `false`, `null` ni `none`.

La plantilla `manual-review.template.json` tiene esa forma. Se copia una vez por revisión, por ejemplo como
`evidencia/<cierre de QA-002>/manual-keyboard.json`, y se reemplazan todos los valores entre `<` y `>`.

## Qué revisar

Se revisa la revisión integrada (`integrated_commit`), con `./dev up` y la consola en `http://127.0.0.1:8080`.

1. `keyboard`: abrir un turno, registrar una llegada y un triage, avanzar el reloj, activar la caída, pausar,
   restaurar, conciliar y ejecutar un caso. Todo se hace sin mouse. El foco siempre se ve, sigue el orden de lectura
   y vuelve a su control al cerrar una confirmación con Escape.
2. `screen_reader`: hacer el mismo recorrido con un lector de pantalla, por ejemplo NVDA, VoiceOver u Orca. Anotar
   el lector y su versión. Revisar que se anuncian la vista, los resultados, los errores de un archivo y las alertas.
3. `zoom`: repetir el recorrido con el navegador al 200 % y al 400 % en un ancho de 1280 px. Nada debe quedar tapado
   ni obligar a desplazarse hacia los lados.
4. `physical_mobile`: repetir el recorrido en un teléfono real, no emulado, con el tacto. Anotar el modelo, el
   sistema y el navegador. Para llegar a la consola desde el teléfono basta un túnel local (por ejemplo `adb reverse
   tcp:8080 tcp:8080`), porque el proxy atiende solo `127.0.0.1:8080`.

En `observed` se escribe lo que se vio, con los problemas encontrados y cómo quedaron. Si algo no pasa, la revisión
no se registra como aprobada: se corrige primero y se revisa otra vez.

No se registran datos de pacientes reales. Todos los turnos de la revisión son ficticios.
