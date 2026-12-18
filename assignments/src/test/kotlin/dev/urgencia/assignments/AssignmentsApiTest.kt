package dev.urgencia.assignments

import java.time.Duration
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.support.StaticListableBeanFactory
import org.springframework.dao.DataAccessResourceFailureException
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.http.ResponseEntity
import tools.jackson.databind.json.JsonMapper

/** The private routes: what they refuse before touching anything, and the documents of the contract. */
@Tag("assignment")
class AssignmentsApiTest : ServiceScenarios() {
    private val stored = MemoryAssignmentStore()
    private val json = JsonMapper()

    override fun connect(): AssignmentStore = stored

    init {
        start()
    }

    private val api = AssignmentsApi(StaticListableBeanFactory(mapOf("service" to service)).getBeanProvider(Assignments::class.java))

    private fun post(body: String, key: String? = null, type: String? = "application/json") = MockHttpServletRequest("POST", "/internal/v1/assignments").apply {
        contentType = type
        key?.let { addHeader("Idempotency-Key", it) }
        setContent(body.toByteArray())
    }

    private fun body(identity: Identity) = json.writeValueAsString(
        linkedMapOf("runId" to identity.runId, "visitId" to identity.visitId, "operationId" to identity.operationId, "patientId" to identity.patientId),
    )

    private fun assertAnswer(status: Int, expected: Map<String, Any?>, answer: ResponseEntity<*>) {
        assertEquals(status, answer.statusCode.value())
        assertEquals(expected, answer.body)
    }

    private fun assertCode(status: Int, code: String, answer: ResponseEntity<*>) = assertAnswer(status, mapOf("code" to code), answer)

    @Test
    fun anOrderIsAcceptedOnceWithItsState() {
        val identity = order("op-21", "PAC-103")
        val accepted = mapOf(
            "operationId" to "op-21", "status" to "processing", "attempts" to 0, "box" to null, "reservations" to 0, "resultVersion" to 1,
            "resolution" to "processing",
        )
        assertAnswer(202, accepted, api.request(post(body(identity), "op-21")))
        assertAnswer(202, accepted, api.request(post(body(identity), "op-21")))
        assertAnswer(200, accepted, api.state("op-21", "run-1"))
        assertCode(409, "identity_mismatch", api.request(post(body(identity.copy(visitId = "visit-9")), "op-21")))
        assertCode(409, "unknown_operation", api.request(post(body(identity.copy(operationId = "op-9")), "op-9")))
        urgency.reachable = false
        assertCode(503, "urgency_unavailable", api.request(post(body(identity.copy(operationId = "op-8")), "op-8")))
        assertCode(404, "not_found", api.state("op-9", "run-1"))
        assertCode(404, "not_found", api.state("op-21", "run-2"))
    }

    @Test
    fun whatIsNotAnOrderIsRefusedBeforeAskingAnybody() {
        val identity = order("op-21")
        assertCode(415, "unsupported_media_type", api.request(post(body(identity), "op-21", null)))
        assertCode(415, "unsupported_media_type", api.request(post(body(identity), "op-21", "text/plain")))
        for (broken in listOf("", "[]", "{", "null", "{\"runId\":\"a\",\"runId\":\"b\"}", "{} {}")) {
            assertCode(400, "malformed_body", api.request(post(broken, "op-21")))
        }
        assertCode(413, "payload_too_large", api.request(post("{\"runId\":\"${"a".repeat(17_000)}\"}", "op-21")))
        assertCode(400, "idempotency_key_required", api.request(post(body(identity))))
        assertCode(422, "invalid_request", api.request(post(body(identity), "op-22")))
        for (wrong in listOf("{}", body(identity.copy(patientId = "PAC 1")), body(identity.copy(visitId = "")), body(identity).replace("}", ",\"box\":\"B\"}"))) {
            assertCode(422, "invalid_request", api.request(post(wrong, "op-21")))
        }
        assertCode(400, "invalid_request", api.state("op 1", "run-1"))
        assertCode(400, "invalid_request", api.state("op-1", ""))
        assertEquals(0, urgency.questions)
    }

    @Test
    fun scn036_theReconciliationSaysWhetherItProbed() {
        beds.script("op-1", Expired, NoCapacity)
        val key = admit("op-1").also { work(it) }
        val run = "{\"runId\":\"run-1\"}"
        val ordinary = api.reconcile("op-1", post(run))
        assertEquals(200, ordinary.statusCode.value())
        assertTrue("probePerformed" !in ordinary.body as Map<*, *>)
        beds.reading = { Unreadable }
        assertCode(503, "beds_unavailable", api.reconcile("op-1", post(run)))
        assertCode(404, "not_found", api.reconcile("op-9", post(run)))
        assertCode(422, "invalid_request", api.reconcile("op-1", post("{}")))
        beds.reading = {
            service.simulate("run-1", Mode.OFFLINE)
            exhaust("op-3")
            Listed(emptyList())
        }
        assertCode(409, "circuit_open", api.reconcile("op-1", post(run)))
        service.simulate("run-1", Mode.NORMAL)

        later(Duration.ofSeconds(30))
        beds.reading = { Listed(emptyList()) }
        assertEquals(200, api.reconcile("op-1", post(run)).statusCode.value(), "the probe that closes it")
        service.simulate("run-1", Mode.OFFLINE)
        exhaust("op-2")
        assertAnswer(409, mapOf("code" to "probe_not_due", "retryAfterSeconds" to 30), api.reconcile("op-1", post(run)))
        beds.reading = { Unreadable }
        later(Duration.ofSeconds(30))
        assertAnswer(503, mapOf("code" to "probe_failed", "probePerformed" to true, "operationId" to "op-1"), api.reconcile("op-1", post(run)))
        later(Duration.ofSeconds(30))
        beds.reading = { Listed(emptyList()) }
        val probed = api.reconcile("op-1", post(run))
        assertAnswer(200, linkedMapOf<String, Any?>("operationId" to "op-1") + operation(key).state() + ("probePerformed" to true), probed)
    }

    @Test
    fun theReleaseAndTheSimulationFollowTheirContract() {
        beds.script("op-1", Assigned("BOX-1"))
        admit("op-1").also { work(it) }
        val release = { visit: String, box: String -> api.release("op-1", post("{\"runId\":\"run-1\",\"visitId\":\"$visit\",\"box\":\"$box\"}")) }
        assertCode(409, "not_holder", release("visit-op-1", "BOX-2"))
        assertEquals(204, release("visit-op-1", "BOX-1").statusCode.value())
        assertCode(404, "not_found", api.release("op-9", post("{\"runId\":\"run-1\",\"visitId\":\"v\",\"box\":\"B\"}")))
        assertCode(422, "invalid_request", api.release("op-1", post("{\"runId\":\"run-1\",\"visitId\":\"v\",\"box\":\"\"}")))

        assertAnswer(200, mapOf("mode" to "fail_twice"), api.simulation(post("{\"runId\":\"run-1\",\"mode\":\"fail_twice\"}")))
        for (wrong in listOf(
            "{\"runId\":\"run-1\"}", "{\"runId\":\"run-1\",\"mode\":\"fast\"}", "{\"runId\":\"run-1\",\"mode\":\"sealed_absent\"}",
            "{\"runId\":\"run-1\",\"mode\":\"success\",\"operationId\":\"op-1\"}",
        )) {
            assertCode(422, "invalid_request", api.simulation(post(wrong)))
        }
        beds.command = Command.REFUSED
        assertCode(409, "simulation_refused", api.simulation(post("{\"runId\":\"run-1\",\"mode\":\"success\"}")))
        beds.command = Command.UNAVAILABLE
        assertCode(503, "beds_unavailable", api.simulation(post("{\"runId\":\"run-1\",\"mode\":\"success\"}")))
    }

    @Test
    fun scn027_nobodyCanCloseAKeyForGoodNotEvenForADoubt() {
        beds.script("op-1", Expired, Expired, Expired)
        val key = admit("op-1").also { work(it) }
        val before = operation(key)
        for (operation in listOf("op-1", "op-9")) {
            assertCode(
                409, "closure_unavailable",
                api.simulation(post("{\"runId\":\"run-1\",\"mode\":\"sealed_absent\",\"operationId\":\"$operation\"}")),
            )
        }
        assertEquals(0, beds.modes.size, "the bed system is not asked for what it cannot do")
        assertEquals(before, operation(key))
    }

    @Test
    fun withoutItsDependenciesTheServiceSaysSoWithoutDetails() {
        val idle = AssignmentsApi(StaticListableBeanFactory().getBeanProvider(Assignments::class.java))
        assertCode(503, "service_unavailable", idle.state("op-1", "run-1"))
        val failure = DataAccessResourceFailureException("password of assignments_app")
        assertCode(503, "storage_unavailable", api.storage(failure))
    }
}
