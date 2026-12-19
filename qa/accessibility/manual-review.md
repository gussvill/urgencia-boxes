# Revisión manual de accesibilidad (SCN-039)

axe-core (`accessibilityTest`) encuentra solo una parte de los problemas. Esta guía dice qué más conviene revisar a mano:
teclado, lector de pantalla, zoom y un móvil físico. La entrega no la exige y nadie la ha completado, así que ningún
resultado de este repositorio la da por hecha.

## Qué revisar

Se revisa el commit que se va a entregar, con `./dev up` y la consola en `http://127.0.0.1:8080`.

El recorrido de cada revisión va desde abrir el turno hasta la conciliación: abrir un turno, registrar una llegada y
un triage, corregir un error de un formulario, avanzar el reloj, activar la caída, pausar, restaurar, conciliar y
ejecutar un caso. Para una cola extensa sirve la reproducción del día oficial en su corte del mediodía.

1. `keyboard` (A1 del plan de pruebas): el recorrido sin ratón. Recorrer los controles con Tab y con Mayús+Tab: el
   orden es lógico y el foco siempre se ve. Abrir y cerrar cada diálogo, con Escape y con su botón: el foco vuelve al
   control que lo abrió. Mientras la cola se actualiza, por ejemplo al avanzar el reloj o al registrar un evento desde
   otra pestaña del mismo turno, el foco se queda en su control.
2. `screen_reader` (A2): el recorrido con un lector de pantalla, por ejemplo NVDA, VoiceOver u Orca. Anotar el lector
   y su versión. Se reconocen los nombres de los campos, los encabezados, las filas, las categorías y la vista; cada
   error se anuncia asociado a su campo, y los cambios de estado se dicen en texto. Cada aviso se anuncia una sola
   vez, y el reloj no interrumpe la lectura cada segundo. Revisar también la cola, las alertas y la recuperación sin
   distinguir colores, por ejemplo con el filtro de escala de grises del sistema: la categoría, el atraso y el estado
   se entienden por su texto.
3. `zoom` (A3): el recorrido con el navegador al 200 % y al 400 % en un ancho de 1280 px. Nada queda tapado y la página
   completa no se desplaza hacia los lados. En la cola extensa se ven la prioridad, el atraso y el siguiente paso.
4. `physical_mobile` (A3): el recorrido en un teléfono real, no emulado, con el tacto. Anotar el modelo, el sistema y
   el navegador. Girar el teléfono entre vertical y horizontal con un borrador a medio escribir, y abrir el teclado
   virtual durante la edición: las acciones no se solapan y el borrador no se pierde. En la cola extensa se ven la
   prioridad, el atraso y el siguiente paso sin desplazar la página hacia los lados.

El proxy atiende solo el nombre `127.0.0.1:8080`, así que el teléfono llega a la consola por un túnel que la abre en
`http://127.0.0.1:8080` del propio teléfono:

- Android, por USB: `adb reverse tcp:8080 tcp:8080` en el equipo, y la consola en el navegador del teléfono.
- iPhone: un cliente SSH del teléfono que reenvíe un puerto local, conectado por la red local al equipo que corre
  `./dev up`, con el equivalente de `ssh -L 8080:127.0.0.1:8080 <usuario>@<dirección del equipo>`. Con el túnel
  abierto, la consola se abre en Safari en `http://127.0.0.1:8080`. iOS suspende las aplicaciones que no están a la
  vista, así que el cliente debe mantener el túnel abierto en segundo plano; si se corta, se vuelve a abrir y se
  recarga la página. No sirve abrir la dirección del equipo en la red: el proxy rechaza otro nombre.

Se anota el commit, la fecha, el equipo, el navegador, lo que se vio y cómo quedó cada problema. Si algo no pasa, se corrige
primero y se revisa otra vez.

No se registran datos de pacientes reales. Todos los turnos de la revisión son ficticios.
