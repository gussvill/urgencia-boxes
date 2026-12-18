package dev.urgencia.assignments

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.time.Duration
import java.util.Collections
import java.util.concurrent.Executors
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test

/** What each answer of the other two services means, over real HTTP against a server the test controls. */
@Tag("assignment")
class HttpGatewaysTest {
    private class Request(val line: String, val headers: Map<String, List<String>>, val body: String)

    private val requests: MutableList<Request> = Collections.synchronizedList(ArrayList())
    private val threads = Executors.newCachedThreadPool()

    @Volatile
    private var reply: (HttpExchange) -> Unit = { it.send(200, "{}") }
    private val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
        executor = threads
        createContext("/") { exchange ->
            exchange.use {
                val body = it.requestBody.readAllBytes().decodeToString()
                requests += Request("${it.requestMethod} ${it.requestURI}", it.requestHeaders.mapKeys { (name, _) -> name.lowercase() }, body)
                runCatching { reply(it) }
            }
        }
        start()
    }
    private val base = "http://127.0.0.1:${server.address.port}"
    private val identity = Identity("run-1", "op-21", "visit-2", "PAC-103")
    private val short = Duration.ofMillis(600)

    @AfterEach
    fun stop() {
        server.stop(0)
        threads.shutdownNow()
    }

    private fun HttpExchange.send(status: Int, body: String) {
        val bytes = body.toByteArray()
        sendResponseHeaders(status, if (bytes.isEmpty()) -1 else bytes.size.toLong())
        if (bytes.isNotEmpty()) responseBody.write(bytes)
    }

    private fun beds(shared: Boolean = true, extension: Boolean = false, limit: Duration = short, at: String = base) =
        HttpBeds(at, "beds-credential", shared, extension, limit)

    private fun assign(status: Int, body: String): Answer {
        reply = { it.send(status, body) }
        return beds().assign(identity)
    }

    @Test
    fun theOfficialRequestCarriesThePatientAndTheKeyOnceAndTheContextOnlyWhenItIsShared() {
        assertEquals(Assigned("BOX-3"), assign(200, "{\"paciente_id\":\"PAC-103\",\"box\":\"BOX-3\"}"))
        val sent = requests.single()
        assertEquals("POST /asignar", sent.line)
        assertEquals("{\"paciente_id\":\"PAC-103\",\"clave\":\"op-21\"}", sent.body)
        assertEquals(listOf("application/json"), sent.headers["content-type"])
        assertEquals(listOf("run-1"), sent.headers["x-run-id"])
        assertEquals(listOf("beds-credential"), sent.headers["x-service-token"])

        beds(shared = false).assign(identity)
        assertEquals(setOf(false), listOf("x-run-id", "x-service-token").map { it in requests.last().headers }.toSet())
    }

    @Test
    fun onlyAnAnswerThatNamesThePatientAndABoxIsAnAssignment() {
        for (body in listOf(
            "", "BOX-3", "[]", "{\"paciente_id\":\"PAC-103\"}", "{\"paciente_id\":\"PAC-999\",\"box\":\"BOX-3\"}",
            "{\"paciente_id\":\"PAC-103\",\"box\":\"\"}", "{\"paciente_id\":\"PAC-103\",\"box\":3}",
            "{\"paciente_id\":\"PAC-103\",\"box\":\"${"B".repeat(257)}\"}",
        )) {
            assertEquals(Expired, assign(200, body), body)
        }
    }

    @Test
    fun eachRefusalHasItsMeaning() {
        assertEquals(Failed, assign(503, ""))
        assertEquals(NoCapacity, assign(409, "{\"code\":\"no_capacity\"}"))
        for (code in listOf("key_conflict", "patient_conflict", "key_closed")) assertEquals(Rejected(code), assign(409, "{\"code\":\"$code\"}"))
        // The text of another system is never copied: an unknown code becomes a known one.
        assertEquals(Rejected("conflict"), assign(409, "{\"code\":\"PAC-103 is in BOX-3\"}"))
        // A refused credential, or a turn the bed system cannot serve now, says nothing about the order: it can be repaired.
        assertEquals(Failed, assign(403, ""))
        assertEquals(Rejected("invalid_operation"), assign(422, "{\"code\":\"invalid_request\"}"))
        assertEquals(Rejected("invalid_operation"), assign(400, ""))
        for (status in listOf(500, 502, 504, 301, 204)) assertEquals(Expired, assign(status, ""), "$status")
    }

    /** A 403 spends the budget like an outage and counts for the protection of the run, and the order stays recoverable. */
    @Test
    fun aRefusalOfTheBedSystemIsRepairedLikeAnOutage() {
        reply = { it.send(403, "") }
        val time = TestTime()
        val store = MemoryAssignmentStore()
        val urgency = FakeUrgency()
        val service = Assignments(store, beds(), urgency, Resilience4jCircuitBreaker(time, time), time)
        val key = urgency.register(identity).also { assertTrue(service.admit(it) is Admitted) }.key
        repeat(4) {
            var steps = 0
            while (service.step(key)) assertTrue(++steps < 40, "the operation never rests")
            time.pass(Duration.ofSeconds(20))
        }
        val found = requireNotNull(service.find(key))
        assertEquals(3, requests.count { it.line == "POST /asignar" }, "three sends and no fourth")
        assertEquals(listOf(Status.PENDING, 3, null), listOf(found.status, found.attempts, found.errorCode))
        assertNotEquals(Resolution.PERMANENT_ERROR, found.resolution)
        assertEquals(List(3) { Ending.FAILED }, store.transaction { store.attempts(key) })
        assertEquals(1, store.transaction { store.lock(identity.runId) }.streak, "it counts for the protection of the run")
    }

    @Test
    fun scn022_anAnswerCountsUpToTheLimitAndNotAfterIt() {
        val assigned = "{\"paciente_id\":\"PAC-103\",\"box\":\"BOX-3\"}"
        val begun = System.nanoTime()
        reply = { Thread.sleep(2_500); it.send(200, assigned) }
        assertEquals(Assigned("BOX-3"), beds(limit = Budget.WAIT).assign(identity))
        reply = { Thread.sleep(3_600); it.send(200, assigned) }
        val late = System.nanoTime()
        assertEquals(Expired, beds(limit = Budget.WAIT).assign(identity))
        assertTrue(System.nanoTime() - late in 2_900_000_000..3_500_000_000, "the wait is three seconds")
        assertTrue(System.nanoTime() - begun < 8_000_000_000)
        assertEquals(2, requests.size, "the connector repeats nothing by itself")
    }

    @Test
    fun scn022_theLimitItselfIsStillInTime() {
        assertTrue(inTime(Duration.ofMillis(2_999), Budget.WAIT))
        assertTrue(inTime(Duration.ofMillis(3_000), Budget.WAIT))
        assertFalse(inTime(Duration.ofMillis(3_001), Budget.WAIT))
    }

    @Test
    fun anAnswerLargerThanAnyValidOneIsNotRead() {
        assertEquals(Expired, assign(200, "{\"paciente_id\":\"PAC-103\",\"box\":\"BOX-3\",\"more\":\"${"x".repeat(300_000)}\"}"))
    }

    /** The limit covers the body: an answer that starts in time and never ends is not an answer. */
    @Test
    fun anAnswerThatDoesNotEndExpires() {
        reply = {
            it.sendResponseHeaders(200, 100)
            it.responseBody.write("{\"paciente_id\":".toByteArray())
            it.responseBody.flush()
            Thread.sleep(1_500)
        }
        assertEquals(Expired, beds().assign(identity))
    }

    @Test
    fun withoutAConnectionThereIsNoAnswerAndNoReading() {
        val closed = ServerSocket(0).use { "http://127.0.0.1:${it.localPort}" }
        assertEquals(Expired, beds(at = closed).assign(identity))
        assertEquals(Unreadable, beds(at = closed).read(identity.key))
        assertEquals(Command.UNAVAILABLE, beds(at = closed).release(identity, "BOX-1"))
        assertEquals(Command.UNAVAILABLE, beds(at = closed).simulate("run-1", Mode.SUCCESS))
        assertEquals(Unreachable, HttpUrgency(closed, "app-credential").eligibility(identity.key))
        assertEquals(Command.UNAVAILABLE, HttpUrgency(closed, "app-credential").deliver(Notice(identity.key, 1, "{}")))
    }

    @Test
    fun scn036_onlyAValidListProvesThatTheBedSystemIsAvailable() {
        val read = { status: Int, body: String ->
            reply = { it.send(status, body) }
            beds().read(identity.key)
        }
        assertEquals(Listed(emptyList()), read(200, "[]"))
        assertEquals("GET /estado", requests.last().line)
        assertEquals(listOf("run-1"), requests.last().headers["x-run-id"])
        assertEquals(
            Listed(listOf(Entry("PAC-103", "BOX-3"), Entry("PAC-104", "BOX-4"))),
            read(200, "[{\"paciente_id\":\"PAC-103\",\"box\":\"BOX-3\"},{\"paciente_id\":\"PAC-104\",\"box\":\"BOX-4\"}]"),
        )
        for ((status, body) in listOf(
            404 to "[]", 403 to "", 503 to "", 500 to "[]", 200 to "", 200 to "{}", 200 to "[1]", 200 to "[{\"paciente_id\":\"PAC-103\"}]",
            200 to "[{\"paciente_id\":\"PAC-103\",\"box\":null}]", 200 to "[",
        )) {
            assertEquals(Unreadable, read(status, body), "$status $body")
        }
    }

    @Test
    fun scn027_theExtensionReadsOneKeyAndTheOfficialInterfaceNeverDoes() {
        val read = { status: Int, body: String ->
            reply = { it.send(status, body) }
            beds(extension = true).read(identity.key)
        }
        assertEquals(Found("BOX-3"), read(200, "{\"operationId\":\"op-21\",\"box\":\"BOX-3\"}"))
        assertEquals("GET /internal/v1/reservations/op-21?runId=run-1", requests.last().line)
        assertEquals(NotFound, read(404, "{\"code\":\"reservation_not_found\"}"))
        for ((status, body) in listOf(
            404 to "", 404 to "{\"code\":\"not_found\"}", 200 to "{\"operationId\":\"op-99\",\"box\":\"BOX-3\"}", 200 to "{\"operationId\":\"op-21\"}",
            503 to "", 403 to "",
            // No bed system can guarantee this, so nobody believes it.
            200 to "{\"operationId\":\"op-21\",\"resolution\":\"sealed_absent\",\"closureId\":\"fence-21\"}",
        )) {
            assertEquals(Unreadable, read(status, body), "$status $body")
        }

        requests.clear()
        beds(extension = false).read(identity.key)
        beds(extension = false).assign(identity)
        assertTrue(requests.none { "/internal/" in it.line })
    }

    @Test
    fun theCommandsNameTheirRunAndExistOnlyInTheSharedScope() {
        reply = { it.send(204, "") }
        assertEquals(Command.DONE, beds().release(identity, "BOX-3"))
        assertEquals("POST /internal/v1/reservations/op-21/release", requests.last().line)
        assertEquals("{\"runId\":\"run-1\",\"visitId\":\"visit-2\",\"box\":\"BOX-3\"}", requests.last().body)
        reply = { it.send(200, "{\"mode\":\"offline\"}") }
        assertEquals(Command.DONE, beds().simulate("run-1", Mode.OFFLINE))
        assertEquals("{\"runId\":\"run-1\",\"mode\":\"offline\"}", requests.last().body)
        // A refused credential, or a turn the bed system cannot serve now, changed nothing and can be asked again.
        for ((status, command) in listOf(409 to Command.REFUSED, 404 to Command.REFUSED, 403 to Command.UNAVAILABLE, 503 to Command.UNAVAILABLE)) {
            reply = { it.send(status, "{\"code\":\"x\"}") }
            assertEquals(command, beds().simulate("run-1", Mode.SUCCESS), "$status")
            assertEquals(command, beds().release(identity, "BOX-3"), "$status")
        }
        val asked = requests.size
        assertEquals(Command.REFUSED, beds(shared = false).release(identity, "BOX-3"))
        assertEquals(Command.REFUSED, beds(shared = false).simulate("run-1", Mode.SUCCESS))
        assertEquals(asked, requests.size)
    }

    @Test
    fun urgencyAnswersTheFourIdentifiersAndTheReasonOfAHold() {
        val urgency = HttpUrgency(base, "app-credential", short)
        val ask = { status: Int, body: String ->
            reply = { it.send(status, body) }
            urgency.eligibility(identity.key)
        }
        val ids = "\"runId\":\"run-1\",\"visitId\":\"visit-2\",\"operationId\":\"op-21\",\"patientId\":\"PAC-103\""
        assertEquals(Known(identity, true, null), ask(200, "{$ids,\"eligible\":true}"))
        assertEquals("GET /internal/v1/operations/op-21/eligibility?runId=run-1", requests.last().line)
        assertEquals(listOf("app-credential"), requests.last().headers["x-service-token"])
        assertEquals(Known(identity, false, Hold.MANUAL_PAUSE), ask(200, "{$ids,\"eligible\":false,\"blockedReason\":\"manual_pause\"}"))
        assertEquals(Known(identity, false, null), ask(200, "{$ids,\"eligible\":false}"))
        assertEquals(UnknownOperation, ask(404, "{\"code\":\"not_found\"}"))
        for ((status, body) in listOf(
            200 to "", 200 to "{$ids}", 200 to "{$ids,\"eligible\":\"true\"}", 200 to "{\"eligible\":true}",
            200 to "{$ids,\"eligible\":true,\"blockedReason\":\"manual_pause\"}", 200 to "{$ids,\"eligible\":false,\"blockedReason\":\"other\"}",
            503 to "", 403 to "", 500 to "",
        )) {
            assertEquals(Unreachable, ask(status, body), "$status $body")
        }
    }

    @Test
    fun aResultIsRepeatedOnlyWhenUrgencyDidNotDecide() {
        val urgency = HttpUrgency(base, "app-credential", short)
        val notice = Notice(identity.key, 2, "{\"resultVersion\":2}")
        for ((status, command) in listOf(
            204 to Command.DONE, 409 to Command.REFUSED, 404 to Command.REFUSED, 422 to Command.REFUSED, 503 to Command.UNAVAILABLE,
            500 to Command.UNAVAILABLE, 403 to Command.UNAVAILABLE, 429 to Command.UNAVAILABLE,
        )) {
            reply = { it.send(status, "") }
            assertEquals(command, urgency.deliver(notice), "$status")
        }
        assertEquals("POST /internal/v1/operations/op-21/results", requests.last().line)
        assertEquals("{\"resultVersion\":2}", requests.last().body)
    }
}
