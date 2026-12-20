package dev.urgencia.app

import java.time.Instant
import java.time.OffsetDateTime
import java.util.UUID
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import tools.jackson.databind.json.JsonMapper

/**
 * The explicit cases of the criteria, as the console starts them: each one opens a run of its own for the session, and
 * the evidence of that run is calculated from its public projections. The expected values are written here, apart
 * from the ones in the code, and every document is checked against the public contract on the way.
 */
@Tag("acceptance")
@OptIn(RequiresOwnedRun::class)
class CaseRunAcceptanceTest {
    private val clock = EventScenariosTest.Ticking(Instant.parse("2026-12-17T12:00:00Z"))
    private val events = EventProcessorTest.MemoryStore()
    private val orderStore = MemoryOrderStore()
    private val recorder = QueueRecorder(QueueScenariosTest.MemoryQueueStore(), orderStore)
    private val processor = EventProcessor(events, clock, recorder)
    private val reading = QueueService(events, recorder, clock)
    private val assignments = OrderScenariosTest.FakeAssignments()
    private val cases = CaseRecorder(MemoryCaseStore())
    private val orders = OrderService(events, recorder, orderStore, assignments, clock, cases)
    private val opening = RunOpening { who ->
        events.directory.add(who, "run-" + UUID.randomUUID().toString().take(8))
        requireNotNull(events.directory.active(who))
    }
    private var transactions = 0
    private var between: Pair<Int, () -> Unit>? = null

    /** The store of the case service, which lets a test act as another page right after one of its transactions. */
    private val watched: EventStore = object : EventStore by events {
        override fun <T> transaction(work: () -> T): T = events.transaction(work).also {
            transactions += 1
            val waiting = between
            if (waiting != null && waiting.first == transactions) waiting.second()
        }
    }
    private val service = CaseService(processor, watched, recorder, cases, orders, reading, clock, opening)
    private val json = JsonMapper()
    private val session = (UUID.randomUUID().toString() + UUID.randomUUID().toString()).replace("-", "").take(64)
    private var keys = 0

    @BeforeEach
    fun enroll() {
        events.directory.add(session, "run-first")
    }

    // What the tests do

    private fun start(name: String, key: String = "case-key-${++keys}"): Reply = service.run(session, key, name)

    private fun runOf(reply: Reply): String {
        assertEquals(202, reply.status, reply.body)
        return json.readTree(reply.body).get("runId").asString()
    }

    private fun evidence(runId: String): Map<String, Any?> = requireNotNull(service.of(runId)).also {
        assertNull(ContractSchema.fault("Evidence", it), "the evidence of $runId against the contract")
    }

    @Suppress("UNCHECKED_CAST")
    private fun rows(document: Map<String, Any?>, name: String) = document[name] as List<Map<String, Any?>>

    /** The checks of an evidence as `name=observed`, and each one passed. */
    private fun observed(evidence: Map<String, Any?>): List<String> = rows(evidence, "checks").map {
        assertEquals(true, it["passed"], "${it["name"]}: expected ${it["expected"]} and observed ${it["observed"]}")
        "${it["name"]}=${it["observed"]}"
    }

    private fun metrics(evidence: Map<String, Any?>) = (evidence["history"] as Map<*, *>)["metrics"] as Map<*, *>

    private fun at(time: String): Instant = OffsetDateTime.parse("2026-12-16T$time:00-03:00").toInstant()

    /** The order that the case made, told to Asignaciones as the delivery does. */
    private fun operationOf(runId: String): String {
        val operation = requireNotNull(rows(reading.queueOfRun(runId), "items").single()["operationId"]) as String
        assertTrue(orders.tell(runId, operation))
        return operation
    }

    private fun answer(runId: String, operation: String, state: Map<String, Any?>) {
        val visit = "visit-103"
        val reply = orders.result(operation, linkedMapOf<String, Any?>("runId" to runId, "visitId" to visit) + state)
        assertEquals(204, reply.status, reply.body)
    }

    // The queue cases

    @Test
    fun ca1_theQueueOfTheIsolatedCaseKeepsTheOrderOfTheReference() {
        val evidence = evidence(runOf(start("CA1")))

        assertEquals("passed", evidence["status"])
        assertEquals(listOf("live", "case", "CA1"), listOf(evidence["mode"], evidence["source"], evidence["caseId"]))
        assertEquals(listOf("order=PAC-103,PAC-104,PAC-101,PAC-102", "categories=2,3,3,4"), observed(evidence))
        assertEquals(4, rows(evidence["queue"] as Map<String, Any?>, "items").size)
    }

    @Test
    fun scn034_theExcessIsTheSameInTwoReadingsWithoutMovingTheClock() {
        val runId = runOf(start("CA1"))
        val first = metrics(evidence(runId))
        val second = metrics(evidence(runId))

        assertEquals(listOf(3, 9900), listOf(first["overdueVisits"], first["excessSeconds"]))
        assertEquals(first, second, "reading again adds nothing")
    }

    @Test
    fun ca2_theVisitThatWaitedTwiceItsTargetRisesOneCategoryWithItsReason() {
        val evidence = evidence(runOf(start("CA2")))

        assertEquals("passed", evidence["status"])
        assertEquals(
            listOf(
                "patientId=PAC-104", "category=3", "originalCategory=4", "waitSeconds=14700", "escalations=1",
                "reason=escalada de C4 a C3: espera 245 min > 2 x 120 min",
            ),
            observed(evidence),
        )
    }

    @Test
    fun ca3_aRepeatedEventIsOneDuplicateAndAddsNoTransition() {
        val evidence = evidence(runOf(start("CA3")))

        assertEquals("passed", evidence["status"])
        assertEquals(listOf("duplicates=1", "visits=1", "transitions=2", "overdueAlerts=1"), observed(evidence))
    }

    @Test
    fun ca4_aDischargeBeforeTheTriageIsRefusedAndTheVisitKeepsWaitingForIt() {
        val evidence = evidence(runOf(start("CA4")))

        assertEquals("passed", evidence["status"])
        assertEquals(listOf("rejected=1", "waitingTriage=1", "transitions=1"), observed(evidence))
        val refused = rows(evidence["history"] as Map<String, Any?>, "items").single { it["kind"] == "rejected" }
        assertEquals("invalid_transition", refused["reason"])
        assertTrue(rows(evidence["queue"] as Map<String, Any?>, "items").isEmpty(), "a visit without triage is not in the queue")
    }

    @Test
    fun r7_fiveWaitingInC3GiveTheTwoSaturationAlertsOfTheReference() {
        val evidence = evidence(runOf(start("R7")))

        assertEquals("passed", evidence["status"])
        assertEquals(listOf("alerts=10:55,11:55"), observed(evidence))
    }

    // The turn of a case

    @Test
    fun aCaseRunsInATurnOfItsOwnAndDoesNotMixWithTheTurnItFound() {
        val reply = processor.record(session, "first-arrival", IncomingEvent("visit-901", "PAC-901", EventKind.ARRIVAL, at("08:00"), null, null))
        assertEquals(200, reply.status)
        val before = reading.queueOfRun("run-first")

        val runId = runOf(start("CA1"))

        assertNotEquals("run-first", runId)
        assertEquals(runId, events.activeRun(session)?.runId, "the new turn is the active one")
        assertEquals(before, reading.queueOfRun("run-first"), "the earlier turn is as it was")
        val shown = evidence(runId)["queue"] as Map<String, Any?>
        assertEquals(emptyList<Any?>(), rows(shown, "waitingTriage"))
        assertFalse(rows(shown, "items").any { it["patientId"] == "PAC-901" })
    }

    @Test
    fun aRepeatedRequestAnswersTheSameRunAndOpensNoOther() {
        val first = start("CA3", "same-key")
        val again = start("CA3", "same-key")

        assertEquals(first.body, again.body)
        assertEquals(2, events.directory.of(session).size, "the first turn and the one of the case")
        assertEquals(409, start("CA4", "same-key").status, "the key belongs to the case that used it")
        assertEquals("{\"code\":\"idempotency_conflict\"}", start("CA4", "same-key").body)
        assertEquals(2, events.directory.of(session).size)
    }

    @Test
    fun aNameThatIsNotACaseOpensNothing() {
        val reply = start("CA9")

        assertEquals(404, reply.status)
        assertEquals("{\"code\":\"not_found\"}", reply.body)
        assertEquals(1, events.directory.of(session).size)
        assertEquals(401, service.run("0".repeat(64), "key-x", "CA1").status, "without a session there is no turn")
    }

    // The day of the official package

    @Test
    fun theDayWithoutItsPackageIsBlockedWithItsReasonAndIsNeverAccredited() {
        val runId = runOf(start("jornada"))
        val evidence = evidence(runId)

        assertEquals(
            listOf("blocked", "Falta el archivo de jornada.", "replay", "case", "jornada"),
            listOf(evidence["status"], evidence["reason"], evidence["mode"], evidence["source"], evidence["caseId"]),
        )
        assertFalse("checks" in evidence, "a blocked case has no check that passes")
        assertEquals("replay", reading.queueOfRun(runId)["mode"])
        val refused = processor.record(session, "late-event", IncomingEvent("visit-902", "PAC-902", EventKind.ARRIVAL, at("08:00"), null, null))
        assertEquals(409, refused.status, "the blocked turn is read-only")
        assertEquals("{\"code\":\"replay_read_only\"}", refused.body)
    }

    // The cases that order a box

    @Test
    fun scn005_ca5OrdersOneBoxWithThreeAttemptsUnderOneKeyAndEndsReserved() {
        val runId = runOf(start("CA5"))

        assertEquals(listOf("fail_twice"), assignments.modes)
        assertEquals(listOf(runId), assignments.simulatedRuns, "the mode is for the turn of the case")
        assertEquals("processing", evidence(runId)["status"], "the order has no answer yet")
        val operation = operationOf(runId)
        answer(runId, operation, OrderScenariosTest.state("processing", "processing", 1, 2))
        assertEquals("processing", evidence(runId)["status"], "an attempt is not an end")
        answer(runId, operation, OrderScenariosTest.state("processing", "processing", 2, 3))
        answer(runId, operation, OrderScenariosTest.state("processing", "processing", 3, 4))
        answer(runId, operation, OrderScenariosTest.state("reserved", "confirmed", 3, 5, "BOX-01"))

        val evidence = evidence(runId)

        assertEquals("passed", evidence["status"])
        assertEquals(
            listOf("attempts=3", "retries=2", "distinctKeys=1", "reservations=1", "pendingAlerts=0", "status=reserved"),
            observed(evidence),
        )
    }

    @Test
    fun theFirstReadingAfterCareStartsStillShowsTheOriginalCaseOutcome() {
        val runId = runOf(start("CA5"))
        val operation = operationOf(runId)
        answer(runId, operation, OrderScenariosTest.state("reserved", "confirmed", 3, 5, "BOX-01"))
        val revision = reading.queueOfRun(runId)["revision"]
        val start = IncomingEvent("start-103", "PAC-103", EventKind.CARE_START, at("01:10"), null, "BOX-01")
        assertEquals(200, processor.record(session, "care", start).status)
        assertEquals(1, rows(reading.queueOfRun(runId), "inCare").size)
        val proof = evidence(runId)
        assertEquals("passed", proof["status"])
        assertEquals(revision, proof["revision"])
    }

    @Test
    fun scn006_ca6LeavesTheVisitPendingAndVisibleWithOneAlertAndNoReservation() {
        val runId = runOf(start("CA6"))

        assertEquals(listOf("offline"), assignments.modes)
        val operation = operationOf(runId)
        answer(runId, operation, OrderScenariosTest.state("processing", "processing", 1, 2))
        answer(runId, operation, OrderScenariosTest.state("processing", "processing", 2, 3))
        answer(runId, operation, OrderScenariosTest.state("processing", "processing", 3, 4))
        answer(runId, operation, OrderScenariosTest.state("pending", "uncertain", 3, 5))

        val evidence = evidence(runId)

        assertEquals("passed", evidence["status"])
        assertEquals(
            listOf(
                "attempts=3", "retries=2", "distinctKeys=1", "reservations=0", "pendingAlerts=1", "status=pending",
                "resolution=uncertain", "visible=true",
            ),
            observed(evidence),
        )
    }

    @Test
    fun manualCareAndAnotherArrivalLeaveThePendingCaseEvidenceIntact() {
        val runId = runOf(start("CA6"))
        answer(runId, operationOf(runId), OrderScenariosTest.state("pending", "uncertain", 3, 5))
        val proof = evidence(runId)
        assertEquals("passed", proof["status"])
        val care = IncomingEvent("manual", "PAC-103", EventKind.CARE_START, at("01:10"), null, "BOX-2")
        val arrival = IncomingEvent("next", "PAC-999", EventKind.ARRIVAL, at("01:11"), null, null)
        assertEquals(200, processor.record(session, "manual", care).status)
        assertEquals(200, processor.record(session, "next", arrival).status)
        assertEquals(proof, evidence(runId))
    }

    @Test
    fun aCaseIsNotAcceptedWhileCamasDoesNotConfirmItsModeAndTheSameKeyOrdersTheBoxOnceItDoes() {
        assignments.reachable = false

        val refused = start("CA5", "five")

        assertEquals(503, refused.status, refused.body)
        assertEquals("{\"code\":\"assignments_unavailable\"}", refused.body)
        val runId = events.directory.of(session).last().runId
        assertEquals(2, events.directory.of(session).size, "the turn of the case is open")
        assertNull(rows(reading.queueOfRun(runId), "items").single()["operationId"], "and has no order")
        assertEquals("processing", evidence(runId)["status"])

        assignments.reachable = true
        val accepted = start("CA5", "five")

        assertEquals(runId, runOf(accepted), "the same key answers the same turn")
        assertEquals(2, events.directory.of(session).size, "and opens no other")
        assertEquals(listOf("fail_twice", "fail_twice"), assignments.modes)
        assertTrue(operationOf(runId).isNotBlank(), "the order exists now")
        assertEquals(runId, runOf(start("CA5", "five")), "a later repetition answers from its records")
        assertEquals(listOf("fail_twice", "fail_twice"), assignments.modes, "and asks Camas nothing")
    }

    @Test
    fun aCaseIsNotAcceptedWhileTheRefusalOfTheDispatchLastsAndTheSameKeyOrdersTheBoxAfterIt() {
        // Another page pauses the dispatches while Camas takes the mode.
        assignments.whileSimulating = { assertEquals(200, orders.control(session, "pause-key", "pause", null, null).status) }

        val held = start("CA6", "six")

        assignments.whileSimulating = {}
        assertEquals(503, held.status, held.body)
        assertEquals("{\"code\":\"assignments_unavailable\"}", held.body)
        val runId = events.directory.of(session).last().runId
        assertNull(rows(reading.queueOfRun(runId), "items").single()["operationId"], "a paused run takes no order")
        assertEquals(503, start("CA6", "six").status, "the pause still refuses it")
        assertEquals(listOf("offline"), assignments.modes, "the mode of the first try is kept under its key")

        assertEquals(200, orders.control(session, "resume-key", "resume", null, null).status)

        assertEquals(runId, runOf(start("CA6", "six")))
        assertTrue(operationOf(runId).isNotBlank())
        assertEquals(2, events.directory.of(session).size)
    }

    @Test
    fun aCaseThatLosesItsTurnBeforeItsModeIsNotAcceptedAndNoOtherTurnTakesTheMode() {
        between = 1 to { events.directory.add(session, "run-other") }

        val reply = start("CA5", "five")

        assertEquals(emptyList<String>(), assignments.simulatedRuns, "the mode reached no turn")
        assertEquals(503, reply.status, reply.body)
        assertEquals("{\"code\":\"assignments_unavailable\"}", reply.body)
        assertEquals(503, start("CA5", "five").status, "the turn of the case is not the active one, so no order can be placed")
        assertEquals(emptyList<String>(), assignments.simulatedRuns)
        assertEquals(emptyList<Any?>(), rows(reading.queueOfRun("run-other"), "items"), "the turn of another page got nothing")
    }

    @Test
    fun theModeOfACaseReachesItsOwnTurnWhenAnotherPageOpensOneBetweenTheStepsOfTheOrder() {
        between = 2 to { events.directory.add(session, "run-other") }

        val reply = start("CA6", "six")

        val runId = events.directory.of(session)[1].runId
        assertEquals(listOf(runId), assignments.simulatedRuns, "the mode is for the turn of the case, not for the active one")
        assertEquals(503, reply.status, reply.body)
        assertEquals(503, start("CA6", "six").status, "the order of a turn that is not the active one is not placed")
        assertEquals(listOf(runId), assignments.simulatedRuns)
        assertEquals(emptyList<Any?>(), rows(reading.queueOfRun("run-other"), "items"), "the turn of another page got nothing")
    }

    @Test
    fun scn035_twoCasesInTheSameSessionDoNotAddTheirAttemptsOrTheirVisits() {
        val reserved = runOf(start("CA5"))
        val first = operationOf(reserved)
        listOf(
            OrderScenariosTest.state("processing", "processing", 1, 2), OrderScenariosTest.state("processing", "processing", 2, 3),
            OrderScenariosTest.state("processing", "processing", 3, 4), OrderScenariosTest.state("reserved", "confirmed", 3, 5, "BOX-01"),
        ).forEach { answer(reserved, first, it) }
        val pending = runOf(start("CA6"))
        val second = operationOf(pending)
        listOf(
            OrderScenariosTest.state("processing", "processing", 1, 2), OrderScenariosTest.state("processing", "processing", 2, 3),
            OrderScenariosTest.state("processing", "processing", 3, 4), OrderScenariosTest.state("pending", "uncertain", 3, 5),
        ).forEach { answer(pending, second, it) }

        assertEquals(listOf("attempts=3", "retries=2"), observed(evidence(pending)).take(2))
        assertEquals(listOf("attempts=3", "retries=2"), observed(evidence(reserved)).take(2), "the first turn keeps its own count")
        assertEquals(1, rows(evidence(pending)["queue"] as Map<String, Any?>, "items").size)
        assertNotEquals(first, second)
    }

    @Test
    fun aCaseThatEndsAsAnotherOneIsFailedWithAReasonAndNeverPassed() {
        val runId = runOf(start("CA5"))
        val operation = operationOf(runId)
        answer(runId, operation, OrderScenariosTest.state("processing", "processing", 1, 2))
        answer(runId, operation, OrderScenariosTest.state("processing", "processing", 2, 3))
        answer(runId, operation, OrderScenariosTest.state("processing", "processing", 3, 4))
        answer(runId, operation, OrderScenariosTest.state("pending", "uncertain", 3, 5))

        val evidence = evidence(runId)

        assertEquals("failed", evidence["status"])
        assertTrue((evidence["reason"] as String).isNotBlank())
        assertEquals(listOf("reservations", "pendingAlerts", "status"), rows(evidence, "checks").filter { it["passed"] == false }.map { it["name"] })
    }

    @Test
    fun aLateConfirmationEndsTheDoubtOfCa5AndItsEvidenceIsTheConfirmedOne() {
        val runId = runOf(start("CA5"))
        val operation = operationOf(runId)
        answer(runId, operation, OrderScenariosTest.state("pending", "uncertain", 3, 5))
        assertEquals("failed", evidence(runId)["status"])
        answer(runId, operation, OrderScenariosTest.state("reserved", "confirmed", 3, 6, "BOX-01"))
        val proof = evidence(runId)
        assertEquals("passed", proof["status"])
        val arrival = IncomingEvent("next", "PAC-999", EventKind.ARRIVAL, at("01:11"), null, null)
        assertEquals(200, processor.record(session, "next", arrival).status)
        assertEquals(proof, evidence(runId))
    }

    @Test
    fun aRunThatIsNotACaseKeepsNoCaseEvidence() {
        assertNull(service.of("run-first"))
    }
}
