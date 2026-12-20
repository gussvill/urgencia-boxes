package dev.urgencia.app

import java.io.File
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.util.Collections
import java.util.UUID
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import tools.jackson.databind.json.JsonMapper

/** The orders of a run as Urgencia keeps them. They are written once and run over each storage. */
abstract class OrderScenariosTest {
    /**
     * Asignaciones under the control of the test. It remembers what it was told and answers what the test says. A
     * delivery loop may call it from several threads.
     */
    class FakeAssignments : AssignmentsGateway {
        val requests: MutableList<Order> = Collections.synchronizedList(ArrayList())

        /** The run each request named, in the same order. */
        val requestedRuns: MutableList<String> = Collections.synchronizedList(ArrayList())
        val releases: MutableList<Order> = Collections.synchronizedList(ArrayList())
        val modes = ArrayList<String>()
        val checks = ArrayList<String>()

        var reachable = true
        var reconciled: (String) -> GatewayAnswer? = { null }
        var simulated: GatewayAnswer = GatewayAnswer(200)
        val simulatedRuns = ArrayList<String>()

        /** What happens while it changes the simulator, between the two steps of the action that asked for it. */
        var whileSimulating: () -> Unit = {}

        /** What happens while it reads the bed system, between the two steps of the action that asked for it. */
        var whileReconciling: () -> Unit = {}

        /** What it answers instead of acknowledging an order. */
        @Volatile
        var refusal: (Order) -> GatewayAnswer? = { null }

        /** What it answers instead of releasing a box. */
        var releaseRefusal: GatewayAnswer? = null

        override fun request(runId: String, order: Order): GatewayAnswer? {
            requests += order
            requestedRuns += runId
            if (!reachable) return null
            return refusal(order) ?: GatewayAnswer(202, state("processing", "processing", 0, 1) + ("operationId" to order.operationId))
        }

        override fun reconcile(runId: String, operationId: String): GatewayAnswer? {
            checks += operationId
            whileReconciling()
            return if (reachable) reconciled(operationId) else null
        }

        override fun release(runId: String, order: Order): GatewayAnswer? {
            releases += order
            return if (reachable) releaseRefusal ?: GatewayAnswer(204) else null
        }

        override fun simulate(runId: String, mode: String): GatewayAnswer? {
            modes += mode
            simulatedRuns += runId
            whileSimulating()
            return if (reachable) simulated else null
        }
    }

    companion object {
        fun state(status: String, resolution: String, attempts: Int, version: Int, box: String? = null): Map<String, Any?> = linkedMapOf(
            "status" to status, "attempts" to attempts, "box" to box, "reservations" to if (status == "reserved") 1 else 0,
            "resultVersion" to version, "resolution" to resolution,
        )
    }

    /**
     * The storage under test, and how it makes a session exist with its first run ([enroll]) and gives it another run,
     * which becomes its active one ([startRun]).
     */
    protected class Stores(
        val events: EventStore,
        val queue: QueueStore,
        val orders: OrderStore,
        val enroll: (String, String) -> Unit,
        val startRun: (String, String) -> Unit,
    )

    protected val clock = EventScenariosTest.Ticking(Instant.parse("2026-12-17T12:00:00Z"))
    protected val run = "run-" + UUID.randomUUID().toString().take(8)
    protected val session = newSession()
    protected val assignments = FakeAssignments()
    protected lateinit var stores: Stores
    protected lateinit var orders: OrderService
    private lateinit var processor: EventProcessor
    private lateinit var queue: QueueService
    private val json = JsonMapper()
    private var keys = 0
    private var enrolled = false

    /** The storage under test. Calling it again must find what the earlier calls stored. */
    protected abstract fun stores(): Stores

    /** A session digest: 64 hexadecimal characters, as the session layer stores it. */
    protected fun newSession(): String = (UUID.randomUUID().toString() + UUID.randomUUID().toString()).replace("-", "").take(64)

    /** Builds the services over the storage. The first call makes the session exist, with [run] as its active run. */
    @BeforeEach
    fun start() {
        stores = stores()
        if (!enrolled) stores.enroll(session, run)
        enrolled = true
        val recorder = QueueRecorder(stores.queue, stores.orders)
        processor = EventProcessor(stores.events, clock, recorder)
        queue = QueueService(stores.events, recorder, clock)
        orders = OrderService(stores.events, recorder, stores.orders, assignments, clock)
    }

    // What the tests do

    private fun at(time: String): Instant = OffsetDateTime.parse("2026-12-16T$time:00-03:00").toInstant()

    private fun event(id: String, patient: String, kind: EventKind, time: String, category: Int? = null, box: String? = null) {
        val reply = processor.record(session, "event-$id", IncomingEvent(id, patient, kind, at(time), category, box))
        assertEquals("accepted", body(reply)["outcome"], "$id: ${reply.body}")
    }

    private fun visit(patient: String) = "visit-$patient"

    protected fun waiting(patient: String, time: String, category: Int) {
        event(visit(patient), patient, EventKind.ARRIVAL, time)
        event("triage-$patient", patient, EventKind.TRIAGE, time, category)
    }

    private fun begin(patient: String, time: String, box: String) = event("start-$patient", patient, EventKind.CARE_START, time, box = box)

    private fun finish(patient: String, time: String) = event("end-$patient", patient, EventKind.DISCHARGE, time)

    private fun advance(seconds: Long) = assertEquals(200, queue.advance(session, "advance-${++keys}", seconds).status)

    protected fun body(reply: Reply): Map<*, *> = json.readValue(reply.body, Map::class.java)

    protected fun dispatch(key: String = "dispatch-${++keys}", runId: String = run, revision: Number = revision()): Reply =
        orders.dispatch(session, key, runId, revision.toLong())

    /** Dispatches the next visit and returns the operation, told to Asignaciones. */
    protected fun ordered(told: Boolean = true): String {
        val reply = dispatch()
        assertEquals(202, reply.status, reply.body)
        return (body(reply)["operationId"] as String).also { if (told) assertTrue(orders.tell(run, it)) }
    }

    protected fun result(operation: String, state: Map<String, Any?>, visit: String = order(operation).visitId): Reply =
        orders.result(operation, linkedMapOf<String, Any?>("runId" to run, "visitId" to visit) + state)

    private fun accepted(operation: String, state: Map<String, Any?>) = result(operation, state).let { assertEquals(204, it.status, it.body) }

    private fun assertCode(status: Int, code: String, reply: Reply) = assertEquals(status to mapOf("code" to code), reply.status to body(reply))

    protected fun control(action: String, operation: String? = null, closure: String? = null, key: String = "control-${++keys}"): Reply =
        orders.control(session, key, action, operation, closure)

    // What the tests read. Every document is checked against the public contract on the way.

    protected fun order(operation: String): Order = stores.events.transaction { requireNotNull(stores.orders.order(run, operation)) }

    protected fun stored(): List<Order> = stores.events.transaction { stores.orders.orders(run) }

    /** What Asignaciones still has to hear about this run. The storage answers for all of them. */
    private fun untold() = stores.events.transaction { stores.orders.untold(1_000) }.filter { it.first == run }

    private fun queue(): Map<String, Any?> = requireNotNull(queue.queue(session)).also { assertNull(ContractSchema.fault("Queue", it)) }

    protected fun revision(): Int = queue()["revision"] as Int

    @Suppress("UNCHECKED_CAST")
    private fun rows(document: Map<String, Any?>, name: String) = document[name] as List<Map<String, Any?>>

    private fun item(patient: String): Map<String, Any?> = rows(queue(), "items").single { it["patientId"] == patient }

    private fun history(): Map<String, Any?> = requireNotNull(processor.history(session)).also { assertNull(ContractSchema.fault("History", it)) }

    private fun alerts(type: String): List<Map<String, Any?>> {
        val document = requireNotNull(queue.alerts(session))
        assertNull(ContractSchema.fault("Alerts", document))
        return rows(document, "items").filter { it["type"] == type }
    }

    protected fun steps(operation: String): List<String> = rows(history(), "transitions")
        .filter { it["operationId"] == operation }.map { "${it["fromState"]}>${it["toState"]}" }

    private fun activity(operation: String): List<String> = rows(history(), "items").filter { it["operationId"] == operation }
        .map { listOfNotNull(it["kind"], it["attempt"], it["reason"]).joinToString(" ") }

    protected fun metrics(): List<Any?> = (history()["metrics"] as Map<*, *>).let { listOf(it["attempts"], it["retries"]) }

    private fun shown(operation: String): Map<*, *> {
        val reply = orders.order(session, operation)
        assertEquals(200, reply.status)
        return body(reply).also { assertNull(ContractSchema.fault("Dispatch", it)) }
    }

    private fun permission(operation: String): Map<*, *> {
        val reply = orders.eligibility(run, operation)
        assertEquals(200, reply.status, reply.body)
        return body(reply)
    }

    protected fun assertPermission(operation: String, eligible: Boolean, blocked: String? = null) {
        val answer = permission(operation)
        assertEquals(listOf(eligible, blocked), listOf(answer["eligible"], answer["blockedReason"]))
        assertEquals(blocked != null, "blockedReason" in answer)
    }

    protected fun uncertain(operation: String, version: Int = 5) = accepted(operation, state("pending", "uncertain", 3, version))

    // The order of a box

    @Test
    fun theOrderGoesToTheFirstVisitOfTheQueueWithThePatientTheServerKnows() {
        waiting("PAC-104", "00:30", 4)
        waiting("PAC-103", "01:00", 2)
        assertEquals("visit-PAC-103", queue()["nextEligibleVisitId"])

        val operation = ordered(told = false)

        val stored = order(operation)
        assertEquals("visit-PAC-103" to "PAC-103", stored.visitId to stored.patientId)
        assertEquals(0, assignments.requests.size, "it is stored before anybody hears about it")
        assertEquals("transport_pending", shown(operation)["status"])
        assertEquals(listOf("transport_pending", false, operation), item("PAC-103").let { listOf(it["boxStatus"], it["eligible"], it["operationId"]) })
        assertEquals("transport_pending", rows(queue(), "pendingOperations").single()["status"])
        assertEquals("visit-PAC-104", queue()["nextEligibleVisitId"])
        assertEquals(emptyList<String>(), steps(operation), "the transport is not a change of state")
        assertEquals(listOf(0, 0), metrics())
    }

    @Test
    fun scn005_threeAttemptsEndInOneReservationWithItsMetricsAndItsHistoryOnce() {
        waiting("PAC-103", "01:00", 2)
        val operation = ordered()
        accepted(operation, state("processing", "processing", 1, 2))
        accepted(operation, state("processing", "processing", 2, 3))
        accepted(operation, state("processing", "processing", 3, 4))
        val confirmed = state("reserved", "confirmed", 3, 5, "BOX-01")
        accepted(operation, confirmed)
        val before = listOf(queue(), history(), queue.alerts(session))

        accepted(operation, confirmed)
        start()

        assertEquals(before, listOf(queue(), history(), queue.alerts(session)), "a repeated message and a restart change nothing")
        assertEquals(listOf("none>processing", "processing>reserved"), steps(operation))
        assertEquals(listOf("reservation_attempt 1", "reservation_attempt 2", "reservation_attempt 3"), activity(operation))
        assertEquals(listOf(3, 2), metrics())
        assertEquals(listOf("reserved", "BOX-01", false), item("PAC-103").let { listOf(it["boxStatus"], it["box"], it["eligible"]) })
        assertEquals(listOf("reserved", 3, "BOX-01", 1), shown(operation).let { listOf(it["status"], it["attempts"], it["box"], it["reservations"]) })
        assertEquals(emptyList<Any>(), rows(queue(), "pendingOperations") + alerts("pending_box"))
    }

    @Test
    fun scn006_theAlertsOfTheQueueAndOfTheOrdersComeInTheOrderOfTheirInstants() {
        waiting("PAC-103", "01:00", 2)
        waiting("PAC-104", "01:10", 4)
        uncertain(ordered())

        advance(60)

        val items = rows(requireNotNull(queue.alerts(session)), "items")
        assertEquals(listOf("pending_box", "overdue"), items.map { it["type"] })
        assertEquals(items.map { it["at"] as String }.sorted(), items.map { it["at"] })
    }

    @Test
    fun scn006_anExhaustedOrderStaysInTheQueueWithOneAlert() {
        waiting("PAC-103", "01:00", 2)
        waiting("PAC-104", "01:10", 4)
        val operation = ordered()
        uncertain(operation)
        accepted(operation, state("pending", "uncertain", 3, 5))
        // A later version with the same content, such as the one that closes the protection, is not another alert.
        accepted(operation, state("pending", "uncertain", 3, 6) + mapOf("circuitOpen" to false, "circuitRevision" to 2))

        assertEquals(listOf("pending", false, null, operation), item("PAC-103").let { listOf(it["boxStatus"], it["eligible"], it["box"], it["operationId"]) })
        assertEquals(listOf("PAC-103"), alerts("pending_box").map { it["patientId"] })
        assertEquals(listOf("none>processing", "processing>pending"), steps(operation))
        assertEquals(listOf("reservation_attempt 1", "reservation_attempt 2", "reservation_attempt 3", "pending_box_opened uncertain"), activity(operation))
        assertEquals(listOf(3, 2), metrics())
        assertEquals("visit-PAC-104", queue()["nextEligibleVisitId"], "the others go on")
    }

    @Test
    fun scn026_theEightTriplesLeaveOnePendingAndOneAlertEach() {
        val rows = requireNotNull(javaClass.getResource("/fixtures/b7-triples.csv")).readText().trim().lines().drop(1).map { it.split(',') }
        assertEquals(8, rows.size)
        rows.forEachIndexed { index, row ->
            val patient = "PAC-${row[0]}"
            waiting(patient, "0${index + 1}:00", 3)
            val operation = ordered()
            var version = 1
            var doubt = false
            for (ordinal in 1..3) {
                accepted(operation, state("processing", if (doubt) "uncertain" else "processing", ordinal, ++version))
                doubt = doubt || row[ordinal] == "T"
            }
            uncertain(operation, ++version)
            assertEquals(row[4].toInt(), shown(operation)["attempts"], row[0])
            assertEquals(row[5].toBoolean(), stored().count { it.patientId == patient } == 1, row[0])
            assertEquals(row[6].toInt(), rows(queue(), "pendingOperations").count { it["patientId"] == patient && it["status"] == "pending" }, row[0])
            assertEquals(row[7].toInt(), alerts("pending_box").count { it["patientId"] == patient }, row[0])
        }
        assertEquals(listOf(24, 16), metrics())
    }

    // Two tabs, repetitions and refusals

    @Test
    fun scn023_aTabThatDidNotSeeTheLastRevisionOrdersNothing() {
        waiting("PAC-103", "01:00", 2)
        waiting("PAC-104", "01:10", 4)
        val seen = revision()
        val first = dispatch("tab-1", revision = seen)
        assertEquals(202, first.status)

        assertCode(409, "stale_dispatch", dispatch("tab-2", revision = seen))
        assertCode(409, "stale_dispatch", dispatch("tab-3", runId = "run-other"))
        assertCode(409, "stale_dispatch", dispatch("tab-4", revision = revision() + 1))
        assertEquals(1, stored().size)

        val again = dispatch("tab-1", revision = seen)
        assertEquals(first.status to first.body, again.status to again.body, "the same request gets its answer back")
        assertCode(409, "idempotency_conflict", dispatch("tab-1", revision = revision()))
        start()
        assertEquals(first.body, dispatch("tab-1", revision = seen).body)
        assertEquals(202, dispatch("tab-2").status, "a refusal leaves its key free")
    }

    @Test
    fun withoutACandidateOrWithTheRunStoppedThereIsNoOrder() {
        assertCode(409, "no_eligible_visit", dispatch())
        waiting("PAC-103", "01:00", 2)
        assertEquals(mapOf("paused" to true), body(control("pause")))
        assertNull(queue()["nextEligibleVisitId"])
        assertEquals(true, queue()["paused"])
        assertCode(409, "run_paused", dispatch())
        assertEquals(mapOf("paused" to false), body(control("resume")))
        val operation = ordered()
        assertCode(409, "no_eligible_visit", dispatch())
        waiting("PAC-104", "01:10", 4)
        accepted(operation, state("pending", "uncertain", 3, 5) + mapOf("circuitOpen" to true, "circuitRevision" to 1))
        assertEquals(true to null, queue().let { it["circuitOpen"] to it["nextEligibleVisitId"] })
        assertCode(409, "circuit_open", dispatch())
    }

    @Test
    fun aReplayIsReadOnly() {
        stores.events.transaction {
            stores.events.lock(run, clock.instant())
            stores.queue.open(run, RunProfile(RunMode.REPLAY, "import", "a".repeat(64), 1))
        }
        assertCode(409, "replay_read_only", dispatch())
        assertCode(409, "replay_read_only", control("pause"))
        assertCode(409, "replay_read_only", orders.simulate(session, "key-1", "offline", null))
        assertEquals(emptyList<Any>(), assignments.modes)
    }

    // What Asignaciones says

    @Test
    fun theOrderIsToldUntilSomebodyAnswersAndAlwaysWithTheSameKey() {
        waiting("PAC-103", "01:00", 2)
        assignments.reachable = false
        val operation = ordered(told = false)
        assertFalse(orders.tell(run, operation))
        assertFalse(orders.tell(run, operation))
        start()
        assertEquals(listOf(run to operation), untold())
        assertEquals("transport_pending", shown(operation)["status"])
        assignments.reachable = true
        assertTrue(orders.tell(run, operation))
        assertTrue(orders.tell(run, operation), "there is nothing left to say")
        assertEquals(listOf(operation, operation, operation), assignments.requests.map { it.operationId })
        assertEquals(emptyList<Any>(), untold())
        assertEquals(listOf("none>processing"), steps(operation))
    }

    @Test
    fun anOrderThatAsignacionesRefusesForGoodLeavesTheDeliveryAsItWas() {
        for ((patient, status) in listOf("PAC-201" to 400, "PAC-202" to 409, "PAC-203" to 413, "PAC-204" to 415, "PAC-205" to 422)) {
            waiting(patient, "01:00", 2)
            assignments.refusal = { GatewayAnswer(status, mapOf("code" to "identity_mismatch")) }
            val operation = ordered(told = false)
            assertTrue(orders.tell(run, operation), "$status")
            assertEquals("transport_pending", shown(operation)["status"], "$status")
            assertEquals(emptyList<String>(), steps(operation), "$status")
        }
        assertEquals(emptyList<Any>(), untold())
        assertEquals(5, assignments.requests.size)
    }

    @Test
    fun anAnswerThatSaysNothingAboutTheOrderKeepsItInTheDelivery() {
        waiting("PAC-103", "01:00", 2)
        val operation = ordered(told = false)
        for (status in listOf(401, 403, 404, 408, 429, 500, 503)) {
            assignments.refusal = { GatewayAnswer(status, mapOf("code" to "unavailable")) }
            assertFalse(orders.tell(run, operation), "$status")
            assertEquals(listOf(run to operation), untold(), "$status")
        }
        assignments.refusal = { null }
        assertTrue(orders.tell(run, operation))
        assertEquals("processing", shown(operation)["status"])
    }

    @Test
    fun aRefusalOnlyCoversTheStepThatWasRefused() {
        waiting("PAC-103", "01:00", 2)
        assignments.refusal = { GatewayAnswer(409, mapOf("code" to "identity_mismatch")) }
        val operation = ordered(told = false)
        assertTrue(orders.tell(run, operation))
        assertEquals(emptyList<Any>(), untold())
        // Asignaciones tells the result of the order anyway, and the box it reserved has to be given back.
        accepted(operation, state("processing", "processing", 1, 2))
        begin("PAC-103", "01:30", "BOX-07")
        accepted(operation, state("reserved", "confirmed", 1, 3, "BOX-01"))
        assertEquals(listOf(run to operation), untold())
        assignments.releaseRefusal = GatewayAnswer(409, mapOf("code" to "not_holder"))
        assertTrue(orders.tell(run, operation))
        assertEquals(emptyList<Any>(), untold())
        assertEquals(listOf("BOX-01"), assignments.releases.map { it.box })
        assertEquals(listOf("none>processing", "processing>reserved"), steps(operation))
    }

    @Test
    fun aResultThatArrivesBeforeTheAcknowledgementCountsOnce() {
        waiting("PAC-103", "01:00", 2)
        val operation = ordered(told = false)
        accepted(operation, state("reserved", "confirmed", 2, 4, "BOX-01"))
        assertTrue(orders.tell(run, operation))
        assertEquals(listOf("none>processing", "processing>reserved"), steps(operation))
        assertEquals(listOf("reservation_attempt 1", "reservation_attempt 2"), activity(operation))
        assertEquals(4, shown(operation)["resultVersion"])
    }

    @Test
    fun aResultThatDoesNotFitIsRefusedAndAnOldOneIsIgnored() {
        waiting("PAC-103", "01:00", 2)
        val operation = ordered()
        val attempt = state("processing", "processing", 2, 3)
        accepted(operation, attempt)
        val before = queue()
        accepted(operation, state("processing", "processing", 1, 2))
        assertCode(409, "result_conflict", result(operation, state("processing", "processing", 1, 3)))
        assertCode(409, "result_conflict", result(operation, state("processing", "processing", 1, 4)))
        assertCode(409, "identity_mismatch", result(operation, state("processing", "processing", 3, 4), "visit-PAC-999"))
        assertCode(404, "not_found", orders.result("op-unknown", mapOf("runId" to run, "visitId" to "visit-PAC-103") + attempt))
        for (wrong in listOf(
            state("reserved", "confirmed", 2, 4), state("reserved", "uncertain", 2, 4, "BOX-1"), state("pending", "uncertain", 0, 4),
            state("pending", "permanent_error", 3, 4), state("processing", "processing", 4, 4),
            state("processing", "uncertain", 0, 4), state("cancelled", "cancelled", 1, 4, "BOX-1"), state("processing", "processing", 2, 0),
            state("processing", "processing", 3, 4) + ("blockedReason" to "manual_pause"), attempt + ("circuitOpen" to true),
            attempt + ("reservations" to 1), attempt + ("other" to 1), attempt - "resolution", attempt + ("attempts" to "2"),
        )) {
            assertCode(422, "invalid_request", result(operation, wrong))
        }
        assertEquals(before, queue())

        accepted(operation, state("reserved", "confirmed", 2, 5, "BOX-01"))
        assertCode(409, "result_conflict", result(operation, state("pending", "uncertain", 3, 6)))
        assertCode(409, "result_conflict", result(operation, state("reserved", "confirmed", 3, 6, "BOX-02")))
        assertEquals("BOX-01", shown(operation)["box"])
    }

    @Test
    fun scn022_aDoubtEndsOnlyWithAHolder() {
        waiting("PAC-103", "01:00", 2)
        val operation = ordered()
        accepted(operation, state("processing", "uncertain", 1, 2))
        val without = listOf(
            state("processing", "processing", 2, 3), state("pending", "no_capacity", 2, 3), state("cancelled", "cancelled", 1, 3),
            state("pending", "permanent_error", 2, 3) + ("errorCode" to "access_denied"),
        )
        without.forEach { assertCode(409, "result_conflict", result(operation, it)) }
        uncertain(operation, 4)
        (without + state("processing", "uncertain", 3, 5)).forEach { assertCode(409, "result_conflict", result(operation, it + ("resultVersion" to 5) + ("attempts" to 3))) }
        assertEquals("uncertain" to false, shown(operation)["resolution"] to item("PAC-103")["eligible"])
        accepted(operation, state("reserved", "confirmed", 3, 5, "BOX-01"))
    }

    @Test
    fun scn028_aLackOfCapacityAsksForAnotherOrderAndADefinitiveErrorDoesNot() {
        waiting("PAC-103", "01:00", 2)
        val full = ordered()
        accepted(full, state("pending", "no_capacity", 1, 3))
        assertEquals(listOf("no_capacity", true), item("PAC-103").let { listOf(it["boxStatus"], it["eligible"]) })
        assertEquals(emptyList<Any>(), alerts("pending_box"))
        assertEquals(false, queue()["circuitOpen"])

        val refused = ordered()
        assertNotEquals(full, refused)
        accepted(refused, state("pending", "permanent_error", 1, 3) + ("errorCode" to "access_denied"))
        assertEquals(listOf("pending", false), item("PAC-103").let { listOf(it["boxStatus"], it["eligible"]) })
        assertEquals(1, alerts("pending_box").size)
        assertEquals("access_denied", rows(queue(), "pendingOperations").single()["errorCode"])
        assertEquals(listOf("none>processing", "processing>permanent_error"), steps(refused))
        assertEquals(listOf("none>processing", "processing>no_capacity"), steps(full))
        assertCode(409, "no_eligible_visit", dispatch())
    }

    // The permission before each send

    @Test
    fun scn024_aVisitInCareGetsNoMoreSendsAndItsAlertCloses() {
        waiting("PAC-103", "01:00", 2)
        val operation = ordered()
        val answer = permission(operation)
        assertEquals(
            mapOf("runId" to run, "visitId" to "visit-PAC-103", "operationId" to operation, "patientId" to "PAC-103", "eligible" to true), answer,
        )
        uncertain(operation)
        assertPermission(operation, false)
        assertEquals(1, alerts("pending_box").size)

        begin("PAC-103", "01:30", "BOX-07")

        assertPermission(operation, false)
        assertEquals(emptyList<Any>(), alerts("pending_box"))
        assertEquals(
            listOf("pending_box_opened uncertain", "manual_care_start", "pending_box_closed inicio_atencion"),
            activity(operation).filterNot { it.startsWith("reservation") },
        )
        assertEquals(listOf("pending"), rows(queue(), "pendingOperations").map { it["status"] }, "the doubt still has to be resolved")
        assertEquals(404, orders.eligibility(run, "op-unknown").status)
        assertEquals(404, orders.eligibility("run-unknown", operation).status)
    }

    @Test
    fun scn024_aBoxConfirmedAfterTheCareStartedElsewhereIsGivenBackOnce() {
        waiting("PAC-103", "01:00", 2)
        val operation = ordered()
        accepted(operation, state("processing", "processing", 1, 2))
        begin("PAC-103", "01:30", "BOX-07")
        assertPermission(operation, false)
        accepted(operation, state("reserved", "confirmed", 1, 3, "BOX-01"))
        assertEquals(emptyList<Any>(), alerts("pending_box") + alerts("box_conflict"))

        assignments.reachable = false
        assertFalse(orders.tell(run, operation))
        assignments.reachable = true
        assertTrue(orders.tell(run, operation))
        assertTrue(orders.tell(run, operation))

        assertEquals(listOf("BOX-01", "BOX-01"), assignments.releases.map { it.box })
        assertEquals(listOf("none>processing", "processing>reserved", "reserved>released"), steps(operation))
    }

    @Test
    fun aPausedRunHoldsItsOrdersUntilSomebodyResumesAfterTheHold() {
        waiting("PAC-103", "01:00", 2)
        val operation = ordered()
        control("pause")
        assertPermission(operation, false, "manual_pause")
        accepted(operation, state("processing", "processing", 1, 2) + ("blockedReason" to "manual_pause"))
        assertEquals(listOf("processing", "manual_pause", false), item("PAC-103").let { listOf(it["boxStatus"], it["blockedReason"], it["eligible"]) })
        assertEquals("manual_pause", rows(queue(), "pendingOperations").single()["blockedReason"])
        control("resume")
        assertPermission(operation, true)
        accepted(operation, state("processing", "processing", 1, 3))
        // This hold arrives after that resume, so it needs another one.
        accepted(operation, state("processing", "processing", 1, 4) + ("blockedReason" to "manual_pause"))
        assertPermission(operation, false, "manual_pause")
        start()
        assertPermission(operation, false, "manual_pause")
        control("resume")
        assertPermission(operation, true)
    }

    @Test
    fun scn036_withTheProtectionOpenAResumeDoesNotLetTheHeldOrderGoOn() {
        waiting("PAC-103", "01:00", 2)
        waiting("PAC-104", "01:10", 4)
        val exhausted = ordered()
        val held = ordered()
        accepted(exhausted, state("pending", "uncertain", 3, 5) + mapOf("circuitOpen" to true, "circuitRevision" to 1))
        accepted(held, state("processing", "processing", 0, 2) + mapOf("blockedReason" to "circuit_open", "circuitOpen" to true, "circuitRevision" to 1))
        assertEquals(mapOf("paused" to false), body(control("resume")))
        assertPermission(held, false, "circuit_open")
        assertCode(409, "circuit_conflict", result(held, state("processing", "processing", 0, 3) + mapOf("circuitOpen" to false, "circuitRevision" to 1)))

        assignments.reconciled = { GatewayAnswer(200, state("pending", "uncertain", 3, 6) + mapOf("operationId" to it, "probePerformed" to true)) }
        val probe = control("reconcile")
        assertEquals(mapOf("paused" to false, "probePerformed" to true, "operationId" to exhausted), body(probe))
        assertNull(ContractSchema.fault("post", "/api/v1/control", 200, body(probe)))
        accepted(exhausted, state("pending", "uncertain", 3, 6) + mapOf("circuitOpen" to false, "circuitRevision" to 2))
        assertEquals(false, queue()["circuitOpen"])
        assertPermission(held, false, "circuit_open")
        control("resume")
        assertPermission(held, true)
        assertEquals(1, alerts("pending_box").size, "an available system proves nothing about the doubt")
        // An older report of the protection does not open it again.
        accepted(held, state("processing", "processing", 1, 3) + mapOf("circuitOpen" to true, "circuitRevision" to 1))
        assertEquals(false, queue()["circuitOpen"])
    }

    @Test
    fun scn036_aProtectionThatOpensAgainTakesBackThePermissionsGivenBefore() {
        waiting("PAC-103", "01:00", 2)
        val operation = ordered()
        accepted(operation, state("processing", "processing", 1, 2) + mapOf("blockedReason" to "circuit_open", "circuitOpen" to true, "circuitRevision" to 1))
        accepted(operation, state("processing", "processing", 1, 3) + mapOf("blockedReason" to "circuit_open", "circuitOpen" to false, "circuitRevision" to 2))
        control("resume")
        assertPermission(operation, true)
        accepted(operation, state("processing", "processing", 1, 4) + mapOf("blockedReason" to "circuit_open", "circuitOpen" to true, "circuitRevision" to 3))
        accepted(operation, state("processing", "processing", 1, 5) + mapOf("blockedReason" to "circuit_open", "circuitOpen" to false, "circuitRevision" to 4))
        assertPermission(operation, false, "circuit_open")
        control("resume")
        assertPermission(operation, true)
    }

    // Boxes

    @Test
    fun aCareStartInTheBoxOfAnotherVisitRaisesOneAlertAndKeepsOneHolder() {
        waiting("PAC-103", "01:00", 2)
        waiting("PAC-104", "01:10", 4)
        val operation = ordered()
        accepted(operation, state("reserved", "confirmed", 1, 3, "BOX-01"))

        begin("PAC-104", "01:30", "BOX-01")

        val alert = alerts("box_conflict").single()
        assertEquals(listOf("BOX-01", "visit-PAC-104", "visit-PAC-103"), listOf("box", "visitId", "conflictingVisitId").map { alert[it] })
        assertEquals(listOf("conflict", false), item("PAC-103").let { listOf(it["boxStatus"], it["eligible"]) })
        assertEquals("conflict" to "confirmed", rows(queue(), "pendingOperations").single().let { it["status"] to it["resolution"] })
        assertNull(ContractSchema.fault("Dispatch", shown(operation)))

        finish("PAC-104", "02:00")
        assertEquals("reserved", item("PAC-103")["boxStatus"])
        begin("PAC-103", "02:10", "BOX-01")
        finish("PAC-103", "03:00")
        assertTrue(orders.tell(run, operation))
        assertEquals(listOf("BOX-01"), assignments.releases.map { it.box })
        assertEquals(
            listOf("none>processing", "processing>reserved", "reserved>conflict", "conflict>reserved", "reserved>released"), steps(operation),
        )
        assertEquals(1, alerts("box_conflict").size)
    }

    @Test
    fun aBoxReservedWhileAnotherVisitUsesItIsAConflictToo() {
        waiting("PAC-103", "01:00", 2)
        waiting("PAC-104", "01:10", 4)
        begin("PAC-104", "01:20", "BOX-01")
        val operation = ordered()
        accepted(operation, state("reserved", "confirmed", 1, 3, "BOX-01"))
        assertEquals(listOf("visit-PAC-104" to "visit-PAC-103"), alerts("box_conflict").map { it["visitId"] to it["conflictingVisitId"] })
        assertEquals("conflict", item("PAC-103")["boxStatus"])
        assertEquals("conflict", shown(operation)["status"])
        assertNull(ContractSchema.fault("Dispatch", shown(operation)))
        finish("PAC-104", "02:00")
        assertEquals("reserved", shown(operation)["status"])
        assertEquals("reserved", item("PAC-103")["boxStatus"])
    }

    @Test
    fun aBoxInConflictThatIsGivenBackIsNoLongerAConflict() {
        waiting("PAC-103", "01:00", 2)
        waiting("PAC-104", "01:10", 4)
        begin("PAC-104", "01:20", "BOX-01")
        val operation = ordered()
        accepted(operation, state("reserved", "confirmed", 1, 3, "BOX-01"))
        assertEquals("conflict", shown(operation)["status"])
        begin("PAC-103", "01:30", "BOX-02")
        assertEquals("reserved", shown(operation)["status"])
        assertTrue(orders.tell(run, operation))
        assertEquals(listOf("BOX-01"), assignments.releases.map { it.box })
        assertEquals("reserved", shown(operation)["status"])
    }

    @Test
    fun aCareStartInTheReservedBoxKeepsItUntilTheVisitCloses() {
        waiting("PAC-103", "01:00", 2)
        val operation = ordered()
        accepted(operation, state("reserved", "confirmed", 1, 3, "BOX-01"))
        begin("PAC-103", "01:30", "BOX-01")
        assertTrue(orders.tell(run, operation))
        assertEquals(0, assignments.releases.size)
        assertEquals(emptyList<Any>(), alerts("box_conflict"))
        assertEquals(listOf("reservation_attempt 1"), activity(operation))
        finish("PAC-103", "02:00")
        assertEquals(listOf(run to operation), untold())
    }

    // The outage

    @Test
    fun scn011_twoHoursOfOutageMoveTheClockAndKeepTheDoubtAndItsAlert() {
        val steps = requireNotNull(javaClass.getResource("/fixtures/d1-timeline.csv")).readText().trim().lines().drop(1).map { it.split(',') }
        waiting("PAC-103", "01:00", 2)
        var operation = ""
        for ((_, time, action, seconds) in steps) {
            when (action) {
                "outage_starts" -> {
                    assertEquals(mapOf("paused" to false), body(control("outage")))
                    assertEquals("offline", queue()["simulationMode"])
                    operation = ordered()
                    accepted(operation, state("pending", "uncertain", 3, 5) + mapOf("circuitOpen" to true, "circuitRevision" to 1))
                    control("pause")
                }
                "advance" -> advance(seconds.toLong())
                "restart" -> start()
                "arrival" -> waiting("PAC-902", time, 5)
                "outage_ends" -> assertEquals(mapOf("paused" to true), body(control("restore")))
            }
            assertEquals(HistoryView.wire(at(time) + Duration.ofSeconds(if (action == "advance") seconds.toLong() else 0)), queue()["simulatedAt"])
        }
        assertEquals(listOf("offline", "normal"), assignments.modes)
        assertEquals(7200L, item("PAC-103")["waitSeconds"])
        assertEquals(listOf("PAC-103", "PAC-902"), rows(queue(), "items").map { it["patientId"] })
        assertEquals(listOf(true, true, "normal"), queue().let { listOf(it["paused"], it["circuitOpen"], it["simulationMode"]) })

        assignments.reconciled = { GatewayAnswer(200, state("pending", "uncertain", 3, 6) + mapOf("operationId" to it, "probePerformed" to true)) }
        assertEquals(true, body(control("reconcile"))["paused"])
        assertEquals(1, alerts("pending_box").size)
        assertEquals(listOf("pending", false), item("PAC-103").let { listOf(it["boxStatus"], it["eligible"]) })

        accepted(operation, state("reserved", "confirmed", 3, 7, "BOX-01") + mapOf("circuitOpen" to false, "circuitRevision" to 2))
        assertEquals(emptyList<Any>(), alerts("pending_box"))
        assertEquals(listOf("none>processing", "processing>pending", "pending>reserved"), steps(operation))
        assertEquals("pending_box_closed confirmed", activity(operation).last())
        assertEquals(listOf(3, 2), metrics())
        assertNull(queue()["nextEligibleVisitId"], "the run stays paused until somebody resumes it")
    }

    /**
     * CA6 of the plan: restore, the verified probe, reconcile and resume, one right after the other. Asignaciones tells
     * the closed protection while the probe is answered, and the answer repeats that version without the protection.
     * The resume then finds the protection closed and the visit that came during the outage is the next one.
     */
    @Test
    fun scn036_afterTheVerifiedProbeAndTheResumeTheVisitOfTheOutageIsTheNextOne() {
        waiting("PAC-103", "01:00", 2)
        control("outage")
        val operation = ordered()
        accepted(operation, state("pending", "uncertain", 3, 5) + mapOf("circuitOpen" to true, "circuitRevision" to 1))
        control("pause")
        waiting("PAC-902", "01:00", 5)
        assertEquals(mapOf("paused" to true), body(control("restore")))

        assignments.reconciled = { id ->
            accepted(id, state("pending", "uncertain", 3, 6) + mapOf("circuitOpen" to false, "circuitRevision" to 2))
            GatewayAnswer(200, state("pending", "uncertain", 3, 6) + mapOf("operationId" to id, "probePerformed" to true))
        }
        assertEquals(mapOf("paused" to true, "operationId" to operation, "probePerformed" to true), body(control("reconcile")))
        assertEquals(mapOf("paused" to false), body(control("resume")))

        val after = queue()
        assertEquals(listOf(false, false), listOf(after["paused"], after["circuitOpen"]))
        assertEquals(visit("PAC-902"), after["nextEligibleVisitId"])
        assertEquals(listOf("pending", false), item("PAC-103").let { listOf(it["boxStatus"], it["eligible"]) })
        assertEquals(6, order(operation).version)
    }

    @Test
    fun scn027_withoutADefinitiveClosureThereIsNeverAnotherOrder() {
        waiting("PAC-103", "01:00", 2)
        val operation = ordered()
        uncertain(operation)
        val before = queue()
        val closed = state("pending", "sealed_absent", 3, 6) + ("closureId" to "fence-1")
        // No bed system can guarantee a closure, so one that arrives anyway does not end the doubt.
        assertCode(409, "result_conflict", result(operation, closed))
        assignments.reconciled = { GatewayAnswer(200, closed + ("operationId" to it)) }
        assertCode(503, "assignments_unavailable", control("reconcile"))
        for ((order, closure) in listOf(operation to "fence-1", operation to "fence-2", "op-unknown" to "fence-1")) {
            assertCode(409, "closure_not_proven", control("reauthorize", order, closure))
        }
        for (order in listOf(operation, "op-unknown")) {
            assertCode(409, "closure_unavailable", orders.simulate(session, "seal-$order", "sealed_absent", order))
        }
        assertEquals(emptyList<Any>(), assignments.modes, "nobody is asked for what it cannot do")
        assertEquals(before, queue())

        assertCode(409, "no_eligible_visit", dispatch())
        control("pause")
        control("resume")
        advance(7200)
        start()
        assertCode(409, "no_eligible_visit", dispatch())
        assertEquals(listOf("uncertain"), rows(queue(), "pendingOperations").map { it["resolution"] })
        assertEquals(1, alerts("pending_box").size)
        assertEquals(1, stored().size)
        assertEquals(listOf("none>processing", "processing>pending"), steps(operation))
    }

    // The controls that ask Asignaciones

    @Test
    fun scn036_theAnswerOfAProbeBelongsToItsActionAndASilenceDoesNot() {
        waiting("PAC-103", "01:00", 2)
        assertEquals(mapOf("paused" to false), body(control("reconcile")), "without orders there is nothing to ask")
        val operation = ordered()
        uncertain(operation)
        val early = mapOf("code" to "probe_not_due", "retryAfterSeconds" to 17)
        assignments.reconciled = { GatewayAnswer(409, early) }
        val refused = control("reconcile", key = "probe-1")
        assertEquals(409 to early, refused.status to body(refused))
        assertNull(ContractSchema.fault("post", "/api/v1/control", 409, body(refused)))

        val lost = mapOf("code" to "probe_failed", "probePerformed" to true, "operationId" to operation)
        assignments.reconciled = { GatewayAnswer(503, lost) }
        assertEquals(early, body(control("reconcile", key = "probe-1")), "the action was already answered")
        assertEquals(1, assignments.checks.size)
        assertEquals(503 to lost, control("reconcile", key = "probe-2").let { it.status to body(it) })
        assertNull(ContractSchema.fault("post", "/api/v1/control", 503, lost))
        assertEquals(lost, body(control("reconcile", key = "probe-2")))
        assertEquals(2, assignments.checks.size)

        assignments.reconciled = { GatewayAnswer(409, mapOf("code" to "probe_in_progress")) }
        assertCode(409, "probe_in_progress", control("reconcile", key = "probe-3"))
        assignments.reconciled = { GatewayAnswer(503, mapOf("code" to "beds_unavailable")) }
        assertCode(503, "beds_unavailable", control("reconcile", key = "probe-3"))
        assignments.reachable = false
        assertCode(503, "assignments_unavailable", control("reconcile", key = "probe-3"))
        assignments.reachable = true
        assignments.reconciled = { GatewayAnswer(200, state("reserved", "confirmed", 3, 6, "BOX-01") + ("operationId" to it)) }
        assertEquals(mapOf("paused" to false), body(control("reconcile", key = "probe-3")), "without a probe there is no proof of one")
        assertEquals("reserved", shown(operation)["status"])
    }

    @Test
    fun theReconciliationAsksForEachDoubtInTurn() {
        waiting("PAC-103", "01:00", 2)
        waiting("PAC-104", "01:10", 4)
        val first = ordered().also { uncertain(it) }
        val second = ordered().also { uncertain(it) }
        assignments.reconciled = { GatewayAnswer(200, state("pending", "uncertain", 3, 5) + ("operationId" to it)) }
        repeat(3) { control("reconcile") }
        assertEquals(listOf(first, second, first), assignments.checks)
    }

    @Test
    fun theSimulatorChangesOnlyWhenAsignacionesAgrees() {
        waiting("PAC-103", "01:00", 2)
        val reply = orders.simulate(session, "mode-1", "fail_twice", null)
        assertEquals(200 to mapOf("mode" to "fail_twice"), reply.status to body(reply))
        assertEquals("fail_twice", queue()["simulationMode"])
        val revision = revision()
        assertEquals(reply.body, orders.simulate(session, "mode-1", "fail_twice", null).body)
        assertCode(409, "idempotency_conflict", orders.simulate(session, "mode-1", "success", null))
        assertEquals(1 to revision, assignments.modes.size to revision())

        control("outage")
        control("outage")
        control("restore")
        control("restore")
        assertEquals("fail_twice", queue()["simulationMode"], "the outage ends in the mode it started from")

        assignments.reachable = false
        assertCode(503, "assignments_unavailable", orders.simulate(session, "mode-2", "offline", null))
        assertCode(503, "assignments_unavailable", control("outage"))
        assertEquals("fail_twice", queue()["simulationMode"])
    }

    /** The outage ends in the mode it found. A run that the simulation already took offline has none to go back to. */
    @Test
    fun anOutageOfARunAlreadyOfflineLeavesItToTheSimulation() {
        waiting("PAC-103", "01:00", 2)
        assertEquals(200, orders.simulate(session, "mode-1", "offline", null).status)
        assertEquals(mapOf("paused" to false), body(control("outage")))
        assertEquals(mapOf("paused" to false), body(control("restore")))
        assertEquals(listOf("offline"), assignments.modes, "nothing to ask: the run is already down")
        assertEquals(RunControl(mode = "offline"), stores.events.transaction { stores.orders.control(run) })

        assertEquals(200, orders.simulate(session, "mode-2", "normal", null).status)
        control("outage")
        control("restore")
        assertEquals(listOf("offline", "normal", "offline", "normal"), assignments.modes)
        assertEquals("normal", queue()["simulationMode"])
    }

    @Test
    fun anOrderOfAnotherRunIsNotVisible() {
        waiting("PAC-103", "01:00", 2)
        val operation = ordered()
        val other = newSession()
        stores.enroll(other, "$run-other")
        assertEquals(404, orders.order(other, operation).status, "another session")
        assertEquals(404, orders.order(session, "op-unknown").status)
        stores.startRun(session, "$run-next")
        assertEquals(404, orders.order(session, operation).status, "an earlier run of the session")
        assertCode(401, "session_required", orders.order(newSession(), operation))
    }

    // The session of the actions

    @Test
    fun aKeyOfTheSessionKeepsItsAnswerWhenTheSessionStartsAnotherRun() {
        waiting("PAC-103", "01:00", 2)
        val seen = revision()
        val first = dispatch("tab-1", revision = seen)
        assertEquals(202, first.status, first.body)
        stores.startRun(session, "$run-next")

        assertEquals(first.body, dispatch("tab-1", revision = seen).body, "a retry is answered from the record of the session")
        assertCode(409, "idempotency_conflict", orders.control(session, "tab-1", "pause", null, null))
        assertCode(409, "stale_dispatch", dispatch("tab-2", revision = seen))
        assertEquals(1, stored().size)
        assertEquals(emptyList<Order>(), stores.events.transaction { stores.orders.orders("$run-next") })
    }

    @Test
    fun aKeyAnEventOfTheSessionUsedIsNotAnOrder() {
        waiting("PAC-103", "01:00", 2)
        assertCode(409, "idempotency_conflict", dispatch("event-visit-PAC-103"))
        assertCode(409, "idempotency_conflict", control("pause", key = "event-triage-PAC-103"))
        assertEquals(emptyList<Order>(), stored())
        assertFalse(stores.events.transaction { stores.orders.control(run) }.paused)
    }

    @Test
    fun whatAsignacionesAcceptedStaysWithTheRunItWasAskedAbout() {
        waiting("PAC-103", "01:00", 2)
        assignments.whileSimulating = { stores.startRun(session, "$run-next") }
        val reply = orders.simulate(session, "mode-1", "fail_twice", null)

        assertEquals(200 to mapOf("mode" to "fail_twice"), reply.status to body(reply))
        assertEquals(listOf(run), assignments.simulatedRuns)
        assertEquals("fail_twice", stores.events.transaction { stores.orders.control(run) }.mode)
        assertEquals(RunControl().mode, stores.events.transaction { stores.orders.control("$run-next") }.mode)
        assertEquals(reply.body, orders.simulate(session, "mode-1", "fail_twice", null).body)
    }

    @Test
    fun anOutageStaysWithTheRunItWasAskedAbout() {
        waiting("PAC-103", "01:00", 2)
        assignments.whileSimulating = { stores.startRun(session, "$run-next") }
        val reply = control("outage", key = "outage-1")

        assertEquals(200 to mapOf("paused" to false), reply.status to body(reply))
        assertEquals(listOf(run), assignments.simulatedRuns)
        assertEquals(RunControl(mode = "offline", beforeOutage = "normal"), stores.events.transaction { stores.orders.control(run) })
        assertEquals(RunControl(), stores.events.transaction { stores.orders.control("$run-next") })
        assertEquals(reply.body, control("outage", key = "outage-1").body)
        assertEquals(listOf(run), assignments.simulatedRuns, "a retry is answered from the record")
    }

    @Test
    fun theEndOfAnOutageStaysWithTheRunItWasAskedAbout() {
        waiting("PAC-103", "01:00", 2)
        control("outage")
        assignments.whileSimulating = { stores.startRun(session, "$run-next") }
        val reply = control("restore", key = "restore-1")

        assertEquals(200 to mapOf("paused" to false), reply.status to body(reply))
        assertEquals(listOf(run, run), assignments.simulatedRuns)
        assertEquals(RunControl(), stores.events.transaction { stores.orders.control(run) })
        assertEquals(RunControl(), stores.events.transaction { stores.orders.control("$run-next") })
        assertEquals(reply.body, control("restore", key = "restore-1").body)
    }

    @Test
    fun aReconciliationStaysWithTheRunItWasAskedAbout() {
        waiting("PAC-103", "01:00", 2)
        val operation = ordered()
        uncertain(operation)
        assignments.whileReconciling = { stores.startRun(session, "$run-next") }
        assignments.reconciled = { GatewayAnswer(200, state("reserved", "confirmed", 3, 6, "BOX-01") + ("operationId" to it)) }
        val reply = control("reconcile", key = "check-1")

        assertEquals(200 to mapOf("paused" to false), reply.status to body(reply))
        assertEquals(listOf(operation), assignments.checks)
        assertEquals(listOf("reserved", "confirmed", "BOX-01"), order(operation).let { listOf(it.status.wire, it.resolution.wire, it.box) })
        assertEquals(1, order(operation).checks)
        assertEquals(emptyList<Order>(), stores.events.transaction { stores.orders.orders("$run-next") })
        assertEquals(reply.body, control("reconcile", key = "check-1").body)
        assertEquals(listOf(operation), assignments.checks, "a retry is answered from the record")
    }

    @Test
    fun aSessionWithoutARunActsOnNothing() {
        val nobody = newSession()
        assertCode(401, "session_required", orders.dispatch(nobody, "key-1", run, 0))
        assertCode(401, "session_required", orders.control(nobody, "key-2", "pause", null, null))
        assertCode(401, "session_required", orders.simulate(nobody, "key-3", "offline", null))
        assertEquals(emptyList<String>(), assignments.modes)
        assertFalse(stores.events.transaction { stores.orders.control(run) }.paused)
    }
}
