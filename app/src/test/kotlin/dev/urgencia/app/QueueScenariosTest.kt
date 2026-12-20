package dev.urgencia.app

import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.json.JsonMapper

/**
 * The queue of a live shift (SCN-001, SCN-002, SCN-007, SCN-016 to SCN-019, SCN-034): order, waits, limits, rises,
 * alerts and the advance of the clock, driven by hand. The scenarios are written once and run over each storage: the
 * in-memory one in `test` and PostgreSQL in `postgresTest`. A restart builds new services over the stored rows.
 * Every event is synthetic and dated in the day of the run.
 */
@Tag("queue")
@OptIn(RequiresOwnedRun::class)
abstract class QueueScenariosTest {
    /** Everything the queue decided, kept in memory. */
    class MemoryQueueStore : QueueStore, EventProcessorTest.MemoryStore.Restorable {
        private val profiles = HashMap<String, RunProfile>()
        private val alerts = HashMap<String, MutableList<AlertRecord>>()
        private val escalations = HashMap<String, MutableList<EscalationRecord>>()
        private val corrections = HashMap<String, MutableList<CorrectionRecord>>()
        private val snapshots = HashMap<String, MutableMap<String, String>>()

        override fun checkpoint(): () -> Unit {
            val profiles = HashMap(profiles)
            val alerts = HashMap(alerts.mapValues { ArrayList(it.value) })
            val escalations = HashMap(escalations.mapValues { ArrayList(it.value) })
            val corrections = HashMap(corrections.mapValues { ArrayList(it.value) })
            val snapshots = HashMap(snapshots.mapValues { LinkedHashMap(it.value) })
            return {
                this.profiles.clear()
                this.profiles.putAll(profiles)
                this.alerts.clear()
                this.alerts.putAll(alerts)
                this.escalations.clear()
                this.escalations.putAll(escalations)
                this.corrections.clear()
                this.corrections.putAll(corrections)
                this.snapshots.clear()
                this.snapshots.putAll(snapshots)
            }
        }

        override fun profile(runId: String): RunProfile? = profiles[runId]

        override fun open(runId: String, profile: RunProfile) {
            profiles[runId] = profile
        }

        override fun records(runId: String) = QueueRecords(
            alerts[runId].orEmpty().toList(), escalations[runId].orEmpty().toList(), corrections[runId].orEmpty().toList(),
        )

        override fun add(runId: String, alert: AlertRecord) {
            alerts.getOrPut(runId) { ArrayList() }.add(alert)
        }

        override fun add(runId: String, escalation: EscalationRecord) {
            escalations.getOrPut(runId) { ArrayList() }.add(escalation)
        }

        override fun add(runId: String, correction: CorrectionRecord) {
            corrections.getOrPut(runId) { ArrayList() }.add(correction)
        }

        override fun snapshots(runId: String): Map<String, String> = snapshots[runId].orEmpty().toMap()

        override fun snapshot(runId: String, name: String, document: String) {
            snapshots.getOrPut(runId) { LinkedHashMap() }[name] = document
        }
    }

    /** What a storage under test gives the scenarios: the events, the records of the queue and the runs of the sessions. */
    interface Storage {
        val events: EventStore
        val records: QueueStore

        /** How a session opens another run, which becomes its active one. */
        val opening: RunOpening

        /** Makes [session] exist with [runId] as its only run. */
        fun enroll(session: String, runId: String)

        /** The ids of the runs of [session], the first one first. */
        fun runsOf(session: String): List<String>
    }

    /** The events, the queue records and the runs of the sessions in memory, which roll back together as one database. */
    class MemoryStorage : Storage {
        private val store = EventProcessorTest.MemoryStore()
        private val queueRecords = MemoryQueueStore().also(store::enlist)

        override val events: EventStore get() = store
        override val records: QueueStore get() = queueRecords
        override val opening = RunOpening { session ->
            store.directory.add(session, "run-" + UUID.randomUUID().toString().take(8))
            requireNotNull(store.directory.active(session))
        }

        override fun enroll(session: String, runId: String) = store.directory.add(session, runId)

        override fun runsOf(session: String): List<String> = store.directory.of(session).map { it.runId }

        /** Whether the run has a row of its own, which only a lock creates. */
        fun has(runId: String): Boolean = store.has(runId)
    }

    protected val clock = EventScenariosTest.Ticking(Instant.parse("2026-12-17T12:00:00Z"))
    protected val run = "run-" + UUID.randomUUID().toString().take(8)
    protected lateinit var processor: EventProcessor
    protected lateinit var service: QueueService
    protected lateinit var scenarios: QueueScenarios
    private val json = JsonMapper()
    private var keys = 0

    /** The storage under test. Calling it again must find what the earlier calls stored. */
    protected abstract fun storage(): Storage

    private lateinit var storage: Storage
    private val sessions = HashMap<String, String>()

    protected open fun close() {}

    @BeforeEach
    fun start() = build()

    @AfterEach
    fun stop() = close()

    protected fun restart() {
        close()
        build()
    }

    private fun build() {
        storage = storage()
        val recorder = QueueRecorder(storage.records)
        processor = EventProcessor(storage.events, clock, recorder)
        service = QueueService(storage.events, recorder, clock)
        scenarios = QueueScenarios(processor)
    }

    /** The session that owns [runId], which a first write makes exist with that run as its active one. */
    protected fun sessionOf(runId: String): String = sessions.getOrPut(runId) {
        (UUID.randomUUID().toString() + UUID.randomUUID().toString()).replace("-", "").take(64).also { storage.enroll(it, runId) }
    }

    /** An instant of the day of the run, as `HH:mm` or `HH:mm:ss`, in Santiago time. */
    protected fun at(time: String): Instant =
        OffsetDateTime.parse("2026-12-16T${if (time.length == 5) "$time:00" else time}-03:00").toInstant()

    protected fun wire(time: String): String = HistoryView.wire(at(time))

    private fun visit(patient: String) = "visit-" + patient.removePrefix("PAC-")

    protected fun send(event: IncomingEvent, runId: String = run, key: String = "key-${++keys}"): Reply {
        val reply = processor.record(sessionOf(runId), key, event)
        assertEquals(200, reply.status, event.eventId)
        return reply
    }

    protected fun arrive(patient: String, time: String, runId: String = run) =
        send(IncomingEvent(visit(patient), patient, EventKind.ARRIVAL, at(time), null, null), runId)

    protected fun triage(patient: String, time: String, category: Int, runId: String = run) =
        send(IncomingEvent("triage-" + visit(patient).removePrefix("visit-"), patient, EventKind.TRIAGE, at(time), category, null), runId)

    protected fun begin(patient: String, time: String, runId: String = run) = send(
        IncomingEvent("start-" + visit(patient).removePrefix("visit-"), patient, EventKind.CARE_START, at(time), null, "BOX-$patient"), runId,
    )

    protected fun finish(patient: String, time: String, runId: String = run) = send(
        IncomingEvent("end-" + visit(patient).removePrefix("visit-"), patient, EventKind.DISCHARGE, at(time), null, null), runId,
    )

    /** The patient arrives five minutes before the triage and is triaged at [time]. */
    protected fun waiting(patient: String, time: String, category: Int, runId: String = run) {
        arrive(patient, wall(at(time).minusSeconds(300)), runId)
        triage(patient, time, category, runId)
    }

    private fun wall(instant: Instant): String {
        val moved = instant.atOffset(ZoneOffset.ofHours(-3))
        return "%02d:%02d".format(moved.hour, moved.minute)
    }

    protected fun now(runId: String = run): Instant = OffsetDateTime.parse(queue(runId)["simulatedAt"] as String).toInstant()

    /** Moves the clock of the shift to [time] by one advance. */
    protected fun advanceTo(time: String, runId: String = run): Reply =
        service.advance(sessionOf(runId), "advance-${++keys}", Duration.between(now(runId), at(time)).seconds)

    protected fun queue(runId: String = run): Map<String, Any?> = service.queueOfRun(runId)

    protected fun alerts(runId: String = run): Map<String, Any?> = service.alertsOfRun(runId)

    protected fun history(runId: String = run): Map<String, Any?> = processor.historyOfRun(runId)

    @Suppress("UNCHECKED_CAST")
    protected fun rows(document: Map<String, Any?>, name: String): List<Map<String, Any?>> = document[name] as List<Map<String, Any?>>

    protected fun number(row: Map<String, Any?>, name: String): Long = (row[name] as Number).toLong()

    protected fun patients(document: Map<String, Any?>): List<Any?> = rows(document, "items").map { it["patientId"] }

    protected fun item(document: Map<String, Any?>, patient: String): Map<String, Any?> =
        rows(document, "items").single { it["patientId"] == patient }

    /** The alerts of one type as `patient at` pairs, in the order they are listed. */
    protected fun alertsOf(type: String, runId: String = run): List<Pair<Any?, Any?>> =
        rows(alerts(runId), "items").filter { it["type"] == type }.map { it["patientId"] to it["at"] }

    protected fun saturations(runId: String = run): List<Any?> = alertsOf("saturation", runId).map { it.second }

    protected fun escalationsOf(runId: String = run): List<Map<String, Any?>> =
        rows(history(runId), "transitions").filter { it["reason"] == "wait_above_double_target" }

    protected fun code(reply: Reply): String? = json.readTree(reply.body).get("code")?.asString()

    /** The isolated case of the criteria: four people with their triage before 11:05. */
    protected fun isolatedCase(runId: String = run) {
        arrive("PAC-104", "06:55", runId)
        triage("PAC-104", "07:00", 4, runId)
        arrive("PAC-101", "09:55", runId)
        triage("PAC-101", "10:00", 3, runId)
        arrive("PAC-102", "10:00", runId)
        triage("PAC-102", "10:05", 4, runId)
        arrive("PAC-103", "10:15", runId)
        triage("PAC-103", "10:20", 2, runId)
    }

    // SCN-001: the isolated case read at 11:05.

    @Test
    fun scn001_theQueueIsOrderedByEffectiveCategoryThenTriageThenArrival() {
        isolatedCase()
        assertEquals(200, advanceTo("11:05").status)

        val queue = queue()

        assertEquals(listOf("PAC-103", "PAC-104", "PAC-101", "PAC-102"), patients(queue))
        val items = rows(queue, "items")
        assertEquals(listOf(2, 3, 3, 4), items.map { it["category"] })
        assertEquals(listOf(2, 4, 3, 4), items.map { it["originalCategory"] })
        assertEquals(listOf(2700L, 14_700L, 3900L, 3600L), items.map { number(it, "waitSeconds") })
        assertEquals(listOf(2100L, 7500L, 300L, 0L), items.map { number(it, "excessSeconds") })
        assertEquals(listOf(600L, 7200L, 3600L, 7200L), items.map { number(it, "targetSeconds") })
        assertEquals(listOf(false, true, false, false), items.map { it["escalated"] })
        assertEquals(listOf("visit-103", "visit-104", "visit-101", "visit-102"), items.map { it["visitId"] })
        assertEquals(wire("10:20"), items.first()["triageAt"])
        assertEquals("visit-103", queue["nextEligibleVisitId"])
    }

    @Test
    fun scn001_theQueueHasTheKeysOfTheContract() {
        isolatedCase()
        advanceTo("11:05")

        val queue = queue()

        assertEquals(
            setOf(
                "revision", "items", "runId", "serverTime", "simulatedAt", "paused", "simulationMode", "waitingTriage", "inCare",
                "pendingOperations", "nextEligibleVisitId", "mode", "circuitOpen",
            ),
            queue.keys,
        )
        assertEquals(run, queue["runId"])
        assertEquals(wire("11:05"), queue["simulatedAt"])
        assertEquals("live", queue["mode"])
        assertEquals("normal", queue["simulationMode"])
        assertEquals(false, queue["paused"])
        assertEquals(false, queue["circuitOpen"])
        assertEquals(emptyList<Any?>(), queue["pendingOperations"])
        val keys = setOf(
            "patientId", "originalCategory", "category", "waitSeconds", "excessSeconds", "escalated", "boxStatus", "visitId", "box",
            "triageAt", "targetSeconds", "escalationReason", "escalatedAt", "eligible", "reason",
        )
        for (row in rows(queue, "items")) {
            assertEquals(keys, row.keys)
            assertEquals("unassigned", row["boxStatus"])
            assertNull(row["box"])
            assertEquals(true, row["eligible"])
        }
        val plain = item(queue, "PAC-101")
        assertNull(plain["reason"])
        assertNull(plain["escalatedAt"])
        assertNull(plain["escalationReason"])
    }

    @Test
    fun scn001_aPersonWhoHasArrivedButNotBeenTriagedWaitsOutsideTheQueue() {
        arrive("PAC-201", "09:00")
        waiting("PAC-202", "09:30", 3)

        val queue = queue()

        assertEquals(listOf("PAC-202"), patients(queue))
        val outside = rows(queue, "waitingTriage").single()
        assertEquals(setOf("visitId", "patientId", "arrivedAt"), outside.keys)
        assertEquals("PAC-201", outside["patientId"])
        assertEquals("visit-201", outside["visitId"])
        assertEquals(wire("09:00"), outside["arrivedAt"])
    }

    @Test
    fun scn001_aTieOnTheTriageInstantGoesToTheEarlierArrival() {
        arrive("PAC-301", "09:50")
        arrive("PAC-302", "09:55")
        triage("PAC-302", "10:00", 3)
        triage("PAC-301", "10:00", 3)

        assertEquals(listOf("PAC-301", "PAC-302"), patients(queue()))
    }

    @Test
    fun scn001_withinACategoryTheEarlierTriageGoesFirstEvenAfterALaterArrival() {
        arrive("PAC-311", "09:50")
        arrive("PAC-312", "09:55")
        triage("PAC-312", "10:00", 3)
        triage("PAC-311", "10:05", 3)

        assertEquals(listOf("PAC-312", "PAC-311"), patients(queue()))
    }

    @Test
    fun scn001_aSecondReadOfTheSameCutIsTheSameAndStoresNothing() {
        isolatedCase()
        advanceTo("11:05")
        val first = queue()
        val alerts = alerts()
        val history = history()

        assertEquals(first, queue())
        assertEquals(alerts, alerts())
        assertEquals(history, history())
        restart()
        assertEquals(first, queue())
        assertEquals(alerts, alerts())
        assertEquals(history, history())
    }

    // SCN-002: PAC-104 rises once, and the reason is the text of the example.

    @Test
    fun scn002_theReasonOfTheRiseIsLiteralAtTheCut() {
        isolatedCase()
        advanceTo("11:05")

        val rose = item(queue(), "PAC-104")

        assertEquals(3, rose["category"])
        assertEquals(4, rose["originalCategory"])
        assertEquals(true, rose["escalated"])
        assertEquals(14_700L, number(rose, "waitSeconds"))
        assertEquals("escalada de C4 a C3: espera 245 min > 2 x 120 min", rose["reason"])
        assertEquals("wait_above_double_target", rose["escalationReason"])
        // The instant of detection is kept apart from the wait at the cut.
        assertEquals(wire("11:00:01"), rose["escalatedAt"])
    }

    @Test
    fun scn002_theRiseHappensOneSecondAfterTwiceTheTargetAndNotBefore() {
        isolatedCase()
        advanceTo("11:00:00")

        val before = item(queue(), "PAC-104")
        assertEquals(4, before["category"])
        assertEquals(false, before["escalated"])
        assertNull(before["reason"])
        assertEquals(emptyList<Any?>(), escalationsOf())

        advanceTo("11:00:01")

        val after = item(queue(), "PAC-104")
        assertEquals(3, after["category"])
        assertEquals(true, after["escalated"])
        assertEquals("escalada de C4 a C3: espera 241 min > 2 x 120 min", after["reason"])
        assertEquals(wire("11:00:01"), after["escalatedAt"])
        assertEquals(1, escalationsOf().size)
        assertEquals(listOf("PAC-103", "PAC-104", "PAC-101", "PAC-102"), patients(queue()))
    }

    @Test
    fun scn002_theRiseIsOneTransitionWithTheNextSequenceAndOneItemOfTheHistory() {
        isolatedCase()
        advanceTo("11:05")
        advanceTo("12:00")

        val history = history()

        val transitions = rows(history, "transitions")
        assertEquals((1L..9L).toList(), transitions.map { number(it, "sequence") })
        assertEquals(
            mapOf(
                "runId" to run, "visitId" to "visit-104", "sequence" to 9L, "at" to wire("11:00:01"), "subject" to "visit",
                "fromState" to "C4", "toState" to "C3", "reason" to "wait_above_double_target", "correlationId" to "timer-9",
            ),
            transitions.last().mapValues { (_, value) -> if (value is Int) value.toLong() else value },
        )
        val risen = rows(history, "items").filter { it["kind"] == "escalation" }
        assertEquals(
            listOf(mapOf("at" to wire("11:00:01"), "kind" to "escalation", "patientId" to "PAC-104", "reason" to "wait_above_double_target")),
            risen,
        )
    }

    // SCN-034: three people over their original target and 9900 seconds of excess, read twice.

    @Test
    fun scn034_theCutHasThreeExcessesAndNinetyNineHundredSecondsAgainstTheOriginalTarget() {
        isolatedCase()
        advanceTo("11:05")

        val metrics = history()["metrics"] as Map<*, *>
        assertEquals(3, (metrics["overdueVisits"] as Number).toInt())
        assertEquals(9900L, (metrics["excessSeconds"] as Number).toLong())
        assertEquals(0, (metrics["attempts"] as Number).toInt())
        assertEquals(0, (metrics["retries"] as Number).toInt())
        assertEquals(9900L, rows(queue(), "items").sumOf { number(it, "excessSeconds") })
        assertEquals(3, rows(queue(), "items").count { number(it, "excessSeconds") > 0 })
        assertEquals(9, rows(history(), "transitions").size)
        assertEquals(metrics, history()["metrics"])
    }

    @Test
    fun scn034_theExcessGrowsAtTheSecondAfterTheTargetAndAStartTakesTheVisitOutOfTheSum() {
        isolatedCase()
        advanceTo("11:00:00")
        // PAC-101 is exactly at its target of 3600 seconds, so it is not over it yet.
        assertEquals(0L, number(item(queue(), "PAC-101"), "excessSeconds"))
        advanceTo("11:00:01")
        assertEquals(1L, number(item(queue(), "PAC-101"), "excessSeconds"))

        advanceTo("11:05")
        begin("PAC-103", "11:05")

        val metrics = history()["metrics"] as Map<*, *>
        assertEquals(2, (metrics["overdueVisits"] as Number).toInt())
        assertEquals(7800L, (metrics["excessSeconds"] as Number).toLong())
        assertEquals(listOf("PAC-104", "PAC-101", "PAC-102"), patients(queue()))
    }

    // SCN-016: the first second over the target of each category, and a single alert for it.

    @Test
    fun scn016_aStartAtTheTargetHasNoAlertAndOneSecondLaterItHasOne() {
        val targets = mapOf(1 to 0L, 2 to 600L, 3 to 3600L, 4 to 7200L, 5 to 14_400L)
        for ((category, target) in targets) {
            arrive("PAC-ON-$category", "07:55")
            arrive("PAC-LATE-$category", "07:55")
            triage("PAC-ON-$category", "08:00", category)
            triage("PAC-LATE-$category", "08:00", category)
        }
        val starts = targets.flatMap { (category, target) ->
            listOf(
                at("08:00:00").plusSeconds(target) to "PAC-ON-$category",
                at("08:00:00").plusSeconds(target + 1) to "PAC-LATE-$category",
            )
        }.sortedBy { it.first }
        for ((instant, patient) in starts) {
            send(IncomingEvent("start-$patient", patient, EventKind.CARE_START, instant, null, "BOX-$patient"))
        }

        val late = alertsOf("overdue")

        assertEquals((1..5).map { "PAC-LATE-$it" }, late.map { it.first })
        assertEquals(
            listOf("08:00:01", "08:10:01", "09:00:01", "10:00:01", "12:00:01").map(::wire),
            late.map { it.second },
        )
        val inCare = rows(queue(), "inCare").associateBy { it["patientId"] }
        for ((category, target) in targets) {
            assertEquals(target, number(inCare.getValue("PAC-ON-$category"), "waitSeconds"))
            assertEquals(0L, number(inCare.getValue("PAC-ON-$category"), "excessSeconds"))
            assertEquals(1L, number(inCare.getValue("PAC-LATE-$category"), "excessSeconds"))
        }
    }

    @Test
    fun scn016_theAlertOfAnOverdueVisitIsEmittedOnceHoweverOftenTheClockMoves() {
        waiting("PAC-A", "10:00", 2)
        advanceTo("10:10:00")
        assertEquals(emptyList<Any?>(), alertsOf("overdue"))

        advanceTo("10:10:01")
        advanceTo("10:30")
        advanceTo("12:00")
        restart()
        advanceTo("13:00")

        assertEquals(listOf("PAC-A" to wire("10:10:01")), alertsOf("overdue"))
    }

    // SCN-017: C3 to C5 rise once, when they pass twice their target.

    @Test
    fun scn017_c3ToC5RiseOnceAtTheSecondOverTwiceTheirTargetAndC1AndC2NeverRise() {
        for ((patient, category) in listOf("PAC-R1" to 1, "PAC-R2" to 2, "PAC-R3" to 3, "PAC-R4" to 4, "PAC-R5" to 5)) {
            waiting(patient, "06:00", category)
        }
        val risen = { patient: String -> item(queue(), patient)["escalated"] }

        advanceTo("08:00:00")
        assertEquals(false, risen("PAC-R3"))
        advanceTo("08:00:01")
        assertEquals(true, risen("PAC-R3"))
        assertEquals(2, item(queue(), "PAC-R3")["category"])
        advanceTo("10:00:00")
        assertEquals(false, risen("PAC-R4"))
        advanceTo("10:00:01")
        assertEquals(true, risen("PAC-R4"))
        assertEquals(3, item(queue(), "PAC-R4")["category"])
        advanceTo("14:00:00")
        assertEquals(false, risen("PAC-R5"))
        advanceTo("14:00:01")
        assertEquals(true, risen("PAC-R5"))
        assertEquals(4, item(queue(), "PAC-R5")["category"])
        advanceTo("22:00:00")

        val queue = queue()
        assertEquals(listOf(1, 2, 2, 3, 4), rows(queue, "items").map { it["category"] })
        assertEquals(listOf(false, false), listOf("PAC-R1", "PAC-R2").map { item(queue, it)["escalated"] })
        val rises = escalationsOf()
        assertEquals(listOf("visit-R3", "visit-R4", "visit-R5"), rises.map { it["visitId"] })
        assertEquals(listOf("C3" to "C2", "C4" to "C3", "C5" to "C4"), rises.map { it["fromState"] to it["toState"] })
        assertEquals(listOf(wire("08:00:01"), wire("10:00:01"), wire("14:00:01")), rises.map { it["at"] })
    }

    @Test
    fun scn017_aRiseAtTheInstantOfTheCareStartIsRecordedBeforeTheStartClosesTheWait() {
        waiting("PAC-S", "06:00", 3)

        begin("PAC-S", "08:00:01")

        val transitions = rows(history(), "transitions")
        assertEquals(listOf("none", "waiting_triage", "C3", "waiting"), transitions.map { it["fromState"] })
        assertEquals(listOf("waiting_triage", "waiting", "C2", "in_care"), transitions.map { it["toState"] })
        assertEquals(listOf(1L, 2L, 3L, 4L), transitions.map { number(it, "sequence") })
        assertEquals("wait_above_double_target", transitions[2]["reason"])
        assertEquals("inicio_atencion", transitions[3]["reason"])
        val care = rows(queue(), "inCare").single()
        assertEquals(2, care["category"])
        assertEquals(3, care["originalCategory"])
        assertEquals(true, care["escalated"])
        assertEquals(7201L, number(care, "waitSeconds"))
        assertEquals(3601L, number(care, "excessSeconds"))
        assertEquals(wire("08:00:01"), care["escalatedAt"])
        assertEquals("wait_above_double_target", care["escalationReason"])
    }

    @Test
    fun scn017_aStartAtTwiceTheTargetDoesNotRise() {
        waiting("PAC-S", "06:00", 3)

        begin("PAC-S", "08:00:00")

        assertEquals(emptyList<Any?>(), escalationsOf())
        val care = rows(queue(), "inCare").single()
        assertEquals(3, care["category"])
        assertEquals(false, care["escalated"])
        assertNull(care["escalatedAt"])
        assertNull(care["escalationReason"])
    }

    // SCN-018: a triage dated long before the clock is detected when it is received.

    @Test
    fun scn018_aTriageReceivedAfterTheLimitIsDetectedAtReceptionWithItsWait() {
        arrive("PAC-Z", "12:05")
        arrive("PAC-L", "09:55")
        assertEquals(wire("12:05"), queue()["simulatedAt"])

        triage("PAC-L", "10:00", 3)

        val late = item(queue(), "PAC-L")
        assertEquals(2, late["category"])
        assertEquals(true, late["escalated"])
        assertEquals(7500L, number(late, "waitSeconds"))
        assertEquals("escalada de C3 a C2: espera 125 min > 2 x 60 min", late["reason"])
        assertEquals(wire("12:05"), late["escalatedAt"])
        assertEquals(listOf("PAC-L" to wire("12:05")), alertsOf("overdue"))
        val rises = escalationsOf()
        assertEquals(1, rises.size)
        assertEquals(wire("12:05"), rises.single()["at"])
        assertEquals(wire("12:05"), queue()["simulatedAt"])
    }

    @Test
    fun aLateStartAtTheDoubleTargetCorrectsTheCategoryButKeepsTheAuditTrail() {
        waiting("PAC-A", "10:00", 3)
        arrive("PAC-Q", "12:05")
        assertEquals(true, item(queue(), "PAC-A")["escalated"])
        begin("PAC-A", "12:00")
        val care = rows(queue(), "inCare").single()
        assertEquals(7200L, number(care, "waitSeconds"))
        assertEquals(3, care["category"])
        assertEquals(false, care["escalated"])
        assertNull(care["escalatedAt"])
        assertNull(care["escalationReason"])
        assertEquals(1, escalationsOf().size)
        assertEquals(1, rows(history(), "items").count { it["kind"] == "wait_correction" })
    }

    // SCN-019: the alert stays and one correction is noted when the start turns out to be earlier.

    @Test
    fun scn019_aLateStartKeepsTheAlertAndNotesOneCorrectionWithTheRealWait() {
        waiting("PAC-A", "10:00", 2)
        arrive("PAC-Q", "10:15")
        assertEquals(listOf("PAC-A" to wire("10:10:01")), alertsOf("overdue"))

        begin("PAC-A", "10:09")

        assertEquals(listOf("PAC-A" to wire("10:10:01")), alertsOf("overdue"))
        val corrections = rows(history(), "items").filter { it["kind"] == "wait_correction" }
        assertEquals(
            listOf(
                mapOf(
                    "at" to wire("10:15"), "kind" to "wait_correction", "patientId" to "PAC-A", "visitId" to "visit-A",
                    "eventId" to "start-A", "reason" to "late_care_start: wait 540 s",
                ),
            ),
            corrections,
        )
        val care = rows(queue(), "inCare").single()
        assertEquals(540L, number(care, "waitSeconds"))
        assertEquals(0L, number(care, "excessSeconds"))
        assertEquals(wire("10:15"), queue()["simulatedAt"])
        val metrics = history()["metrics"] as Map<*, *>
        assertEquals(0, (metrics["overdueVisits"] as Number).toInt())
        assertEquals(0L, (metrics["excessSeconds"] as Number).toLong())
    }

    @Test
    fun scn019_theCorrectionIsNotedOnceEvenWhenTheStartIsRepeatedOrTheVisitCloses() {
        waiting("PAC-A", "10:00", 2)
        arrive("PAC-Q", "10:15")
        val start = IncomingEvent("start-A", "PAC-A", EventKind.CARE_START, at("10:09"), null, "BOX-A")
        send(start)

        assertEquals("duplicate", JsonMapper().readTree(send(start).body).get("outcome").asString())
        finish("PAC-A", "10:20")
        restart()

        assertEquals(1, rows(history(), "items").count { it["kind"] == "wait_correction" })
        assertEquals(listOf("PAC-A" to wire("10:10:01")), alertsOf("overdue"))
    }

    @Test
    fun scn019_aStartThatIsReallyLateIsNotACorrection() {
        waiting("PAC-A", "10:00", 2)

        begin("PAC-A", "10:10:01")

        assertEquals(0, rows(history(), "items").count { it["kind"] == "wait_correction" })
        assertEquals(1L, number(rows(queue(), "inCare").single(), "excessSeconds"))
        assertEquals(1, alertsOf("overdue").size)
    }

    @Test
    fun scn019_aStartDatedExactlyAtTheTargetCorrectsTheAlert() {
        waiting("PAC-A", "10:00", 2)
        arrive("PAC-Q", "10:15")

        begin("PAC-A", "10:10")

        assertEquals(listOf("late_care_start: wait 600 s"), correctionReasons())
    }

    @Test
    fun scn019_aStartDatedExactlyAtTheLimitCorrectsTheRise() {
        waiting("PAC-A", "10:00", 3)
        arrive("PAC-Q", "12:05")
        assertEquals(1, rows(history(), "items").count { it["kind"] == "escalation" })

        begin("PAC-A", "12:00")

        assertEquals(listOf("late_care_start: wait 7200 s"), correctionReasons())
    }

    @Test
    fun aDischargeTakesTheVisitOutOfCare() {
        waiting("PAC-A", "10:00", 2)
        waiting("PAC-B", "10:00", 2)
        begin("PAC-A", "10:05")
        begin("PAC-B", "10:06")

        finish("PAC-A", "10:30")

        assertEquals(listOf("PAC-B"), rows(queue(), "inCare").map { it["patientId"] })
    }

    @Test
    fun aStartInABoxThatAnotherVisitHoldsIsAConflict() {
        waiting("PAC-A", "10:00", 2)
        waiting("PAC-B", "10:00", 2)
        begin("PAC-A", "10:05")

        send(IncomingEvent("start-B", "PAC-B", EventKind.CARE_START, at("10:06"), null, "BOX-PAC-A"))

        assertEquals(mapOf("PAC-A" to false, "PAC-B" to true), rows(queue(), "inCare").associate { it["patientId"] to it["conflict"] })
    }

    private fun correctionReasons(): List<Any?> = rows(history(), "items").filter { it["kind"] == "wait_correction" }.map { it["reason"] }

    // SCN-007: five effective C3 at 10:55, repeated at most every 3600 seconds while they stay.

    /** Four C3 since 10:30, a fifth at 10:55, a sixth at 11:00, two starts at 11:10 and another C3 at 11:20. */
    private fun saturatedMorning(runId: String = run) {
        for (n in 1..4) waiting("PAC-C$n", "10:30", 3, runId)
        waiting("PAC-C5", "10:55", 3, runId)
        waiting("PAC-C6", "11:00", 3, runId)
        begin("PAC-C1", "11:10", runId)
        begin("PAC-C2", "11:10", runId)
        waiting("PAC-C7", "11:20", 3, runId)
    }

    @Test
    fun scn007_theAlertComesWhenTheFifthC3ArrivesAndAgainAfterAnHourWhileTheyStay() {
        saturatedMorning()
        assertEquals(listOf(wire("10:55")), saturations())

        advanceTo("11:55:00")
        assertEquals(listOf(wire("10:55"), wire("11:55")), saturations())

        advanceTo("12:20")
        assertEquals(listOf(wire("10:55"), wire("11:55")), saturations())
    }

    @Test
    fun scn007_aSingleAdvanceAcrossTheHourEmitsTheRepeatAtItsOwnInstant() {
        saturatedMorning()

        advanceTo("12:20")

        assertEquals(listOf(wire("10:55"), wire("11:55")), saturations())
        assertEquals(1, rows(alerts(), "items").count { it["type"] == "saturation" && it["at"] == wire("11:55") })
    }

    @Test
    fun scn007_aDipBelowFiveAndBackDoesNotAlertBeforeTheHourIsOver() {
        saturatedMorning()

        // Five again at 11:20 after four at 11:10, but only 25 minutes after the alert.
        assertEquals(listOf(wire("10:55")), saturations())
        assertEquals(5, rows(queue(), "items").count { it["category"] == 3 })
    }

    @Test
    fun scn007_theRisesOfTheCountReachTheEndOfTheAlerts() {
        saturatedMorning()
        advanceTo("12:20")

        // C3, C4 and C5 that rise leave the C3 count, so the repeat of 12:55 does not come.
        advanceTo("13:30")

        assertEquals(listOf(wire("10:55"), wire("11:55")), saturations())
        assertEquals(0, rows(queue(), "items").count { it["category"] == 3 })
        assertEquals(5, rows(queue(), "items").count { it["category"] == 2 })
    }

    @Test
    fun scn007_theSaturationAlertHasNoPatientAndTheOverdueOnesDo() {
        saturatedMorning()
        advanceTo("11:55:00")

        val items = rows(alerts(), "items")

        for (alert in items) {
            val kinds = if (alert["type"] == "saturation") setOf("type", "at") else setOf("type", "at", "patientId")
            assertEquals(kinds, alert.keys)
        }
        assertEquals(
            setOf("items", "runId", "revision", "serverTime", "simulatedAt", "mode"),
            alerts().keys,
        )
        assertEquals("live", alerts()["mode"])
        assertEquals(wire("11:55"), alerts()["simulatedAt"])
    }

    /** Four C3 of 10:40 and a C4 of 07:00 that becomes C3 at 11:00:01. */
    private fun fourC3AndOneAboutToRise(runId: String = run) {
        waiting("PAC-OLD", "07:00", 4, runId)
        for (n in 1..4) waiting("PAC-B$n", "10:40", 3, runId)
    }

    @Test
    fun scn007_theRiseThatCompletesFiveC3AlertsAtItsOwnInstant() {
        fourC3AndOneAboutToRise()
        assertEquals(emptyList<Any?>(), saturations())

        advanceTo("11:05")

        assertEquals(listOf(wire("11:00:01")), saturations())
        assertEquals(5, rows(queue(), "items").count { it["category"] == 3 })
    }

    @Test
    fun scn007_aC3ThatStartsInTheBatchOfTheRiseLeavesFourAndNoAlert() {
        fourC3AndOneAboutToRise()

        begin("PAC-B1", "11:00:01")

        assertEquals(emptyList<Any?>(), saturations())
        assertEquals(1, escalationsOf().size)
        val transitions = rows(history(), "transitions")
        // The rise is recorded before the start closes the wait of the other visit.
        assertEquals(listOf("wait_above_double_target", "inicio_atencion"), transitions.takeLast(2).map { it["reason"] })
        assertEquals(4, rows(queue(), "items").count { it["category"] == 3 })
    }

    @Test
    fun scn007_aVisitCountsForTheSaturationUntilItsCareStarts() {
        // A reserved or pending visit has not started care either, so it stays waiting and in the count.
        for (n in 1..5) waiting("PAC-W$n", "10:00", 3)

        assertEquals(listOf(wire("10:00")), saturations())
        begin("PAC-W1", "10:30")
        advanceTo("11:30")
        assertEquals(listOf(wire("10:00")), saturations())
    }

    // SCN-001 and the alert of the duplicate: one overdue alert with or without the repeated triage.

    @Test
    fun scn001_theOverdueAlertIsTheSameWithOneTriageOrWithTheTriageRepeated() {
        val repeated = "$run-repeated"
        waiting("PAC-A", "10:00", 3)
        waiting("PAC-A", "10:00", 3, repeated)
        val triage = IncomingEvent("triage-A", "PAC-A", EventKind.TRIAGE, at("10:00"), 3, null)
        val again = send(triage, repeated)
        assertEquals("duplicate", JsonMapper().readTree(again.body).get("outcome").asString())

        advanceTo("11:05")
        advanceTo("11:05", repeated)

        assertEquals(listOf("PAC-A" to wire("11:00:01")), alertsOf("overdue"))
        assertEquals(alertsOf("overdue"), alertsOf("overdue", repeated))
        assertEquals(1, rows(history(repeated), "items").count { it["kind"] == "duplicate" && it["eventId"] == "triage-A" })
        assertEquals(0, rows(history(), "items").count { it["kind"] == "duplicate" })
        assertEquals(rows(history(), "transitions").size, rows(history(repeated), "transitions").size)
    }

    // The advance of the clock.

    @Test
    fun anAdvanceMovesTheClockByExactlyThoseSecondsAndAddsNoTransition() {
        waiting("PAC-A", "10:00", 3)
        val before = queue()
        val transitions = rows(history(), "transitions")

        val reply = service.advance(sessionOf(run), "advance-a", 7201)

        assertEquals(200, reply.status)
        val body = JsonMapper().readTree(reply.body)
        assertEquals(wire("12:00:01"), body.get("now").asString())
        assertEquals((before["revision"] as Int) + 1, body.get("revision").asInt())
        assertEquals(setOf("now", "revision"), body.propertyNames().toSet())
        val after = queue()
        assertEquals(number(item(before, "PAC-A"), "waitSeconds") + 7201, number(item(after, "PAC-A"), "waitSeconds"))
        assertEquals(wire("12:00:01"), after["simulatedAt"])
        assertEquals(transitions.size + 1, rows(history(), "transitions").size)
        assertEquals(1, escalationsOf().size)
    }

    @Test
    fun anAdvanceRetriedUnderItsKeyAnswersTheSameOnceAndAnotherBodyConflicts() {
        waiting("PAC-A", "10:00", 3)
        val first = service.advance(sessionOf(run), "advance-a", 600)
        val revision = queue()["revision"]

        val again = service.advance(sessionOf(run), "advance-a", 600)

        assertEquals(first.body, again.body)
        assertEquals(200, again.status)
        assertEquals(revision, queue()["revision"])
        restart()
        assertEquals(first.body, service.advance(sessionOf(run), "advance-a", 600).body)
        assertEquals(409, service.advance(sessionOf(run), "advance-a", 601).status)
        assertEquals("idempotency_conflict", code(service.advance(sessionOf(run), "advance-a", 601)))
        assertEquals(wire("10:10"), queue()["simulatedAt"])
    }

    @Test
    fun scn034_anAdvanceOfMoreThanADayAnswers422AndChangesNothing() {
        isolatedCase()
        advanceTo("11:05")
        val queue = queue()
        val alerts = alerts()
        val history = history()

        val refused = service.advance(sessionOf(run), "advance-big", 86_401)

        assertEquals(422, refused.status)
        assertEquals("clock_advance_exceeded", code(refused))
        assertEquals(queue, queue())
        assertEquals(alerts, alerts())
        assertEquals(history, history())
        // The refusal is stored under its key, so a retry answers the same and the key stays bound to it.
        assertEquals(refused.body, service.advance(sessionOf(run), "advance-big", 86_401).body)
        assertEquals(409, service.advance(sessionOf(run), "advance-big", 60).status)
        assertEquals(200, service.advance(sessionOf(run), "advance-day", 86_400).status)
    }

    @Test
    fun theSecondsOfAnAdvanceAreAWholeNumberFromOneToADay() {
        waiting("PAC-A", "10:00", 3)
        val queue = queue()

        for (seconds in listOf(null, 0L, -1L, -86_400L)) {
            val refused = service.advance(sessionOf(run), "advance-bad", seconds)
            assertEquals(422, refused.status, "$seconds")
            assertEquals("invalid_seconds", code(refused))
        }

        assertEquals(queue, queue())
        // An invalid request leaves its key free.
        assertEquals(200, service.advance(sessionOf(run), "advance-bad", 1).status)
        assertEquals(200, service.advance(sessionOf(run), "advance-one-day", 86_400).status)
    }

    @Test
    fun theAdvancesStopAtFortyEightHoursFromTheOriginOfTheShift() {
        assertEquals(200, service.advance(sessionOf(run), "day-1", 86_400).status)
        assertEquals(200, service.advance(sessionOf(run), "day-2", 86_400).status)

        val refused = service.advance(sessionOf(run), "day-3", 1)

        assertEquals(422, refused.status)
        assertEquals("clock_horizon_exceeded", code(refused))
        assertEquals(HistoryView.wire(RunClock.ORIGIN + RunClock.HORIZON), queue()["simulatedAt"])
        assertEquals(2, queue()["revision"])
    }

    @Test
    fun anAdvanceAndAnEventCannotShareAnIdempotencyKey() {
        val event = IncomingEvent("visit-A", "PAC-A", EventKind.ARRIVAL, at("10:00"), null, null)
        send(event, key = "shared")

        assertEquals(409, service.advance(sessionOf(run), "shared", 60).status)
        assertEquals(1, queue()["revision"])
    }

    @Test
    fun anAdvanceCreatesTheRunOfAShiftThatHadNoEvents() {
        val fresh = "$run-fresh"
        assertEquals(wire("00:00"), queue(fresh)["simulatedAt"])
        assertEquals(0, queue(fresh)["revision"])

        assertEquals(200, service.advance(sessionOf(fresh), "first", 3600).status)

        assertEquals(wire("01:00"), queue(fresh)["simulatedAt"])
        assertEquals(1, queue(fresh)["revision"])
        assertTrue(queue(fresh)["serverTime"] is String)
    }

    // The shift survives a restart, and the clock of the shift is its own.

    @Test
    fun theRisesAndAlertsOfAShiftSurviveARestartAndTheSequenceGoesOn() {
        isolatedCase()
        advanceTo("11:05")
        val queue = queue()
        val alerts = alerts()
        val history = history()

        restart()

        assertEquals(queue, queue())
        assertEquals(alerts, alerts())
        assertEquals(history, history())
        begin("PAC-103", "11:06")
        val transitions = rows(history(), "transitions")
        assertEquals((1L..10L).toList(), transitions.map { number(it, "sequence") })
        assertEquals(1, escalationsOf().size)
        assertEquals(3, alertsOf("overdue").size)
    }

    @Test
    fun aRiseAndItsAlertsDoNotLeakIntoAnotherShift() {
        isolatedCase()
        advanceTo("11:05")
        val other = "$run-other"

        waiting("PAC-104", "07:00", 4, other)

        assertEquals(emptyList<Any?>(), alertsOf("overdue", other))
        assertEquals(emptyList<Any?>(), escalationsOf(other))
        assertEquals(listOf("PAC-104"), patients(queue(other)))
        assertEquals(wire("07:00"), queue(other)["simulatedAt"])
        assertTrue(escalationsOf().isNotEmpty())
    }

    // A write that commits between the reads of a request must not show in its answer.

    /** A queue store that runs [during] once, just before the first read of the records of the run. */
    private fun spyingOnRecords(records: QueueStore, during: () -> Unit): QueueStore {
        var pending: (() -> Unit)? = during
        return object : QueueStore by records {
            override fun records(runId: String): QueueRecords {
                pending?.let {
                    pending = null
                    it()
                }
                return records.records(runId)
            }
        }
    }

    @Test
    fun scn034_theAlertsAreThoseOfTheRevisionAnsweredWhenAnAdvanceCommitsBetweenTheReads() {
        isolatedCase()
        advanceTo("10:59")
        val reader = QueueService(storage.events, QueueRecorder(spyingOnRecords(storage.records) { service.advance(sessionOf(run), "late-advance", 360) }), clock)

        val document = reader.alertsOfRun(run)

        val revision = number(document, "revision")
        assertTrue(revision == 9L || revision == 10L, "revision $revision")
        assertEquals(if (revision == 9L) 2 else 3, rows(document, "items").size)
        assertEquals(wire(if (revision == 9L) "10:59" else "11:05"), document["simulatedAt"])
    }

    @Test
    fun scn034_theHistoryIsThatOfTheRevisionAnsweredWhenAnAdvanceCommitsBetweenTheReads() {
        isolatedCase()
        advanceTo("10:59")
        val recorder = QueueRecorder(spyingOnRecords(storage.records) { service.advance(sessionOf(run), "late-advance", 360) })

        val document = EventProcessor(storage.events, clock, recorder).historyOfRun(run)

        val revision = number(document, "revision")
        assertTrue(revision == 9L || revision == 10L, "revision $revision")
        assertEquals(if (revision == 9L) 8 else 9, rows(document, "transitions").size)
        assertEquals(if (revision == 9L) 0 else 1, rows(document, "items").count { it["kind"] == "escalation" })
    }

    // The correlation of a rise is one identifier of the contract, which holds at most 128 characters.

    @Test
    fun theCorrelationOfARiseFitsTheContractEvenForTheLongestVisitId() {
        val longest = "v".repeat(128)
        send(IncomingEvent(longest, "PAC-L", EventKind.ARRIVAL, at("06:55"), null, null))
        send(IncomingEvent("triage-long", "PAC-L", EventKind.TRIAGE, at("07:00"), 4, null))

        advanceTo("11:00:01")

        val rise = escalationsOf().single()
        assertEquals(longest, rise["visitId"])
        assertEquals("timer-${rise["sequence"]}", rise["correlationId"])
        assertTrue((rise["correlationId"] as String).length <= 128)
    }

    // The scenarios a session can start besides the empty one: what the new run holds when it begins.

    /** A document of [runId] with the id of the run replaced, so two runs that did the same give the same text. */
    private fun anonymous(document: Map<String, Any?>, runId: String): String = json.writeValueAsString(document).replace(runId, "RUN")

    @Test
    fun scn001_theQueueScenarioStartsAtElevenFiveWithTheFourPeopleOfTheIsolatedCase() {
        val started = "$run-queue"
        sessionOf(started)
        isolatedCase()
        advanceTo("11:05")

        scenarios.load(started, "queue")

        assertEquals(wire("11:05"), queue(started)["simulatedAt"])
        assertEquals(listOf("PAC-103", "PAC-104", "PAC-101", "PAC-102"), patients(queue(started)))
        assertEquals(listOf(2700L, 14_700L, 3900L, 3600L), rows(queue(started), "items").map { number(it, "waitSeconds") })
        assertEquals(listOf(2100L, 7500L, 300L, 0L), rows(queue(started), "items").map { number(it, "excessSeconds") })
        assertEquals("live", queue(started)["mode"])
        assertEquals(anonymous(queue(), run), anonymous(queue(started), started))
        assertEquals(anonymous(alerts(), run), anonymous(alerts(started), started))
        assertEquals(anonymous(history(), run), anonymous(history(started), started))
        assertEquals(1, escalationsOf(started).size)
        assertEquals(
            "escalada de C4 a C3: espera 245 min > 2 x 120 min",
            item(queue(started), "PAC-104")["reason"],
        )
    }

    @Test
    fun scn007_theSaturationScenarioStartsAtTenFiftyFiveWithFiveC3AndTheAlertOfTheFifth() {
        val started = "$run-saturation"
        sessionOf(started)
        for ((patient, time) in listOf("PAC-201" to "10:30", "PAC-202" to "10:35", "PAC-203" to "10:40", "PAC-204" to "10:45", "PAC-205" to "10:55")) {
            waiting(patient, time, 3)
        }

        scenarios.load(started, "saturation")

        assertEquals(wire("10:55"), queue(started)["simulatedAt"])
        assertEquals(5, patients(queue(started)).size)
        assertEquals(listOf(wire("10:55")), saturations(started))
        assertEquals(anonymous(queue(), run), anonymous(queue(started), started))
        assertEquals(anonymous(alerts(), run), anonymous(alerts(started), started))
        assertEquals(anonymous(history(), run), anonymous(history(started), started))
        // The hour between alerts counts from the first one: the next is due at 11:55.
        advanceTo("11:54:59", started)
        assertEquals(listOf(wire("10:55")), saturations(started))
        advanceTo("11:55", started)
        assertEquals(listOf(wire("10:55"), wire("11:55")), saturations(started))
    }

    @Test
    fun theScenariosOfTheQueueAreTheOnlyOnesTheLoaderOffers() {
        assertEquals(listOf(true, true), listOf("queue", "saturation").map(scenarios::offers))
        assertEquals(listOf(false, false, false, false), listOf("empty", "retry", "outage", "unknown").map(scenarios::offers))
    }

    @Test
    fun aScenarioThatCannotBeLoadedLeavesNoEventInTheRun() {
        val started = "$run-failed"
        sessionOf(started)

        val failure = assertThrows<IllegalArgumentException> { scenarios.load(started, "retry") }

        assertEquals("unknown scenario", failure.message)
        assertEquals(0, number(queue(started), "revision"))
    }
}
