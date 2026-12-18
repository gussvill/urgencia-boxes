package dev.urgencia.app

import java.time.Instant
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.dao.DataAccessResourceFailureException
import org.springframework.http.MediaType
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.transaction.CannotCreateTransactionException
import tools.jackson.databind.json.JsonMapper

/** The public and the private routes of the orders: their checks, in the order of the contract, and their documents. */
@Tag("assignment")
class OrdersApiTest {
    private val clock = EventScenariosTest.Ticking(Instant.parse("2026-12-17T12:00:00Z"))
    private val events = EventProcessorTest.MemoryStore()
    private val orders = MemoryOrderStore()
    private val recorder = QueueRecorder(QueueScenariosTest.MemoryQueueStore(), orders)
    private val processor = EventProcessor(events, clock, recorder)
    private val assignments = OrderScenariosTest.FakeAssignments()
    private val enrolled = "a".repeat(64)
    private var session: String? = enrolled.also { events.directory.add(it, "run-api") }
    private val mvc = routes(OrderService(events, recorder, orders, assignments, clock))
    private val json = JsonMapper()
    private val seen = "{\"expectedRunId\":\"run-api\",\"expectedRevision\":2}"
    private val writes = mapOf(
        "/api/v1/dispatches" to seen, "/api/v1/control" to "{\"action\":\"pause\"}", "/api/v1/simulation" to "{\"mode\":\"offline\"}",
    )

    private fun routes(service: OrderService): MockMvc {
        return MockMvcBuilders.standaloneSetup(OrdersApi(service, RunScope { session }), OperationsApi(service))
            .setControllerAdvice(ApiErrors()).build()
    }

    private fun waiting() {
        val at = Instant.parse("2026-12-16T13:00:00Z")
        processor.record(enrolled, "k1", IncomingEvent("visit-1", "PAC-1", EventKind.ARRIVAL, at, null, null))
        processor.record(enrolled, "k2", IncomingEvent("triage-1", "PAC-1", EventKind.TRIAGE, at, 3, null))
    }

    private fun post(path: String, body: String, type: String? = "application/json", vararg keys: String = arrayOf("key-1")): MockHttpServletRequestBuilder {
        val request = MockMvcRequestBuilders.post(path).content(body)
        if (type != null) request.header("Content-Type", type)
        keys.forEach { request.header("Idempotency-Key", it) }
        return request
    }

    private fun send(request: MockHttpServletRequestBuilder, at: MockMvc = mvc): MockHttpServletResponse = at.perform(request).andReturn().response

    private fun get(path: String) = send(MockMvcRequestBuilders.get(path))

    private fun body(response: MockHttpServletResponse): Map<*, *> = json.readValue(response.contentAsString, Map::class.java)

    private fun assertCode(status: Int, code: String, response: MockHttpServletResponse, hint: String = "") {
        assertEquals(status to mapOf("code" to code), response.status to body(response), hint)
        assertTrue(MediaType.APPLICATION_JSON.isCompatibleWith(MediaType.parseMediaType(requireNotNull(response.contentType))))
    }

    private fun dispatched(): String {
        waiting()
        return body(send(post("/api/v1/dispatches", seen)))["operationId"] as String
    }

    private fun result(status: String, resolution: String, attempts: Int, version: Int, box: String? = null): String = json.writeValueAsString(
        linkedMapOf<String, Any?>("runId" to "run-api", "visitId" to "visit-1") + OrderScenariosTest.state(status, resolution, attempts, version, box),
    )

    private fun results(operation: String, body: String, type: String? = "application/json") =
        send(post("/internal/v1/operations/$operation/results", body, type, *emptyArray()))

    @Test
    fun withoutASessionTheRoutesAnswerUnauthorizedAndOrderNothing() {
        waiting()
        session = null
        for ((path, body) in writes) assertCode(401, "session_required", send(post(path, body, "text/plain", *emptyArray())), path)
        assertCode(401, "session_required", get("/api/v1/dispatches/op-1"))
        assertEquals(0 to 0, orders.orders("run-api").size to assignments.modes.size)
        assertFalse(orders.control("run-api").paused)
    }

    @Test
    fun scn023_theDispatchAnswersItsOrderAndTheOrderCanBeRead() {
        waiting()
        val accepted = send(post("/api/v1/dispatches", seen))
        assertEquals(202, accepted.status, accepted.contentAsString)
        assertNull(ContractSchema.fault("post", "/api/v1/dispatches", 202, body(accepted)))
        assertEquals("no-store", accepted.getHeader("Cache-Control"))
        assertEquals(accepted.contentAsString, send(post("/api/v1/dispatches", seen)).contentAsString)
        assertCode(409, "stale_dispatch", send(post("/api/v1/dispatches", seen, keys = arrayOf("key-2"))))

        val operation = body(accepted)["operationId"]
        val read = get("/api/v1/dispatches/$operation")
        assertEquals(200, read.status)
        assertNull(ContractSchema.fault("Dispatch", body(read)))
        assertEquals("transport_pending", body(read)["status"])
        for (other in listOf("op-unknown", "op%20x", "x".repeat(129))) assertCode(404, "not_found", get("/api/v1/dispatches/$other"), other)
        session = "b".repeat(64).also { events.directory.add(it, "run-other") }
        assertCode(404, "not_found", get("/api/v1/dispatches/$operation"), "the order of another session")
    }

    @Test
    fun theChecksOfAWriteFollowTheOrderOfTheContract() {
        val huge = "{" + " ".repeat(16 * 1024)
        for (path in writes.keys) {
            for (type in listOf(null, "text/plain", "not a type", "application/jsonx")) {
                assertCode(415, "unsupported_media_type", send(post(path, huge, type, *emptyArray())), "$path $type")
            }
            for (keys in listOf(emptyArray(), arrayOf(""), arrayOf("a", "b"), arrayOf("k".repeat(257)))) {
                assertCode(400, "idempotency_key_required", send(post(path, huge, "application/json", *keys)), path)
            }
            assertCode(413, "payload_too_large", send(post(path, huge)), path)
            for (wrong in listOf("", "{", "[]", "1", "{}{}", "{\"mode\":\"offline\",\"mode\":\"offline\"}")) {
                assertCode(400, "malformed_body", send(post(path, wrong)), "$path $wrong")
            }
            assertCode(422, "invalid_request", send(post(path, "{}")), path)
        }
        assertEquals(200, send(post("/api/v1/control", "{\"action\":\"pause\"}", "application/json; charset=UTF-8")).status)
    }

    @Test
    fun onlyTheShapesOfTheContractAreAccepted() {
        val wrong = listOf(
            "/api/v1/dispatches" to listOf(
                "{\"expectedRunId\":\"run-api\"}", "{\"expectedRunId\":\"run api\",\"expectedRevision\":2}", "{\"expectedRunId\":1,\"expectedRevision\":2}",
                "{\"expectedRunId\":\"run-api\",\"expectedRevision\":-1}", "{\"expectedRunId\":\"run-api\",\"expectedRevision\":\"2\"}",
                "{\"expectedRunId\":\"run-api\",\"expectedRevision\":2.5}", "{\"expectedRunId\":\"run-api\",\"expectedRevision\":36893488147419103232}",
                "{\"expectedRunId\":\"run-api\",\"expectedRevision\":2,\"visitId\":\"visit-1\"}",
            ),
            "/api/v1/control" to listOf(
                "{\"action\":\"stop\"}", "{\"action\":1}", "{\"action\":\"pause\",\"operationId\":\"op-1\"}", "{\"action\":\"reauthorize\"}",
                "{\"action\":\"reauthorize\",\"operationId\":\"op-1\"}", "{\"action\":\"reauthorize\",\"operationId\":\"op 1\",\"closureId\":\"c-1\"}",
                "{\"action\":\"reconcile\",\"closureId\":\"c-1\"}", "{\"action\":\"pause\",\"reason\":\"x\"}",
            ),
            "/api/v1/simulation" to listOf(
                "{\"mode\":\"fast\"}", "{\"mode\":null}", "{\"mode\":\"offline\",\"operationId\":\"op-1\"}", "{\"mode\":\"sealed_absent\"}",
                "{\"mode\":\"sealed_absent\",\"operationId\":\"\"}", "{\"mode\":\"offline\",\"runId\":\"run-1\"}",
            ),
        )
        for ((path, bodies) in wrong) for (body in bodies) assertCode(422, "invalid_request", send(post(path, body)), "$path $body")
        assertEquals(0, assignments.modes.size)
    }

    @Test
    fun theControlsReachTheRunOfTheSession() {
        val sent = { path: String, body: String, key: String -> send(post(path, body, keys = arrayOf(key))) }
        for ((index, action) in listOf("pause", "resume", "outage", "restore", "reconcile").withIndex()) {
            val reply = sent("/api/v1/control", "{\"action\":\"$action\"}", "control-$index")
            assertEquals(200 to mapOf("paused" to (action == "pause")), reply.status to body(reply), action)
        }
        assertEquals(listOf("offline", "normal"), assignments.modes)
        assertCode(
            409, "closure_not_proven",
            sent("/api/v1/control", "{\"action\":\"reauthorize\",\"operationId\":\"op-1\",\"closureId\":\"fence-1\"}", "control-9"),
        )
        val mode = sent("/api/v1/simulation", "{\"mode\":\"lost_reply\"}", "mode-1")
        assertEquals(200 to mapOf("mode" to "lost_reply"), mode.status to body(mode))
        assertCode(409, "closure_unavailable", sent("/api/v1/simulation", "{\"mode\":\"sealed_absent\",\"operationId\":\"op-1\"}", "mode-2"))
    }

    @Test
    fun scn024_thePrivateRoutesGiveThePermissionAndTakeTheResults() {
        val operation = dispatched()
        val asked = get("/internal/v1/operations/$operation/eligibility?runId=run-api")
        assertEquals(200, asked.status)
        assertNull(ContractSchema.fault("get", "/internal/v1/operations/{operationId}/eligibility", 200, body(asked)))
        assertEquals(true, body(asked)["eligible"])
        assertCode(404, "not_found", get("/internal/v1/operations/op-unknown/eligibility?runId=run-api"))
        for (wrong in listOf("", "?runId=", "?runId=run%20api", "?runId=run-api&runId=run-api")) {
            assertCode(400, "invalid_request", get("/internal/v1/operations/$operation/eligibility$wrong"), wrong)
        }

        val taken = results(operation, result("reserved", "confirmed", 2, 3, "BOX-01"))
        assertEquals(204 to "", taken.status to taken.contentAsString)
        assertEquals("BOX-01", body(get("/api/v1/dispatches/$operation"))["box"])
        assertEquals(204, results(operation, result("reserved", "confirmed", 2, 3, "BOX-01")).status)
        assertCode(409, "result_conflict", results(operation, result("reserved", "confirmed", 2, 3, "BOX-02")))
        assertCode(404, "not_found", results("op-unknown", result("reserved", "confirmed", 2, 3, "BOX-01")))
        assertCode(415, "unsupported_media_type", results(operation, "{", "text/plain"))
        assertCode(413, "payload_too_large", results(operation, "{" + " ".repeat(16 * 1024)))
        assertCode(400, "malformed_body", results(operation, "{"))
        assertCode(422, "invalid_request", results(operation, "{}"))
    }

    @Test
    fun aStorageFailureIsAnsweredWithoutItsDetail() {
        for (cause in listOf(DataAccessResourceFailureException("detail-of-the-database"), CannotCreateTransactionException("detail-of-the-database"))) {
            val unavailable = object : EventStore by events {
                override fun <T> transaction(work: () -> T): T = throw cause
            }
            val broken = routes(OrderService(unavailable, recorder, orders, assignments, clock))
            for (request in writes.map { (path, body) -> post(path, body) } + listOf(
                MockMvcRequestBuilders.get("/api/v1/dispatches/op-1"),
                MockMvcRequestBuilders.get("/internal/v1/operations/op-1/eligibility?runId=run-api"),
                post("/internal/v1/operations/op-1/results", result("processing", "processing", 1, 2)),
            )) {
                assertCode(503, "storage_unavailable", send(request, broken))
            }
        }
    }
}
