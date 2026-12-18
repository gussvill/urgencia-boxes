package dev.urgencia.app

import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpRequest.BodyPublishers
import java.net.http.HttpResponse
import java.time.Duration
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Primary
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping
import tools.jackson.databind.json.JsonMapper

/**
 * The queue, the clock, the import and the evidence over real HTTP in the application, through the session of the
 * public boundary, as the web calls them: the run of a request is the active run of its session, an import opens
 * another run of that session, and the evidence of any run of the session is read from one route. The stores are in
 * memory and share one transaction, as the tables of the database do. The limits are small so that the quota of runs
 * and the size of an import are reached by a short test.
 */
@Tag("queue")
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "spring.autoconfigure.exclude=org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration," +
            "org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration",
        "urgency.limits.runs-per-session=4",
        "urgency.limits.import-body=64KB",
    ],
)
@Import(QueueHttpTest.Wiring::class)
class QueueHttpTest(
    @Value("\${local.server.port}") private val port: Int,
    @Autowired @Qualifier("requestMappingHandlerMapping") private val handlers: RequestMappingHandlerMapping,
) {
    @TestConfiguration(proxyBeanMethods = false)
    class Wiring {
        @Bean
        @Primary
        fun memorySessionStore() = MemorySessionStore()

        @Bean
        fun memoryQueueStore() = QueueScenariosTest.MemoryQueueStore()

        @Bean
        @Primary
        fun memoryQueueRecorder(store: QueueScenariosTest.MemoryQueueStore) = QueueRecorder(store)

        /** The runs are the ones the session store keeps, and a failed transaction rolls back both stores together. */
        @Bean
        @Primary
        fun memoryEventStore(sessions: MemorySessionStore, queue: QueueScenariosTest.MemoryQueueStore): EventStore {
            val directory = object : EventProcessorTest.Directory() {
                override fun active(session: String): RunRef? =
                    sessions.state.runs[session]?.maxByOrNull { it.ordinal }?.let { RunRef(it.runId, it.ordinal) }
            }
            val memory = EventProcessorTest.MemoryStore(directory).also { it.enlist(queue) }
            return object : EventStore by memory {
                override fun <T> transaction(work: () -> T): T = sessions.transaction { memory.transaction(work) }
            }
        }
    }

    /** What a browser holds after opening a session. */
    private data class Session(val cookie: String, val csrf: String, val run: String)

    private val json = JsonMapper()
    private val arrival = """{"event_id":"EV-1","paciente_id":"PAC-1","tipo":"llegada","fecha_hora":"2026-12-16T10:00:00-03:00"}"""
    private var keys = 0

    private fun send(method: String, path: String, body: ByteArray? = null, headers: Map<String, String?> = emptyMap()): HttpResponse<String> =
        HttpClient.newHttpClient().use { client ->
            val request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/api/v1/$path")).timeout(Duration.ofSeconds(20))
                .method(method, body?.let(BodyPublishers::ofByteArray) ?: BodyPublishers.noBody())
            headers.forEach { (name, value) -> value?.let { request.header(name, it) } }
            client.send(request.build(), HttpResponse.BodyHandlers.ofString())
        }

    private fun HttpResponse<String>.text(name: String): String = json.readTree(body()).get(name).asString()

    private fun HttpResponse<String>.document(): Map<*, *> = json.readValue(body(), Map::class.java)

    /** Opens a session as the browser does: a token from the bootstrap, then the session with the origin. */
    private fun open(): Session {
        val token = send("GET", "bootstrap").text("csrfToken")
        val response = send(
            "POST", "sessions", "{}".toByteArray(),
            mapOf("Origin" to ORIGIN, "X-CSRF-Token" to token, "Content-Type" to "application/json"),
        )
        assertEquals(201, response.statusCode())
        val cookie = response.headers().firstValue("Set-Cookie").orElseThrow().substringBefore(';')
        return Session(cookie, response.text("csrfToken"), response.text("runId"))
    }

    /** The status must be one the contract declares for the operation, so that the code and the contract agree. */
    private fun assertDeclared(operation: String, status: Int) {
        assertNotNull(PublicContract.answer(operation, status), "The contract does not declare $status in $operation")
    }

    private fun read(session: Session?, path: String, operation: String, status: Int = 200): HttpResponse<String> {
        val response = send("GET", path, headers = mapOf("Cookie" to session?.cookie))
        assertEquals(status, response.statusCode(), response.body())
        assertDeclared(operation, status)
        return response
    }

    private fun write(
        session: Session?,
        path: String,
        operation: String,
        body: ByteArray,
        type: String,
        status: Int,
        key: String? = "key-${++keys}",
        token: String? = session?.csrf,
    ): HttpResponse<String> {
        val headers = mapOf(
            "Cookie" to session?.cookie, "X-CSRF-Token" to token, "Origin" to ORIGIN, "Idempotency-Key" to key, "Content-Type" to type,
        )
        val response = send("POST", path, body, headers)
        assertEquals(status, response.statusCode(), response.body())
        assertDeclared(operation, status)
        return response
    }

    private fun event(session: Session, status: Int = 200, key: String = "key-${++keys}") =
        write(session, "events", "POST /api/v1/events", arrival.toByteArray(), "application/json", status, key)

    private fun advance(session: Session?, seconds: Long, status: Int = 200, key: String? = "key-${++keys}", token: String? = session?.csrf) =
        write(session, "clock/advance", "POST /api/v1/clock/advance", """{"seconds":$seconds}""".toByteArray(), "application/json", status, key, token)

    private fun import(session: Session?, bytes: ByteArray, status: Int = 202, key: String? = "key-${++keys}") =
        write(session, "imports", "POST /api/v1/imports", bytes, "application/x-ndjson", status, key)

    private fun scenario(session: Session, name: String, status: Int = 201, key: String = "key-${++keys}") =
        write(session, "scenarios", "POST /api/v1/scenarios", """{"scenario":"$name"}""".toByteArray(), "application/json", status, key)

    private fun evidence(session: Session?, runId: String, status: Int = 200) =
        read(session, "runs/$runId/evidence", "GET /api/v1/runs/{runId}/evidence", status)

    @Test
    fun theQueueTheAlertsAndTheClockOfASessionTravelOverHttp() {
        assertEquals("""{"code":"session_required"}""", read(null, "queue", "GET /api/v1/queue", 401).body())
        assertEquals("""{"code":"session_required"}""", read(null, "alerts", "GET /api/v1/alerts", 401).body())
        assertEquals("""{"code":"session_required"}""", advance(null, 60, 401).body())

        val session = open()
        event(session)
        val moved = advance(session, 3600, key = "key-advance")
        val queue = read(session, "queue", "GET /api/v1/queue")
        val alerts = read(session, "alerts", "GET /api/v1/alerts")

        // The arrival moved the clock to ten, and the advance moves it one hour more.
        assertEquals("2026-12-16T11:00:00-03:00", moved.text("now"))
        assertEquals(2, moved.document()["revision"])
        assertEquals("no-store", queue.headers().firstValue("Cache-Control").orElse(null))
        assertEquals("live", queue.text("mode"))
        assertEquals(2, queue.document()["revision"])
        assertEquals(2, alerts.document()["revision"])
        assertEquals(moved.body(), advance(session, 3600, key = "key-advance").body())
        assertEquals("""{"code":"invalid_seconds"}""", advance(session, 0, 422).body())
        assertEquals("""{"code":"csrf_rejected"}""", advance(session, 60, 403, token = null).body())
        assertEquals(2, read(session, "queue", "GET /api/v1/queue").document()["revision"])
    }

    @Test
    fun theBodyOfAnAdvanceHasTheSmallLimitAndTheOneOfAnImportTheLargeOne() {
        val session = open()

        val advance = write(
            session, "clock/advance", "POST /api/v1/clock/advance", ("""{"seconds":60,"p":"""" + "x".repeat(16_384) + """"}""").toByteArray(),
            "application/json", 413,
        )
        val big = import(session, ByteArray(64 * 1024 + 1) { 'a'.code.toByte() }, 413)

        assertEquals("""{"code":"payload_too_large"}""", advance.body())
        assertEquals("""{"code":"payload_too_large"}""", big.body())
        assertEquals(0, read(session, "queue", "GET /api/v1/queue").document()["revision"])
    }

    @Test
    fun anImportOpensAnotherRunOfTheSessionAndEveryRunOfTheSessionKeepsItsEvidence() {
        val session = open()
        val other = open()
        event(session)
        val file = ReplayScenariosTest.syntheticDay()

        val imported = import(session, file, key = "import-key")
        val replay = imported.text("runId")

        assertNotEquals(session.run, replay)
        assertEquals(setOf("runId"), imported.document().keys)
        assertTrue(imported.headers().firstValue("Content-Type").orElse("").startsWith("application/json"))
        // The queue follows the new active run, which is a replay and refuses every new action.
        assertEquals("replay", read(session, "queue", "GET /api/v1/queue").text("mode"))
        assertEquals("""{"code":"replay_read_only"}""", event(session, 409).body())
        assertEquals("""{"code":"replay_read_only"}""", advance(session, 60, 409).body())
        // The evidence is the one of the replay, read through the single route of the session layer.
        val reported = evidence(session, replay).document()
        assertEquals(replay, reported["runId"])
        assertEquals("replay", reported["mode"])
        assertEquals("import", reported["source"])
        assertEquals(16, ((reported["lines"]) as List<*>).size)
        // The previous run of the same session is still readable, and the run of another session is not.
        val previous = evidence(session, session.run).document()
        assertEquals(mapOf("runId" to session.run, "status" to "processing", "mode" to "live", "source" to "scenario"), previous - "revision")
        assertTrue(previous["revision"] is Int)
        assertEquals("""{"code":"run_not_found"}""", evidence(other, replay, 404).body())
        assertEquals("""{"code":"run_not_found"}""", evidence(other, session.run, 404).body())
        assertEquals("""{"code":"session_required"}""", evidence(null, replay, 401).body())
        // The import of the same file under the same key is the same answer and opens nothing.
        assertEquals(imported.body(), import(session, file, key = "import-key").body())
        assertEquals("""{"code":"idempotency_conflict"}""", import(session, ReplayScenariosTest.busyDay(), 409, "import-key").body())
        assertEquals(replay, read(session, "history", "GET /api/v1/history").text("runId"))
    }

    @Test
    fun theKeyOfAnImportIsTheKeyOfEveryActionOfTheSession() {
        val session = open()
        event(session, key = "shared-key")

        assertEquals("""{"code":"idempotency_conflict"}""", import(session, ReplayScenariosTest.syntheticDay(), 409, "shared-key").body())

        val imported = import(session, ReplayScenariosTest.syntheticDay(), key = "import-key")
        assertEquals("""{"code":"idempotency_conflict"}""", event(session, 409, "import-key").body())
        assertEquals(imported.body(), import(session, ReplayScenariosTest.syntheticDay(), key = "import-key").body())
    }

    @Test
    fun anImportThatIsNotAFileOfEventsAnswersItsCodeAndLeavesTheActiveRunAsItWas() {
        val session = open()
        event(session)

        val unreadable = import(session, "not json\n".toByteArray(), 422)
        val noKey = write(session, "imports", "POST /api/v1/imports", ReplayScenariosTest.syntheticDay(), "application/x-ndjson", 400, key = null)
        val wrongType = write(session, "imports", "POST /api/v1/imports", ReplayScenariosTest.syntheticDay(), "application/json", 415)

        assertEquals("""{"code":"invalid_import"}""", unreadable.body())
        assertEquals("""{"code":"idempotency_key_required"}""", noKey.body())
        assertEquals("""{"code":"unsupported_media_type"}""", wrongType.body())
        assertEquals(session.run, read(session, "history", "GET /api/v1/history").text("runId"))
        assertEquals("live", read(session, "queue", "GET /api/v1/queue").text("mode"))
    }

    /** The two rows of the plan's import, with the offset of Santiago, then the same rows with another offset. */
    @Test
    fun anImportWithTheOffsetOfSantiagoIsAcceptedAndAnotherOffsetAnswers422() {
        fun day(offset: String) = listOf(
            """{"event_id":"SYN-O1","paciente_id":"SYN-P901","tipo":"llegada","fecha_hora":"2026-12-16T00:00:00$offset"}""",
            """{"event_id":"SYN-O2","paciente_id":"SYN-P901","tipo":"triage","fecha_hora":"2026-12-16T00:00:00$offset","categoria":3}""",
        ).joinToString("\n", postfix = "\n").toByteArray()
        val session = open()
        event(session)

        val elsewhere = import(session, day("-04:00"), 422)
        assertEquals("""{"code":"invalid_import"}""", elsewhere.body())
        assertEquals(session.run, read(session, "history", "GET /api/v1/history").text("runId"))

        val replay = import(session, day("-03:00")).text("runId")
        assertEquals(replay, read(session, "history", "GET /api/v1/history").text("runId"))
        assertEquals("replay", read(session, "queue", "GET /api/v1/queue").text("mode"))
    }

    @Test
    fun aSessionThatUsedItsQuotaOfRunsCannotImportAnotherAndKeepsWhatItHas() {
        val session = open()
        val runs = (1..3).map { import(session, ReplayScenariosTest.syntheticDay()).text("runId") }

        val refused = import(session, ReplayScenariosTest.syntheticDay(), 429)

        assertEquals("""{"code":"run_quota"}""", refused.body())
        assertEquals(runs.last(), read(session, "history", "GET /api/v1/history").text("runId"))
        runs.forEach { assertEquals("replay", evidence(session, it).text("mode")) }
        assertEquals("live", evidence(session, session.run).text("mode"))
    }

    @Test
    fun theQueueScenarioStartsAtElevenFiveAndTheSaturationOneAtTenFiftyFive() {
        val session = open()

        val started = scenario(session, "queue", key = "scenario-key")
        val queue = read(session, "queue", "GET /api/v1/queue").document()

        assertNotEquals(session.run, started.text("runId"))
        assertEquals(started.text("runId"), queue["runId"])
        assertEquals("2026-12-16T11:05:00-03:00", queue["simulatedAt"])
        assertEquals("live", queue["mode"])
        assertEquals(listOf("PAC-103", "PAC-104", "PAC-101", "PAC-102"), (queue["items"] as List<*>).map { (it as Map<*, *>)["patientId"] })
        assertEquals(started.body(), scenario(session, "queue", key = "scenario-key").body())
        assertEquals("""{"code":"idempotency_conflict"}""", scenario(session, "saturation", 409, "scenario-key").body())

        val saturated = scenario(session, "saturation")
        val alerts = read(session, "alerts", "GET /api/v1/alerts").document()

        assertNotEquals(started.text("runId"), saturated.text("runId"))
        assertEquals(saturated.text("runId"), read(session, "history", "GET /api/v1/history").text("runId"))
        assertEquals(
            listOf("2026-12-16T10:55:00-03:00"),
            (alerts["items"] as List<*>).map { it as Map<*, *> }.filter { it["type"] == "saturation" }.map { it["at"] },
        )
        // The shift goes on from the scenario: the next event and the clock act on its run.
        assertEquals("""{"outcome":"accepted","reason":null}""", event(session).body())
        assertEquals("live", evidence(session, started.text("runId")).text("mode"))
        // A scenario that nobody offers opens nothing; the scenarios of the orders need Asignaciones, absent here.
        assertEquals("""{"code":"scenario_unavailable"}""", scenario(session, "unknown", 422).body())
        assertEquals("""{"code":"assignments_unavailable"}""", scenario(session, "retry", 503).body())
    }

    @Test
    fun theEvidenceOfARunHasOneRouteAndEveryRouteOfTheApplicationIsMappedOnce() {
        val mapped = handlers.handlerMethods.flatMap { (info, handler) ->
            val methods = info.methodsCondition.methods.map { it.name }
            info.pathPatternsCondition?.patternValues.orEmpty().flatMap { path -> methods.map { Triple(it, path, handler.beanType) } }
        }

        val evidence = mapped.filter { it.second == "/api/v1/runs/{runId}/evidence" }

        assertEquals(listOf(Triple("GET", "/api/v1/runs/{runId}/evidence", SessionApi::class.java)), evidence)
        assertEquals(mapped.map { it.first to it.second }.toSet().size, mapped.size)
    }

    private companion object {
        const val ORIGIN = "http://127.0.0.1:8080"
    }
}
