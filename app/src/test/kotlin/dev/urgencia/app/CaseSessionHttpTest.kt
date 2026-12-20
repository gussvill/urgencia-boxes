package dev.urgencia.app

import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpRequest.BodyPublishers
import java.net.http.HttpResponse
import java.time.Clock
import java.time.Duration
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Primary
import tools.jackson.databind.json.JsonMapper

/**
 * The cases over real HTTP in the application, through the session of the public boundary, as the console calls them:
 * the turn of a case belongs to the session that asked for it, and no other session can read its evidence or move its
 * active turn. The stores are in memory and Asignaciones is a double that remembers what it was told.
 */
@Tag("session")
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "spring.autoconfigure.exclude=org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration," +
            "org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration",
        "urgency.limits.runs-per-session=4",
    ],
)
@Import(CaseSessionHttpTest.Wiring::class)
class CaseSessionHttpTest(
    @Value("\${local.server.port}") private val port: Int,
    @Autowired private val assignments: OrderScenariosTest.FakeAssignments,
) {
    @TestConfiguration(proxyBeanMethods = false)
    class Wiring {
        @Bean
        @Primary
        fun memorySessionStore() = MemorySessionStore()

        @Bean
        fun memoryQueueStore() = QueueScenariosTest.MemoryQueueStore()

        @Bean
        fun memoryOrderStore() = MemoryOrderStore()

        @Bean
        @Primary
        fun fakeAssignments() = OrderScenariosTest.FakeAssignments()

        @Bean
        @Primary
        fun memoryCaseRecorder() = CaseRecorder(MemoryCaseStore())

        @Bean
        @Primary
        fun memoryQueueRecorder(store: QueueScenariosTest.MemoryQueueStore, orders: MemoryOrderStore) = QueueRecorder(store, orders)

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

        @Bean
        @Primary
        fun memoryOrderService(
            store: EventStore,
            queue: QueueRecorder,
            orders: MemoryOrderStore,
            assignments: OrderScenariosTest.FakeAssignments,
            clock: Clock,
            cases: CaseRecorder,
        ) = OrderService(store, queue, orders, assignments, clock, cases)
    }

    /** What a browser holds after opening a session. */
    private data class Session(val cookie: String, val csrf: String, val run: String)

    private val json = JsonMapper()
    private var keys = 0

    private fun send(method: String, path: String, body: ByteArray? = null, headers: Map<String, String?> = emptyMap()): HttpResponse<String> =
        HttpClient.newHttpClient().use { client ->
            val address = "http://127.0.0.1:" + port + "/api/v1/" + path
            val request = HttpRequest.newBuilder(URI.create(address)).timeout(Duration.ofSeconds(20))
                .method(method, body?.let(BodyPublishers::ofByteArray) ?: BodyPublishers.noBody())
            headers.forEach { (name, value) -> value?.let { request.header(name, it) } }
            client.send(request.build(), HttpResponse.BodyHandlers.ofString())
        }

    private fun HttpResponse<String>.document(): Map<*, *> = json.readValue(body(), Map::class.java)

    private fun HttpResponse<String>.text(name: String): String = document()[name] as String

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

    private fun evidenceOf(session: Session?, run: String, status: Int = 200): HttpResponse<String> {
        val route = "runs/" + run + "/evidence"
        val response = send("GET", route, headers = mapOf("Cookie" to session?.cookie))
        assertEquals(status, response.statusCode(), response.body())
        assertDeclared("GET /api/v1/runs/{runId}/evidence", status)
        return response
    }

    private fun activeRun(session: Session): String {
        val response = send("GET", "queue", headers = mapOf("Cookie" to session.cookie))
        assertEquals(200, response.statusCode(), response.body())
        return response.text("runId")
    }

    private fun runCase(
        session: Session?,
        name: String,
        status: Int,
        key: String? = "case-key-${++keys}",
        token: String? = session?.csrf,
        type: String = "application/json",
        body: String = "{}",
    ): HttpResponse<String> {
        val headers = mapOf(
            "Cookie" to session?.cookie, "X-CSRF-Token" to token, "Origin" to ORIGIN, "Idempotency-Key" to key, "Content-Type" to type,
        )
        val route = "cases/" + name
        val response = send("POST", route, body.toByteArray(), headers)
        assertEquals(status, response.statusCode(), response.body())
        assertDeclared("POST /api/v1/cases/{caseId}", status)
        return response
    }

    private fun code(response: HttpResponse<String>): Any? = response.document()["code"]

    @Test
    fun theRouteOfACaseAnswersEveryRefusalOfTheContractAndOpensNothingWhenItRefuses() {
        assertEquals("session_required", code(runCase(null, "CA1", 401)))

        val session = open()
        assertEquals("csrf_rejected", code(runCase(session, "CA1", 403, token = null)))
        assertEquals("idempotency_key_required", code(runCase(session, "CA1", 400, key = null)))
        assertEquals("unsupported_media_type", code(runCase(session, "CA1", 415, type = "text/plain")))
        assertEquals("malformed_body", code(runCase(session, "CA1", 400, body = "{")))
        assertEquals("invalid_request", code(runCase(session, "CA1", 422, body = "{\"runId\":\"run-1\"}")))
        assertEquals("not_found", code(runCase(session, "CA9", 404)))

        assertEquals(session.run, activeRun(session), "a refused request opens no turn")
    }

    @Test
    fun theTurnOfACaseIsTheActiveOneOfTheSessionAndItsEvidenceHasTheSourceOfTheCase() {
        val session = open()
        val started = runCase(session, "CA1", 202, key = "case-one")
        val run = started.text("runId")

        assertNotEquals(session.run, run)
        assertEquals(run, activeRun(session))
        assertEquals(started.body(), runCase(session, "CA1", 202, key = "case-one").body(), "a retry is answered from its record")
        assertEquals("idempotency_conflict", code(runCase(session, "CA2", 409, key = "case-one")))
        assertEquals(run, activeRun(session), "a retry opens no other turn")

        val evidence = evidenceOf(session, run).document()
        assertEquals(listOf(run, "passed", "case", "CA1", "live"), listOf(evidence["runId"], evidence["status"], evidence["source"], evidence["caseId"], evidence["mode"]))
        assertNull(ContractSchema.fault("Evidence", evidence))
        assertEquals(run, (evidence["queue"] as Map<*, *>)["runId"])
        assertEquals("processing", evidenceOf(session, session.run).document()["status"], "the turn the session had keeps no case")
    }

    @Test
    fun aCaseThatOrdersABoxIsNotAcceptedWhileCamasDoesNotConfirmItsModeAndTheSameKeyAcceptsItAfterwards() {
        val session = open()
        assignments.reachable = false
        try {
            val refused = runCase(session, "CA5", 503, key = "case-five")
            assertEquals("assignments_unavailable", code(refused))
            val opened = activeRun(session)
            assertNotEquals(session.run, opened, "the refused request left the turn of the case open")

            assignments.reachable = true
            val accepted = runCase(session, "CA5", 202, key = "case-five")

            assertEquals(opened, accepted.text("runId"), "the same key answers the turn that it opened")
            assertEquals(opened, activeRun(session), "and opens no other")
            val evidence = evidenceOf(session, opened).document()
            assertEquals(listOf("CA5", "processing"), listOf(evidence["caseId"], evidence["status"]), "the order is placed and has no end yet")
        } finally {
            assignments.reachable = true
        }
    }

    @Test
    fun anotherSessionCannotReadTheEvidenceOfACaseNorMoveItsTurn() {
        val first = open()
        val second = open()
        val ofFirst = runCase(first, "CA3", 202).text("runId")

        assertEquals("run_not_found", code(evidenceOf(second, ofFirst, 404)))
        val ofSecond = runCase(second, "CA4", 202).text("runId")

        assertNotEquals(ofFirst, ofSecond)
        assertEquals(ofFirst, activeRun(first), "the turn of the first session is still its own")
        assertEquals(ofSecond, activeRun(second))
        assertEquals("CA3", evidenceOf(first, ofFirst).document()["caseId"])
        assertEquals("CA4", evidenceOf(second, ofSecond).document()["caseId"])
        assertEquals("run_not_found", code(evidenceOf(first, ofSecond, 404)))
    }

    @Test
    fun aSessionThatUsedItsTurnsGetsTheQuotaRefusalAndKeepsTheLastOne() {
        val session = open()
        runCase(session, "CA1", 202)
        runCase(session, "CA2", 202)
        val last = runCase(session, "CA3", 202).text("runId")

        assertEquals("run_quota", code(runCase(session, "CA4", 429)))
        assertEquals(last, activeRun(session))
    }

    private companion object {
        const val ORIGIN = "http://127.0.0.1:8080"
    }
}
