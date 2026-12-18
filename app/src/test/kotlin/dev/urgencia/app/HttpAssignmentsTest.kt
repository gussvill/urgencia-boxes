package dev.urgencia.app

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
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test

/** What Urgencia sends to Asignaciones and what it makes of each answer, over real HTTP. */
@Tag("assignment")
class HttpAssignmentsTest {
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
    private val order = Order("op-21", "visit-2", "PAC-103", box = "BOX-3")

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

    private fun assignments(at: String = base) = HttpAssignments(at, "assignments-credential", Duration.ofMillis(600))

    private fun calls(to: AssignmentsGateway): List<() -> GatewayAnswer?> = listOf(
        { to.request("run-1", order) }, { to.reconcile("run-1", "op-21") }, { to.release("run-1", order) }, { to.simulate("run-1", "offline") },
    )

    @Test
    fun eachCallNamesItsRunAndCarriesTheCredentialOfAsignaciones() {
        calls(assignments("$base/")).forEach { assertNotNull(it()) }
        assertEquals(
            listOf(
                "POST /internal/v1/assignments" to "{\"runId\":\"run-1\",\"visitId\":\"visit-2\",\"operationId\":\"op-21\",\"patientId\":\"PAC-103\"}",
                "POST /internal/v1/assignments/op-21/reconcile" to "{\"runId\":\"run-1\"}",
                "POST /internal/v1/assignments/op-21/release" to "{\"runId\":\"run-1\",\"visitId\":\"visit-2\",\"box\":\"BOX-3\"}",
                "POST /internal/v1/simulation" to "{\"runId\":\"run-1\",\"mode\":\"offline\"}",
            ),
            requests.map { it.line to it.body },
        )
        assertEquals(listOf(listOf("op-21"), null, null, null), requests.map { it.headers["idempotency-key"] }, "the key is the operation")
        assertEquals(setOf(listOf("assignments-credential")), requests.map { it.headers["x-service-token"] }.toSet())
        assertEquals(setOf(listOf("application/json")), requests.map { it.headers["content-type"] }.toSet())
    }

    @Test
    fun anAnswerKeepsItsStatusAndOnlyOneJsonObjectHasFields() {
        for ((status, body, fields) in listOf(
            Triple(200, "{\"operationId\":\"op-21\",\"attempts\":3,\"box\":null}", mapOf("operationId" to "op-21", "attempts" to 3, "box" to null)),
            Triple(409, "{\"code\":\"probe_not_due\",\"retryAfterSeconds\":17}", mapOf("code" to "probe_not_due", "retryAfterSeconds" to 17)),
            Triple(204, "", emptyMap()), Triple(200, "[]", emptyMap()), Triple(200, "{", emptyMap()), Triple(200, "{\"a\":1,\"a\":2}", emptyMap()),
            Triple(503, "unavailable", emptyMap()), Triple(302, "", emptyMap()),
        )) {
            reply = { it.responseHeaders.add("Location", "$base/elsewhere"); it.send(status, body) }
            val answer = assignments().reconcile("run-1", "op-21")
            assertEquals(status to fields, answer?.status to answer?.fields, "$status $body")
        }
        assertTrue(requests.none { "elsewhere" in it.line }, "a redirection is not followed")
    }

    @Test
    fun withoutAWholeAnswerInTimeThereIsNoAnswer() {
        val closed = ServerSocket(0).use { "http://127.0.0.1:${it.localPort}" }
        calls(assignments(closed)).forEach { assertNull(it()) }
        reply = { Thread.sleep(1_200); it.send(200, "{}") }
        assertNull(assignments().reconcile("run-1", "op-21"))
        reply = {
            it.sendResponseHeaders(200, 100)
            it.responseBody.write("{".toByteArray())
            it.responseBody.flush()
            Thread.sleep(1_200)
        }
        assertNull(assignments().reconcile("run-1", "op-21"))
        reply = { it.send(200, "{\"more\":\"${"x".repeat(100_000)}\"}") }
        assertNull(assignments().reconcile("run-1", "op-21"), "no valid answer is so large")
        assertEquals(3, requests.size, "the connector repeats nothing by itself")
    }

    @Test
    fun withoutAnAddressNothingIsSentAndAWrongOneStopsTheStart() {
        val none = OrderConfiguration().assignmentsGateway(" ", "assignments-credential")
        calls(none).forEach { assertNull(it()) }
        assertTrue(OrderConfiguration().assignmentsGateway(base, "assignments-credential") is HttpAssignments)
        for (wrong in listOf("assignments:8082", "file:///tmp", "http://someone@127.0.0.1", "http:///x")) {
            assertThrows(IllegalArgumentException::class.java, { HttpAssignments(wrong, "assignments-credential") }, wrong)
        }
    }
}
