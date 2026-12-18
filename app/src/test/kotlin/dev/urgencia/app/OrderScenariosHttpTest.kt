package dev.urgencia.app

import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpRequest.BodyPublishers
import java.net.http.HttpResponse
import java.time.Duration
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import tools.jackson.databind.json.JsonMapper

/**
 * The scenarios `retry` and `outage` over real HTTP, as the public collections start them: a new live run with the visit
 * of CA5 and CA6, PAC-103 triaged in C2 at 01:00 with the clock at that instant, and the simulator of Camas set for that
 * run before the answer. `retry` fails twice and then reserves; `outage` takes Camas down as the action `outage` does, so
 * `restore` brings back the mode the run had. The stores are in memory and Asignaciones is a double that remembers what
 * it was told.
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
@Import(CaseSessionHttpTest.Wiring::class)
class OrderScenariosHttpTest(
    @Value("\${local.server.port}") private val port: Int,
    @Autowired private val assignments: OrderScenariosTest.FakeAssignments,
) {
    private data class Session(val cookie: String, val csrf: String, val run: String)

    private val json = JsonMapper()
    private var keys = 0

    @AfterEach
    fun reachable() {
        assignments.reachable = true
    }

    private fun send(method: String, path: String, body: ByteArray? = null, headers: Map<String, String?> = emptyMap()): HttpResponse<String> =
        HttpClient.newHttpClient().use { client ->
            val request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/api/v1/$path")).timeout(Duration.ofSeconds(20))
                .method(method, body?.let(BodyPublishers::ofByteArray) ?: BodyPublishers.noBody())
            headers.forEach { (name, value) -> value?.let { request.header(name, it) } }
            client.send(request.build(), HttpResponse.BodyHandlers.ofString())
        }

    private fun HttpResponse<String>.document(): Map<*, *> = json.readValue(body(), Map::class.java)

    private fun open(): Session {
        val token = send("GET", "bootstrap").document()["csrfToken"] as String
        val response = send(
            "POST", "sessions", "{}".toByteArray(),
            mapOf("Origin" to ORIGIN, "X-CSRF-Token" to token, "Content-Type" to "application/json"),
        )
        assertEquals(201, response.statusCode())
        val cookie = response.headers().firstValue("Set-Cookie").orElseThrow().substringBefore(';')
        return Session(cookie, response.document()["csrfToken"] as String, response.document()["runId"] as String)
    }

    private fun write(session: Session, path: String, body: String, status: Int, key: String = "key-${++keys}"): HttpResponse<String> {
        val headers = mapOf(
            "Cookie" to session.cookie, "X-CSRF-Token" to session.csrf, "Origin" to ORIGIN, "Idempotency-Key" to key,
            "Content-Type" to "application/json",
        )
        val response = send("POST", path, body.toByteArray(), headers)
        assertEquals(status, response.statusCode(), response.body())
        return response
    }

    private fun scenario(session: Session, name: String, status: Int = 201, key: String = "key-${++keys}"): HttpResponse<String> =
        write(session, "scenarios", """{"scenario":"$name"}""", status, key).also {
            assertNotNull(PublicContract.answer("POST /api/v1/scenarios", status), "The contract does not declare $status")
        }

    private fun queue(session: Session): Map<*, *> {
        val response = send("GET", "queue", headers = mapOf("Cookie" to session.cookie))
        assertEquals(200, response.statusCode(), response.body())
        @Suppress("UNCHECKED_CAST")
        return (response.document() as Map<String, Any?>).also { assertNull(ContractSchema.fault("Queue", it)) }
    }

    /** The one visit of the run: patient, category, wait and whether it can get the next box. */
    private fun visit(document: Map<*, *>): List<Any?> {
        val row = (document["items"] as List<*>).single() as Map<*, *>
        return listOf(row["patientId"], row["category"], row["waitSeconds"], row["eligible"], document["nextEligibleVisitId"] == row["visitId"])
    }

    @Test
    fun retryOpensALiveRunWithOneEligibleVisitAndCamasFailingTwiceForThatRunOnly() {
        val session = open()
        val asked = assignments.modes.size

        val started = scenario(session, "retry").document()
        val run = started["runId"] as String

        assertNotEquals(session.run, run)
        val queue = queue(session)
        assertEquals(listOf(run, "live", "2026-12-16T01:00:00-03:00"), listOf(queue["runId"], queue["mode"], queue["simulatedAt"]))
        assertEquals(listOf("PAC-103", 2, 0, true, true), visit(queue))
        assertEquals("fail_twice", queue["simulationMode"])
        assertEquals(listOf("fail_twice"), assignments.modes.drop(asked))
        assertEquals(run, assignments.simulatedRuns.last(), "the mode is set for the run of the scenario")
        assertEquals(listOf(false, false), listOf(queue["paused"], queue["circuitOpen"]))
    }

    @Test
    fun outageStartsAtOneWithPac103AndTakesCamasDownSoThatRestoreBringsBackTheModeOfTheRun() {
        val session = open()
        val asked = assignments.modes.size

        val run = scenario(session, "outage").document()["runId"] as String

        val queue = queue(session)
        assertEquals(listOf(run, "live", "2026-12-16T01:00:00-03:00"), listOf(queue["runId"], queue["mode"], queue["simulatedAt"]))
        assertEquals(listOf("PAC-103", 2, 0, true, true), visit(queue))
        assertEquals("offline", queue["simulationMode"])
        assertEquals(listOf("offline"), assignments.modes.drop(asked))

        val restored = write(session, "control", """{"action":"restore"}""", 200).document()

        assertEquals(false, restored["paused"])
        assertEquals(listOf("offline", "normal"), assignments.modes.drop(asked), "restore asks for the mode the run had before the outage")
        assertEquals("normal", queue(session)["simulationMode"])
    }

    @Test
    fun whileAsignacionesDoesNotAnswerTheScenarioIsRefusedAndTheSameKeyGoesOnInTheRunItOpened() {
        val session = open()
        assignments.reachable = false

        val refused = scenario(session, "retry", 503, key = "scenario-retry").document()

        assertEquals("assignments_unavailable", refused["code"])
        val opened = queue(session)["runId"] as String
        assertNotEquals(session.run, opened, "the refused request left the run of the scenario open")

        assignments.reachable = true
        val accepted = scenario(session, "retry", key = "scenario-retry").document()

        assertEquals(opened, accepted["runId"], "the same key answers the run it opened")
        assertEquals(opened, queue(session)["runId"], "and opens no other")
        assertEquals("fail_twice", queue(session)["simulationMode"])
        val asked = assignments.modes.size
        assertEquals(accepted, scenario(session, "retry", key = "scenario-retry").document(), "a retry is answered from its record")
        assertEquals(asked, assignments.modes.size, "and asks Camas nothing again")
    }

    @Test
    fun aScenarioThatNobodyOffersIsRefusedAndOpensNoRun() {
        val session = open()

        assertEquals("scenario_unavailable", scenario(session, "unknown", 422).document()["code"])
        assertEquals(session.run, queue(session)["runId"])
    }

    private companion object {
        const val ORIGIN = "http://127.0.0.1:8080"
    }
}
