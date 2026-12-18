package dev.urgencia.app

import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.inputStream
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.yaml.snakeyaml.LoaderOptions
import org.yaml.snakeyaml.Yaml
import org.yaml.snakeyaml.constructor.SafeConstructor

/**
 * URG-001 contract fixation (SCN-031): the four separate contracts, the scope of the two cuts, the complete
 * day, the official Camas interface, D1 and D2. Expected values are the ones the specification states
 * (OpenAPI files in the contracts directory) and the arithmetic they imply; the official data files themselves
 * are not in the repository and are never read here.
 */
class OfficialContractTest {
    private val contracts = Path.of(System.getProperty("publicContracts"))
    private val root = contracts.parent
    private val officialSha = "d761bac06bd5575e1243024000c818ae117b76e87e60a0543196bd2ac35a85e7"

    private fun load(name: String): Map<*, *> {
        val yaml = Yaml(SafeConstructor(LoaderOptions().apply { isAllowDuplicateKeys = false }))
        return contracts.resolve("$name.openapi.yaml").inputStream().use { yaml.load<Map<String, Any>>(it) }
    }

    private fun at(node: Any?, vararg keys: String): Any? =
        keys.fold(node) { current, key ->
            requireNotNull((current as? Map<*, *>)?.get(key)) { "Missing '$key' while walking ${keys.joinToString(".")}" }
        }

    private fun text(node: Any?, vararg keys: String): String = at(node, *keys).toString()

    private fun deepKeys(node: Any?, into: MutableSet<String> = mutableSetOf()): Set<String> {
        when (node) {
            is Map<*, *> -> node.forEach { (key, value) -> into.add(key.toString()); deepKeys(value, into) }
            is Iterable<*> -> node.forEach { deepKeys(it, into) }
        }
        return into
    }

    private fun contractText(name: String): String = Files.readString(contracts.resolve("$name.openapi.yaml"))

    private fun flat(value: String): String = value.replace(Regex("\\s+"), " ")

    @Test
    fun scn031_fourContractsExistAsSeparateDocuments() {
        val names = listOf("urgencia", "assignments", "beds", "camas-oficial")
        val titles = names.map { text(load(it), "info", "title") }
        assertEquals(4, titles.toSet().size, titles.toString())
        names.forEach { assertEquals("3.0.3", load(it)["openapi"], it) }
        assertEquals(
            names.sorted(),
            Files.list(contracts).use { stream ->
                stream.map { it.fileName.toString() }.filter { it.endsWith(".openapi.yaml") }
                    .map { it.removeSuffix(".openapi.yaml") }.toList().sorted()
            },
        )
    }

    @Test
    fun officialCamasInterfaceHasExactlyTwoRoutesAndNoPrivatePrefix() {
        val verbs = setOf("get", "post", "put", "patch", "delete")
        val paths = at(load("camas-oficial"), "paths") as Map<*, *>
        assertEquals(setOf("/asignar", "/estado"), paths.keys)
        assertEquals(setOf("post"), (paths["/asignar"] as Map<*, *>).keys.filter { it in verbs }.toSet())
        assertEquals(setOf("get"), (paths["/estado"] as Map<*, *>).keys.filter { it in verbs }.toSet())
        assertFalse(paths.keys.any { it.toString().startsWith("/internal") })
    }

    @Test
    fun officialAssignRequestIsAClosedObjectWithPatientAndKey() {
        val spec = load("camas-oficial")
        val body = at(spec, "paths", "/asignar", "post", "requestBody")
        assertEquals(true, (body as Map<*, *>)["required"])
        val ref = text(body, "content", "application/json", "schema", "\$ref")
        assertEquals("#/components/schemas/SolicitudAsignacion", ref)
        val schema = at(spec, "components", "schemas", "SolicitudAsignacion") as Map<*, *>
        assertEquals(false, schema["additionalProperties"])
        assertEquals(listOf("paciente_id", "clave"), schema["required"])
        assertEquals(setOf("paciente_id", "clave"), (schema["properties"] as Map<*, *>).keys)
    }

    @Test
    fun officialAssignmentAndStatusResponsesAreFixed() {
        val spec = load("camas-oficial")
        assertEquals(
            "#/components/schemas/Asignacion",
            text(spec, "paths", "/asignar", "post", "responses", "200", "content", "application/json", "schema", "\$ref"),
        )
        assertTrue((at(spec, "paths", "/asignar", "post", "responses") as Map<*, *>).keys.containsAll(listOf("200", "503")))
        assertEquals("array", text(spec, "components", "schemas", "EstadoAsignaciones", "type"))
        assertEquals(
            "#/components/schemas/EstadoAsignaciones",
            text(spec, "paths", "/estado", "get", "responses", "200", "content", "application/json", "schema", "\$ref"),
        )
        val asignacion = at(spec, "components", "schemas", "Asignacion") as Map<*, *>
        assertEquals(listOf("paciente_id", "box"), asignacion["required"])
        assertEquals(false, asignacion["additionalProperties"])
    }

    @Test
    fun officialCamasKeepsThreeSecondWaitTwoRetriesAndNoFourthSend() {
        val spec = load("camas-oficial")
        val assign = flat(text(spec, "paths", "/asignar", "post", "description"))
        assertTrue(assign.contains("3 segundos por envío"), assign)
        assertTrue(assign.contains("hasta dos reintentos"), assign)
        assertTrue(assign.contains("Un vencimiento no permite concluir que la asignación no se realizó"), assign)
        val status = flat(text(spec, "paths", "/estado", "get", "description"))
        assertTrue(status.contains("No realizar un cuarto envío"), status)
        assertTrue(status.contains("Un 404 en esta ruta nunca es evidencia de disponibilidad"), status)
    }

    @Test
    fun d2AbsenceInTheStatusListIsNotProofOfCancellation() {
        val status = flat(text(load("camas-oficial"), "paths", "/estado", "get", "description"))
        assertTrue(status.contains("La ausencia en una lectura no descarta una solicitud que aún esté en curso"), status)
        assertTrue(status.contains("Sin coincidencia inequívoca mantener la incertidumbre"), status)
        assertTrue(status.contains("La conciliación sin confirmación nunca autoriza otra clave"), status)
    }

    @Test
    fun officialCamasProfilesAreSelectedByDeploymentNotByHeaders() {
        val spec = load("camas-oficial")
        val scopes = (spec["servers"] as List<*>).map { (it as Map<*, *>)["x-beds-scope"] }
        assertEquals(listOf("isolated", "shared"), scopes)
        val header = at(spec, "components", "parameters", "PrivateRun") as Map<*, *>
        assertEquals("X-Run-Id", header["name"])
        assertEquals(false, header["required"])
        assertEquals("X-Service-Token", text(spec, "components", "securitySchemes", "ServiceToken", "name"))
    }

    @ParameterizedTest(name = "importEvents fixes [{0}]")
    @ValueSource(
        strings = [
            "America/Santiago",
            "YYYY-MM-DDTHH:mm",
            "solo si el desfase es el de America/Santiago en ese instante",
            "Otro desfase responde 422 invalid_import",
            "UTF-8",
            "2097152 bytes",
            "5000 líneas",
            "311 líneas",
            "snapshots.noon",
            "snapshots.final",
            "una sola importación",
            "No adelantar a las 08:14 el aviso histórico de las 08:18",
        ],
    )
    fun importContractFixesTheZonelessAdapterAndTheCompleteDay(fragment: String) {
        val description = flat(text(load("urgencia"), "paths", "/api/v1/imports", "post", "description"))
        assertTrue(description.contains(fragment), "importEvents description lacks '$fragment'")
    }

    @Test
    fun importExampleCanBeReadLineByLineByTheChallengeAdapter() {
        val operation = at(load("urgencia"), "paths", "/api/v1/imports", "post")
        val example = text(operation, "requestBody", "content", "application/x-ndjson", "example")
        val records = example.removeSuffix("\n").lines().mapIndexed { index, line ->
            requireNotNull(JsonlEventAdapter.decode(line)) { "Invalid import example at line ${index + 1}" }
        }
        assertEquals(listOf("llegada", "triage"), records.map { it.event["tipo"] })
        records.forEach {
            assertEquals("2026-12-16T00:00", it.wallTime)
            assertEquals("2026-12-16T00:00:00-03:00", it.event["fecha_hora"])
        }
    }

    @Test
    fun apiEventSchemaKeepsExplicitZoneAndTheAdapterNormalisesBefore() {
        val spec = load("urgencia")
        val event = flat(text(spec, "components", "schemas", "Event", "description"))
        assertTrue(event.contains("zona explícita"), event)
        assertTrue(event.contains("El adaptador normaliza las fechas locales del JSONL"), event)
        val variants = at(spec, "components", "schemas", "Event", "oneOf") as List<*>
        assertEquals(3, variants.size)
        variants.forEach { assertEquals("date-time", text(it, "properties", "fecha_hora", "format")) }
    }

    @Test
    fun noonCutIsInclusiveAndFinalCutIsTheLastRealEntry() {
        val spec = load("urgencia")
        val snapshots = flat(text(spec, "components", "schemas", "ReplaySnapshots", "description"))
        assertTrue(snapshots.contains("Mediodía inclusive y última entrada real, aun si es posterior a las 18:00"), snapshots)
        val official = at(spec, "components", "schemas", "OfficialSnapshots")
        assertEquals(listOf("2026-12-16T12:00:00-03:00"), at(official, "properties", "noon", "properties", "simulatedAt", "enum"))
        assertEquals(listOf("2026-12-16T18:37:00-03:00"), at(official, "properties", "final", "properties", "simulatedAt", "enum"))
    }

    @Test
    fun noonCutCountsAddUpToItsRows() {
        val noon = at(load("urgencia"), "components", "schemas", "OfficialSnapshots", "properties", "noon", "properties")
        fun fixed(key: String) = (at(noon, key, "enum") as List<*>).single() as Int
        assertEquals(161, fixed("rows"))
        assertEquals(fixed("rows"), fixed("accepted") + fixed("duplicates") + fixed("rejected"))
        assertEquals(listOf(152, 5, 4), listOf(fixed("accepted"), fixed("duplicates"), fixed("rejected")))
        assertEquals(25, text(noon, "queue", "minItems").toInt())
        assertEquals(25, text(noon, "queue", "maxItems").toInt())
        assertEquals(4, text(noon, "saturationAlerts", "maxItems").toInt())
    }

    @Test
    fun completeDayCountsAddUpToThe311Lines() {
        val final = at(load("urgencia"), "components", "schemas", "OfficialSnapshots", "properties", "final", "properties")
        fun fixed(key: String) = (at(final, key, "enum") as List<*>).single() as Int
        assertEquals(311, fixed("rows"))
        assertEquals(fixed("rows"), fixed("accepted") + fixed("duplicates") + fixed("rejected"))
        assertEquals(listOf(298, 9, 4), listOf(fixed("accepted"), fixed("duplicates"), fixed("rejected")))
        assertEquals(46, text(final, "queue", "minItems").toInt())
        assertEquals(46, text(final, "queue", "maxItems").toInt())
        assertEquals(11, text(final, "saturationAlerts", "minItems").toInt())
        assertEquals(11, text(final, "saturationAlerts", "maxItems").toInt())
    }

    @Test
    fun scn031_officialDayIsRecognisedByItsFingerprintNotByNameOrSize() {
        val spec = load("urgencia")
        assertTrue(contractText("urgencia").contains(officialSha))
        val sha = at(spec, "components", "schemas", "Evidence", "properties", "inputSha256")
        assertEquals("^[0-9a-f]{64}$", text(sha, "pattern"))
        val description = flat(text(sha, "description"))
        assertTrue(description.contains("SHA-256 de los bytes de entrada JSONL previos a la normalización"), description)
        assertTrue(description.contains("la huella del archivo, no por el nombre ni el tamaño"), description)
    }

    @Test
    fun d1AdvanceClockAcceptsOneToEightySixThousandFourHundredSecondsAndPinsTheSevenThousandTwoHundredCase() {
        val spec = load("urgencia")
        val operation = at(spec, "paths", "/api/v1/clock/advance", "post")
        assertEquals("advanceClock", text(operation, "operationId"))
        val seconds = at(operation, "requestBody", "content", "application/json", "schema", "properties", "seconds")
        assertEquals(1, text(seconds, "minimum").toInt())
        assertEquals(86400, text(seconds, "maximum").toInt())
        assertEquals(7200, text(operation, "requestBody", "content", "application/json", "example", "seconds").toInt())
        val description = flat(text(operation, "description"))
        assertTrue(
            description.contains("En D1 contrastar ambas diferencias de 7200 segundos, con reinicio a las 01:30 y otra llegada a las 02:00"),
            description,
        )
        assertTrue(description.contains("No descontar ni sumar el tiempo real de red"), description)
        assertTrue(description.contains("Limitar el avance a 86400 segundos por acción y 48 horas acumuladas"), description)
    }

    @Test
    fun d2KeepsTheDoubtWhenCapacityRunsOutAfterTheExpiry() {
        val assignments = load("assignments")
        val keys = deepKeys(assignments)
        assertTrue(keys.contains("retenidaTrasVencimiento"), "example of the held operation after the expiry is missing")
        assertTrue(keys.contains("sinCapacidad"), "example of the no-capacity operation is missing")
        val mode = flat(text(assignments, "components", "schemas", "SimulationMode", "description"))
        assertTrue(mode.contains("Sin capacidad se responde sin conceder una reserva"), mode)
        val modes = at(assignments, "components", "schemas", "SimulationMode", "enum") as List<*>
        assertTrue(modes.containsAll(listOf("no_capacity", "lost_reply", "offline", "normal", "success", "fail_twice", "sealed_absent")), modes.toString())
        val simulation = flat(text(assignments, "paths", "/internal/v1/simulation", "post", "description"))
        assertTrue(simulation.contains("no_capacity informa falta de capacidad sin activar una caída"), simulation)
        val raw = flat(contractText("assignments"))
        assertTrue(raw.contains("Solo uncertain requiere mantener el bloqueo por incertidumbre"))
        assertTrue(raw.contains("El estado pending también representa una visita aún sin box por falta de capacidad"))
    }

    @Test
    fun d2NoCapacityCannotClearAnUncertainEarlierAttempt() {
        val spec = load("assignments")
        val operation = at(spec, "paths", "/internal/v1/assignments/{operationId}", "get")
        val examples = at(operation, "responses", "200", "content", "application/json", "examples")
        assertEquals("uncertain", text(examples, "retenidaTrasVencimiento", "value", "resolution"))
        assertEquals("no_capacity", text(examples, "sinCapacidad", "value", "resolution"))

        val rule = flat(text(spec, "components", "schemas", "Resolution", "description"))
        assertTrue(
            rule.contains("no_capacity señala una respuesta sin cupo, insuficiente para descartar un intento incierto anterior."),
            "no_capacity must not exclude a previous reservation whose outcome is unknown",
        )
        assertTrue(
            rule.contains("Si un envío previo sigue incierto, conservar uncertain hasta conciliar."),
            "an earlier uncertain attempt must remain uncertain until reconciliation",
        )
    }

    @Test
    fun recoverableErrorsAndExpiriesNeverGrantAFourthSend() {
        val assignments = load("assignments")
        val request = flat(text(assignments, "paths", "/internal/v1/assignments", "post", "description"))
        assertTrue(request.contains("Cada espera admite hasta 3 segundos"), request)
        assertTrue(request.contains("consumir un intento de un máximo de tres"), request)
        assertTrue(request.contains("tres consumos conservar el bloqueo. Nunca emitir un cuarto intento"), request)
        val reconcile = flat(text(assignments, "paths", "/internal/v1/assignments/{operationId}/reconcile", "post", "description"))
        assertTrue(reconcile.contains("probe_not_due"), reconcile)
        assertTrue(reconcile.contains("Nunca emitir un cuarto intento"), reconcile)
        assertTrue(reconcile.contains("probe_failed"), reconcile)
    }

    @Test
    fun reconciliationDistinguishesConfirmedAbsentWithGuaranteeAndStillUncertain() {
        val reconcile = flat(text(load("assignments"), "paths", "/internal/v1/assignments/{operationId}/reconcile", "post", "description"))
        assertTrue(reconcile.contains("Una reserva confirmada se reconoce una vez"), reconcile)
        assertTrue(reconcile.contains("Una ausencia solo es definitiva con una garantía verificable por clave"), reconcile)
        assertTrue(reconcile.contains("dejan la resolución incierta"), reconcile)
        assertTrue(reconcile.contains("Ninguna conciliación ejecuta un cuarto envío"), reconcile)
    }

    @Test
    fun internalContractsKeepToTheirPrivatePrefix() {
        for (name in listOf("assignments", "beds")) {
            val paths = at(load(name), "paths") as Map<*, *>
            assertTrue(paths.isNotEmpty(), name)
            assertTrue(paths.keys.all { it.toString().startsWith("/internal/") }, "$name: ${paths.keys}")
        }
    }

    @Test
    fun urgenciaContractDoesNotDefineTheOfficialCamasRoutes() {
        val paths = at(load("urgencia"), "paths") as Map<*, *>
        assertFalse(paths.containsKey("/asignar"))
        assertFalse(paths.containsKey("/estado"))
    }

    @Test
    fun urgenciaContractNamesTheOfficialInterfaceItDelegatesTo() {
        val description = flat(text(load("urgencia"), "info", "description"))
        assertTrue(description.contains("Para el desafío usar POST /asignar y GET /estado"), description)
    }

    @Test
    fun scn031_repositoryBaselineKeepsTheWrapperAndTheCoverageThresholds() {
        val wrapper = Files.readString(root.resolve("gradle/wrapper/gradle-wrapper.properties"))
        assertTrue(wrapper.contains("gradle-9.8.2-bin.zip"), wrapper)
        assertTrue(Regex("distributionSha256Sum=[0-9a-f]{64}").containsMatchIn(wrapper), wrapper)
        val build = Files.readString(root.resolve("build.gradle.kts"))
        assertTrue(build.contains("minBound(80, CoverageUnit.LINE)"))
        assertTrue(build.contains("minBound(80, CoverageUnit.BRANCH)"))
        val web = Files.readString(root.resolve("web/vite.config.ts"))
        assertTrue(Regex("thresholds:\\s*\\{\\s*lines:\\s*80,\\s*branches:\\s*80\\s*\\}").containsMatchIn(web), web)
    }

    @Test
    fun moduleEvidenceForUrg001RequiresTheBaseTasksAndTheInputContractSuite() {
        val build = Files.readString(root.resolve("build.gradle.kts"))
        assertTrue(build.contains("includeSuites(\"URG-001\", emptyList(), \"inputContractTest\")"))
        val base = Regex("val base = listOf\\(([^)]*)\\)").find(build)
        val tasks = requireNotNull(base) { "base list missing" }.groupValues[1].split(",").map { it.trim().trim('"') }
        assertEquals(listOf("check", "koverVerify", "koverXmlReport", "webCheck", "webCoverageVerify"), tasks)
        assertTrue(build.contains("register(\"inputContractTest\")"))
    }
}
