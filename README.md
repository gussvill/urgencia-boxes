# Urgencia y asignación de boxes

La primera revisión permite compilar y arrancar tres servicios independientes, comprobar sus rutas de salud y probar un formulario React con un identificador ficticio como `DEMO-0001`. Los cuatro documentos OpenAPI de `contracts/` describen las interfaces previstas. La cola de atención, la asignación de boxes y la simulación de fallos siguen pendientes.

## Verificación local

Se probó con JDK 21, Gradle 9.8.2 mediante el Wrapper, Node.js 26.15 y npm 12.2. La primera instalación necesita acceso a los registros de dependencias. Ejecuta desde la raíz del repositorio.

```sh
./gradlew clean check assemble webCheck moduleEvidence --task-id=URG-001
```

Gradle compila Kotlin, ejecuta JUnit y las pruebas HTTP con puertos efímeros. El control web instala las versiones de `package-lock.json`, ejecuta Vitest, ESLint y TypeScript estricto y construye la aplicación con Vite. Los mínimos de líneas y ramas son del 80 % por capa. Los informes se generan en `build/reports/kover/report.xml` y `web/coverage/coverage-summary.json`.

El catálogo de verificación acumula las pruebas de cada tarea y sus dependencias. Solo la primera selección tiene sus tareas Gradle disponibles en esta base. Pedir una selección desconocida o una prueba aún sin implementar detiene la compilación. El registro de tareas requeridas en `runs/` sirve para diagnóstico local. La aceptación del desafío requiere pruebas adicionales.

## Arranque de desarrollo

Usa una terminal por servicio. Cada proceso escucha en la interfaz local y expone `GET /actuator/health`.

| Proceso | Comando | Puerto |
| --- | --- | --- |
| Urgencia | `./gradlew :app:bootRun` | 8080 |
| Simulador de camas | `./gradlew :beds:bootRun` | 8081 |
| Asignaciones | `./gradlew :assignments:bootRun` | 8082 |

```sh
curl --fail http://127.0.0.1:8080/actuator/health
curl --fail http://127.0.0.1:8081/actuator/health
curl --fail http://127.0.0.1:8082/actuator/health
cd web && npm ci && npm run dev
```

El formulario local usa datos ficticios. Evita ingresar datos personales.

## Decisiones y uso de IA

Kotlin y Spring Boot separan los procesos para poder ensayar fallos de camas de forma independiente. La consola utiliza React y TypeScript estricto. El adaptador inicial conserva el desplazamiento horario explícito y rechaza fechas imposibles. La interpretación de horas locales queda para la validación del contrato de entrada.

Se usó Codex para preparar la estructura, las pruebas y la documentación. La verificación de esta etapa cubre el arranque HTTP, ejemplos de contratos OpenAPI, fechas con zona horaria y validación del formulario. Todavía faltan las pruebas funcionales con los eventos del desafío.
