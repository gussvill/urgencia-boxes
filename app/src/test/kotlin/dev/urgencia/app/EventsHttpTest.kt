package dev.urgencia.app

import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpRequest.BodyPublishers
import java.net.http.HttpResponse
import java.time.Duration
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Primary
import org.springframework.dao.DataAccessResourceFailureException
import tools.jackson.databind.json.JsonMapper

/**
 * The event routes over real HTTP in the application, through the session of the public boundary: the browser opens
 * a session, receives its cookie and token, and every request carries them with the origin, as the web does. The
 * stores are in memory and the run of a request is the active run of its session.
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "spring.autoconfigure.exclude=org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration," +
            "org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration",
    ],
)
@Import(EventsHttpTest.Wiring::class)
class EventsHttpTest(
    @Value("\${local.server.port}") private val port: Int,
    @Autowired private val outage: AtomicBoolean,
) {
    @TestConfiguration(proxyBeanMethods = false)
    class Wiring {
        @Bean
        fun outage() = AtomicBoolean(false)

        @Bean
        @Primary
        fun memorySessionStore() = MemorySessionStore()

        /** The events of the sessions of [sessions], which are the ones the guards of the boundary authenticate. */
        @Bean
        @Primary
        fun memoryEventStore(sessions: MemorySessionStore, outage: AtomicBoolean): EventStore {
            val directory = object : EventProcessorTest.Directory() {
                override fun active(session: String): RunRef? =
                    sessions.state.runs[session]?.maxByOrNull { it.ordinal }?.let { RunRef(it.runId, it.ordinal) }
            }
            val memory = EventProcessorTest.MemoryStore(directory)
            return object : EventStore by memory {
                override fun <T> transaction(work: () -> T): T {
                    if (outage.get()) throw DataAccessResourceFailureException("internal detail host=db.internal relation=event_log")
                    return memory.transaction(work)
                }
            }
        }
    }

    /** What a browser holds after opening a session. */
    private data class Session(val cookie: String, val csrf: String, val run: String)

    private val json = JsonMapper()
    private val arrival = """{"event_id":"EV-1","paciente_id":"PAC-1","tipo":"llegada","fecha_hora":"2026-12-16T10:00:00-03:00"}"""

    private fun send(method: String, path: String, body: String? = null, headers: Map<String, String?> = emptyMap()): HttpResponse<String> =
        HttpClient.newHttpClient().use { client ->
            val request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/api/v1/$path")).timeout(Duration.ofSeconds(10))
                .method(method, body?.let(BodyPublishers::ofString) ?: BodyPublishers.noBody())
            headers.forEach { (name, value) -> value?.let { request.header(name, it) } }
            client.send(request.build(), HttpResponse.BodyHandlers.ofString())
        }

    private fun HttpResponse<String>.text(name: String): String = json.readTree(body()).get(name).asString()

    /** Opens a session as the browser does: a token from the bootstrap, then the session with the origin. */
    private fun open(): Session {
        val token = send("GET", "bootstrap").text("csrfToken")
        val response = send("POST", "sessions", "{}", mapOf("Origin" to ORIGIN, "X-CSRF-Token" to token, "Content-Type" to "application/json"))
        assertEquals(201, response.statusCode())
        val cookie = response.headers().firstValue("Set-Cookie").orElseThrow().substringBefore(';')
        return Session(cookie, response.text("csrfToken"), response.text("runId"))
    }

    /** The status must be one the contract declares for the operation, so that the code and the contract agree. */
    private fun assertDeclared(operation: String, status: Int) {
        assertNotNull(PublicContract.answer(operation, status), "The contract does not declare $status in $operation")
    }

    private fun post(
        session: Session?,
        key: String,
        body: String,
        status: Int = 200,
        type: String? = "application/json",
        token: String? = session?.csrf,
        origin: String? = ORIGIN,
    ): HttpResponse<String> {
        val headers = mapOf(
            "Cookie" to session?.cookie, "X-CSRF-Token" to token, "Origin" to origin, "Idempotency-Key" to key, "Content-Type" to type,
        )
        val response = send("POST", "events", body, headers)
        assertEquals(status, response.statusCode(), response.body())
        assertDeclared("POST /api/v1/events", status)
        return response
    }

    private fun history(session: Session?, status: Int = 200, extra: Map<String, String> = emptyMap()): HttpResponse<String> {
        val response = send("GET", "history", headers = extra + ("Cookie" to session?.cookie))
        assertEquals(status, response.statusCode(), response.body())
        assertDeclared("GET /api/v1/history", status)
        return response
    }

    private fun revision(session: Session): Int = json.readTree(history(session).body()).get("revision").asInt()

    @Test
    fun theEventsAndTheHistoryOfASessionTravelOverHttp() {
        assertEquals("""{"code":"session_required"}""", post(null, "key-0", arrival, 401).body())
        assertEquals("""{"code":"session_required"}""", history(null, 401).body())

        val session = open()
        val accepted = post(session, "key-1", arrival)
        assertEquals("""{"outcome":"accepted","reason":null}""", accepted.body())
        assertTrue(accepted.headers().firstValue("Content-Type").orElse("").startsWith("application/json"))
        assertEquals("no-store", accepted.headers().firstValue("Cache-Control").orElse(null))
        assertEquals(accepted.body(), post(session, "key-1", arrival).body())
        assertEquals("""{"outcome":"duplicate","reason":null}""", post(session, "key-2", arrival).body())
        assertEquals("""{"code":"invalid_event"}""", post(session, "key-3", arrival.replace("llegada", "alta").replace("}", ",\"box\":\"B\"}"), 422).body())
        assertEquals("""{"code":"unsupported_media_type"}""", post(session, "key-4", arrival, 415, type = null).body())
        assertEquals("""{"code":"idempotency_conflict"}""", post(session, "key-1", arrival.replace("EV-1", "EV-9"), 409).body())

        val read = history(session)
        assertEquals(session.run, json.readTree(read.body()).get("runId").asString())
        assertTrue(Regex("\"correlationId\"\\s*:\\s*\"EV-1\"").containsMatchIn(read.body()))
        // The accepted event and its repeat under another key are two receptions.
        assertEquals(2, revision(session))
    }

    @Test
    fun aWriteWithoutTheTokenOrTheOriginOfTheBrowserIsRefusedAndChangesNothing() {
        val session = open()

        assertEquals("""{"code":"csrf_rejected"}""", post(session, "key-1", arrival, 403, token = null).body())
        assertEquals("""{"code":"csrf_rejected"}""", post(session, "key-1", arrival, 403, token = "forged").body())
        assertEquals("""{"code":"origin_rejected"}""", post(session, "key-1", arrival, 403, origin = null).body())
        assertEquals("""{"code":"origin_rejected"}""", post(session, "key-1", arrival, 403, origin = "https://elsewhere.example").body())

        assertEquals(0, revision(session))
        assertEquals("""{"outcome":"accepted","reason":null}""", post(session, "key-1", arrival).body())
    }

    @Test
    fun theRunIsTheOneOfTheSessionAndNothingTheRequestOffers() {
        val first = open()
        val second = open()
        assertNotEquals(first.run, second.run)

        post(first, "key-1", arrival)
        val spoofed = mapOf("X-Run-Id" to second.run, "X-Session" to second.cookie)

        assertEquals(first.run, json.readTree(history(first, extra = spoofed).body()).get("runId").asString())
        assertEquals(0, revision(second))
        assertEquals(0, json.readTree(history(second, extra = spoofed).body()).get("revision").asInt())
        // The same key and the same event in the other session is a new action in a new run.
        assertEquals("""{"outcome":"accepted","reason":null}""", post(second, "key-1", arrival).body())
        assertEquals(1, revision(first))
        assertEquals(1, revision(second))
    }

    @Test
    fun theHistoryFollowsTheActiveRunWhenTheSessionStartsAnotherScenario() {
        val session = open()
        post(session, "key-1", arrival)
        assertEquals(1, revision(session))

        val started = send(
            "POST", "scenarios", """{"scenario":"empty"}""",
            mapOf(
                "Cookie" to session.cookie, "X-CSRF-Token" to session.csrf, "Origin" to ORIGIN,
                "Content-Type" to "application/json", "Idempotency-Key" to UUID.randomUUID().toString(),
            ),
        )
        assertEquals(201, started.statusCode())
        val next = started.text("runId")
        assertNotEquals(session.run, next)

        assertEquals(next, json.readTree(history(session).body()).get("runId").asString())
        assertEquals(0, revision(session))
        assertEquals("""{"outcome":"accepted","reason":null}""", post(session, "key-2", arrival).body())
        assertEquals(1, revision(session))
    }

    @Test
    fun theBodyOfAnEventHasTheSmallLimitOfTheBoundary() {
        val session = open()
        val padded = { size: Int -> arrival.dropLast(1) + ",\"p\":\"" + "x".repeat(size - arrival.length - 7) + "\"}" }

        // The size is accepted by the boundary, and the extra field is then refused as an event outside the schema.
        assertEquals("""{"code":"invalid_event"}""", post(session, "key-1", padded(16_384), 422).body())
        assertEquals("""{"code":"payload_too_large"}""", post(session, "key-2", padded(16_385), 413).body())
        assertEquals(0, revision(session))
    }

    @Test
    fun aStorageFailureIsAnsweredUnavailableByBothRoutesWithoutItsDetail() {
        val session = open()
        outage.set(true)
        try {
            val answers = listOf(post(session, "key-1", arrival, 503), history(session, 503))
            for (answer in answers) {
                assertEquals("""{"code":"storage_unavailable"}""", answer.body())
                assertFalse(answer.body().contains("db.internal"))
            }
        } finally {
            outage.set(false)
        }

        assertEquals(0, revision(session))
        assertEquals("""{"outcome":"accepted","reason":null}""", post(session, "key-1", arrival).body())
    }

    private companion object {
        const val ORIGIN = "http://127.0.0.1:8080"
    }
}
