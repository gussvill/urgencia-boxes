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
import org.junit.jupiter.api.Assertions.assertTrue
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
 * The orders over real HTTP in the application, through the session of the public boundary, as the web calls them:
 * the run of an order is the active run of the session that asks, and its key is a key of that session. The stores
 * are in memory and Asignaciones is a double that remembers what it was told.
 */
@Tag("assignment")
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "spring.autoconfigure.exclude=org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration," +
            "org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration",
        "urgency.limits.runs-per-session=4",
    ],
)
@Import(OrdersHttpTest.Wiring::class)
class OrdersHttpTest(
    @Value("\${local.server.port}") private val port: Int,
    @Autowired private val service: OrderService,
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
        ) = OrderService(store, queue, orders, assignments, clock)
    }

    /** What a browser holds after opening a session. */
    private data class Session(val cookie: String, val csrf: String, val run: String)

    private val json = JsonMapper()
    private var keys = 0

    private fun send(method: String, path: String, body: ByteArray? = null, headers: Map<String, String?> = emptyMap()): HttpResponse<String> =
        HttpClient.newHttpClient().use { client ->
            val request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/api/v1/$path")).timeout(Duration.ofSeconds(20))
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

    private fun read(session: Session?, path: String, operation: String, status: Int = 200): HttpResponse<String> {
        val response = send("GET", path, headers = mapOf("Cookie" to session?.cookie))
        assertEquals(status, response.statusCode(), response.body())
        assertDeclared(operation, status)
        return response
    }

    private fun write(
        session: Session?,
        path: String,
        body: String,
        status: Int,
        key: String? = "key-${++keys}",
        token: String? = session?.csrf,
        type: String = "application/json",
    ): HttpResponse<String> {
        val headers = mapOf(
            "Cookie" to session?.cookie, "X-CSRF-Token" to token, "Origin" to ORIGIN, "Idempotency-Key" to key, "Content-Type" to type,
        )
        val response = send("POST", path, body.toByteArray(), headers)
        assertEquals(status, response.statusCode(), response.body())
        assertDeclared("POST /api/v1/$path", status)
        return response
    }

    /** Starts the queue scenario, whose first visit can be ordered at once, and returns its run. */
    private fun queueScenario(session: Session): String = write(session, "scenarios", "{\"scenario\":\"queue\"}", 201).text("runId")

    private fun queue(session: Session): Map<*, *> = read(session, "queue", "GET /api/v1/queue").document()

    private fun dispatch(session: Session?, run: String, revision: Any?, status: Int, key: String? = "key-${++keys}", token: String? = session?.csrf) =
        write(session, "dispatches", "{\"expectedRunId\":\"$run\",\"expectedRevision\":$revision}", status, key, token)

    private fun order(session: Session?, operation: String, status: Int = 200) =
        read(session, "dispatches/$operation", "GET /api/v1/dispatches/{operationId}", status)

    private fun code(response: HttpResponse<String>): Any? = response.document()["code"]

    @Test
    fun theOrderOfASessionTravelsOverHttpAndReachesAsignacionesWithTheRunOfTheSession() {
        assertEquals("session_required", code(dispatch(null, "run-x", 0, 401)))
        assertEquals("session_required", code(order(null, "op-1", 401)))

        val session = open()
        val run = queueScenario(session)
        val seen = queue(session)
        assertEquals(run, seen["runId"])
        val first = seen["nextEligibleVisitId"]
        assertNotNull(first)
        assertEquals("csrf_rejected", code(dispatch(session, run, seen["revision"], 403, token = null)))

        val accepted = dispatch(session, run, seen["revision"], 202, key = "dispatch-key")
        val operation = accepted.text("operationId")
        assertEquals(accepted.body(), dispatch(session, run, seen["revision"], 202, key = "dispatch-key").body())
        assertEquals("stale_dispatch", code(dispatch(session, run, seen["revision"], 409)))
        assertEquals("transport_pending", order(session, operation).text("status"))
        val waiting = (queue(session)["items"] as List<*>).map { it as Map<*, *> }.single { it["operationId"] == operation }
        assertEquals(first, waiting["visitId"])
        assertEquals("not_found", code(order(open(), operation, 404)), "the order of another session")

        // The delivery tells Asignaciones the run the session acts on: the run beds serves to a session.
        assertTrue(service.tell(run, operation))
        assertEquals(listOf(run), assignments.requestedRuns.filter { it == run })
        assertTrue(SESSION_RUN.matches(run), run)
        assertEquals("processing", order(session, operation).text("status"))

        assertEquals(mapOf("paused" to true), write(session, "control", "{\"action\":\"pause\"}", 200).document())
        assertEquals(true, queue(session)["paused"])
    }

    @Test
    fun aKeyBelongsToTheSessionAndAnOrderToTheRunItWasSeenOn() {
        val session = open()
        val run = queueScenario(session)
        val revision = queue(session)["revision"]
        val accepted = dispatch(session, run, revision, 202, key = "seen-key")
        val operation = accepted.text("operationId")

        val next = queueScenario(session)

        assertNotEquals(run, next)
        assertEquals("stale_dispatch", code(dispatch(session, run, revision, 409)))
        assertEquals(accepted.body(), dispatch(session, run, revision, 202, key = "seen-key").body(), "a retry is answered from its record")
        assertEquals("idempotency_conflict", code(write(session, "control", "{\"action\":\"pause\"}", 409, key = "seen-key")))
        assertEquals("not_found", code(order(session, operation, 404)), "the order belongs to the earlier run")
        assertEquals(false, queue(session)["paused"])
    }

    @Test
    fun aReplayOfTheSessionOrdersNothing() {
        val session = open()
        val imported = write(session, "imports", String(ReplayScenariosTest.syntheticDay()), 202, type = "application/x-ndjson")
        val replay = imported.text("runId")

        assertEquals(replay, queue(session)["runId"])
        assertEquals("replay_read_only", code(dispatch(session, replay, queue(session)["revision"], 409)))
        assertEquals("replay_read_only", code(write(session, "control", "{\"action\":\"pause\"}", 409)))
        assertEquals("replay_read_only", code(write(session, "simulation", "{\"mode\":\"offline\"}", 409)))
        assertEquals(emptyList<String>(), assignments.modes, "nothing asked Asignaciones to change the simulator")
    }

    private companion object {
        const val ORIGIN = "http://127.0.0.1:8080"

        /** The name of a run that the session layer opens, which is the one beds serves to a session. */
        val SESSION_RUN = Regex("^run-[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")
    }
}
