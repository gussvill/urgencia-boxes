package dev.urgencia.app

import java.time.Clock
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.UUID
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import tools.jackson.databind.json.JsonMapper

/**
 * Event processing by reception (SCN-003, SCN-004, SCN-033): idempotent retries, duplicates and rejections, visit
 * transitions, the unique holder of a box and the history after a restart. The scenarios are written once and run
 * over each storage: the in-memory one in `test` and PostgreSQL in `postgresTest`. A restart builds a new
 * processor over the data that was already stored. The events are synthetic and the day is the one of the run.
 */
@OptIn(RequiresOwnedRun::class)
abstract class EventScenariosTest {
    /** A clock the tests move by hand. */
    class Ticking(var now: Instant) : Clock() {
        override fun getZone(): ZoneId = ZoneOffset.UTC

        override fun withZone(zone: ZoneId): Clock = this

        override fun instant(): Instant = now
    }

    protected val clock = Ticking(Instant.parse("2026-12-17T12:00:00Z"))
    protected val session = newSession()
    protected val run = "run-" + UUID.randomUUID().toString().take(8)
    protected lateinit var processor: EventProcessor
    private val json = JsonMapper()
    private var keys = 0

    /** A processor over the storage under test. Calling it again must find what the earlier ones stored. */
    protected abstract fun open(): EventProcessor

    /** Makes [session] exist in the storage under test, with [runId] as its only run. */
    protected abstract fun enroll(session: String, runId: String)

    /** Gives [session] another run, which becomes its active one, as starting another scenario does. */
    protected abstract fun startRun(session: String, runId: String)

    /** A session digest: 64 hexadecimal characters, as the session layer stores it. */
    protected fun newSession(): String = (UUID.randomUUID().toString() + UUID.randomUUID().toString()).replace("-", "").take(64)

    protected open fun close() {}

    @BeforeEach
    fun start() {
        processor = open()
        enroll(session, run)
    }

    @AfterEach
    fun stop() = close()

    protected fun restart() {
        close()
        processor = open()
    }

    protected fun at(time: String): Instant = OffsetDateTime.parse("2026-12-16T$time:00-03:00").toInstant()

    protected fun arrival(id: String, patient: String, time: String) =
        IncomingEvent(id, patient, EventKind.ARRIVAL, at(time), null, null)

    protected fun triage(id: String, patient: String, time: String, category: Int = 3) =
        IncomingEvent(id, patient, EventKind.TRIAGE, at(time), category, null)

    protected fun start(id: String, patient: String, time: String, box: String) =
        IncomingEvent(id, patient, EventKind.CARE_START, at(time), null, box)

    protected fun discharge(id: String, patient: String, time: String) =
        IncomingEvent(id, patient, EventKind.DISCHARGE, at(time), null, null)

    protected fun hospitalization(id: String, patient: String, time: String) =
        IncomingEvent(id, patient, EventKind.HOSPITALIZATION, at(time), null, null)

    protected fun send(event: IncomingEvent, key: String = "key-${++keys}"): Reply = processor.record(session, key, event)

    protected fun history(): Map<String, Any?> = requireNotNull(processor.history(session)) { "the session has no run" }

    @Suppress("UNCHECKED_CAST")
    protected fun rows(history: Map<String, Any?>, name: String): List<Map<String, Any?>> =
        history[name] as List<Map<String, Any?>>

    protected fun outcome(reply: Reply): Pair<String?, String?> {
        val body = json.readTree(reply.body)
        return body.get("outcome")?.asString() to body.get("reason")?.takeUnless { it.isNull }?.asString()
    }

    // SCN-003: arrival and triage, then the same request again.

    @Test
    fun scn003_sameKeyAfterARestartRepeatsTheFirstReply() {
        val first = send(arrival("EV-A1", "PAC-A", "10:00"), "key-a1")
        send(triage("EV-A2", "PAC-A", "10:05"), "key-a2")
        val before = history()

        restart()
        clock.now = clock.now.plusSeconds(90)
        val again = send(arrival("EV-A1", "PAC-A", "10:00"), "key-a1")

        assertEquals(200, again.status)
        assertEquals(first.body, again.body)
        assertEquals("accepted" to null, outcome(again))
        assertEquals(before, history())
    }

    @Test
    fun scn003_sameEventUnderAnotherKeyIsADuplicateThatAddsNothing() {
        val arrival = arrival("EV-A1", "PAC-A", "10:00")
        send(arrival, "key-1")
        send(triage("EV-A2", "PAC-A", "10:05"), "key-2")
        val before = history()

        val repeated = send(arrival, "key-3")
        assertEquals("duplicate" to null, outcome(repeated))
        restart()
        assertEquals("duplicate" to null, outcome(send(arrival, "key-4")))

        val after = history()
        val transitions = rows(after, "transitions")
        assertEquals(rows(before, "transitions"), transitions)
        assertEquals(2, transitions.size)
        assertEquals(1, transitions.map { it["visitId"] }.toSet().size)
        assertEquals(before["simulatedAt"], after["simulatedAt"])
        assertEquals(before["metrics"], after["metrics"])
        val items = rows(after, "items")
        assertEquals(listOf("duplicate", "duplicate"), items.map { it["kind"] })
        assertEquals(listOf("EV-A1", "EV-A1"), items.map { it["eventId"] })
    }

    @Test
    fun scn003_sameKeyWithAnotherEventIsAConflictAndChangesNothing() {
        send(arrival("EV-A1", "PAC-A", "10:00"), "key-1")
        val before = history()

        val conflict = send(arrival("EV-A9", "PAC-Z", "10:01"), "key-1")

        assertEquals(409, conflict.status)
        assertEquals("""{"code":"idempotency_conflict"}""", conflict.body)
        assertEquals(before, history())
        assertEquals("accepted" to null, outcome(send(arrival("EV-A9", "PAC-Z", "10:01"), "key-2")))
    }

    @Test
    fun scn003_aLateValidEventDoesNotMoveTheClockBack() {
        send(arrival("EV-A1", "PAC-A", "10:00"))
        assertEquals("2026-12-16T10:00:00-03:00", history()["simulatedAt"])

        assertEquals("accepted" to null, outcome(send(arrival("EV-B1", "PAC-B", "09:00"))))

        val after = history()
        assertEquals("2026-12-16T10:00:00-03:00", after["simulatedAt"])
        assertEquals(2, rows(after, "transitions").size)
    }

    @Test
    fun scn003_aRunWithoutEventsStartsAtItsOriginWithEmptyLists() {
        val empty = history()

        assertEquals(run, empty["runId"])
        assertEquals(0, empty["revision"])
        assertEquals("2026-12-16T00:00:00-03:00", empty["simulatedAt"])
        assertEquals(emptyList<Any>(), empty["items"])
        assertEquals(emptyList<Any>(), empty["transitions"])
        assertEquals(mapOf("attempts" to 0, "retries" to 0, "overdueVisits" to 0, "excessSeconds" to 0), empty["metrics"])
    }

    // The server time of a run that has no revision yet is the instant the run was created, not the instant of the read.

    @Test
    fun scn003_aRunWithoutEventsAnswersTheSameServerTimeWhateverTheClockDoes() {
        val first = history()
        clock.now = clock.now.plusSeconds(90)

        assertEquals(0, first["revision"])
        assertEquals(first, history())
        assertEquals(first["serverTime"], processor.historyOfRun(run)["serverTime"])
        restart()
        clock.now = clock.now.plusSeconds(90)
        assertEquals(first, history())
    }

    @Test
    fun scn003_aFirstRequestRefusedForTheClockLeavesTheServerTimeOfTheRunAsItWas() {
        val before = history()
        clock.now = clock.now.plusSeconds(90)

        val refused = send(arrival("EV-1", "PAC-1", "10:00").copy(at = RunClock.ORIGIN.plusSeconds(2 * 86_400 + 1)))

        assertEquals(422, refused.status)
        clock.now = clock.now.plusSeconds(90)
        assertEquals(before, history())
        // The first event that changes the run dates it with the clock of its own request.
        assertEquals("accepted" to null, outcome(send(arrival("EV-1", "PAC-1", "10:00"))))
        assertEquals(clock.now.toString(), history()["serverTime"])
    }

    // The key belongs to the session, not to the run that happened to be active when it was first used.

    @Test
    fun scn003_aKeyKeepsItsReplyWhenTheSessionStartsAnotherRun() {
        val first = send(arrival("EV-A1", "PAC-A", "10:00"), "key-a1")
        startRun(session, "$run-next")

        val again = send(arrival("EV-A1", "PAC-A", "10:00"), "key-a1")

        assertEquals(200, again.status)
        assertEquals(first.body, again.body)
        // The retry is answered from the record and applies nothing to the run that is active now.
        assertEquals(0, history()["revision"])
        assertEquals(1, processor.historyOfRun(run)["revision"])
    }

    @Test
    fun scn003_aKeyUsedAgainWithAnotherEventAfterANewRunIsAConflict() {
        send(arrival("EV-A1", "PAC-A", "10:00"), "key-a1")
        startRun(session, "$run-next")

        val conflict = send(arrival("EV-A9", "PAC-Z", "10:01"), "key-a1")

        assertEquals(409, conflict.status)
        assertEquals("""{"code":"idempotency_conflict"}""", conflict.body)
        assertEquals(0, history()["revision"])
    }

    @Test
    fun scn003_aKeyOfOneSessionSaysNothingToAnotherSession() {
        send(arrival("EV-A1", "PAC-A", "10:00"), "key-a1")
        val other = newSession()
        enroll(other, "$run-other")

        val reply = processor.record(other, "key-a1", arrival("EV-A9", "PAC-Z", "10:01"))

        assertEquals("accepted" to null, outcome(reply))
        assertEquals(1, requireNotNull(processor.history(other))["revision"])
    }

    // SCN-004: a discharge before the triage.

    @Test
    fun scn004_dischargeBeforeTriageIsRejectedOnceAndRepeatedAfterARestart() {
        send(arrival("EV-B1", "PAC-B", "10:00"))
        val early = discharge("EV-B2", "PAC-B", "10:10")

        val first = send(early, "key-b2")
        val after = history()

        assertEquals(200, first.status)
        assertEquals("rejected" to "invalid_transition", outcome(first))
        assertEquals(listOf("waiting_triage"), rows(after, "transitions").map { it["toState"] })
        val items = rows(after, "items")
        assertEquals(1, items.size)
        assertEquals("rejected", items[0]["kind"])
        assertEquals("EV-B2", items[0]["eventId"])
        assertEquals("invalid_transition", items[0]["reason"])

        restart()
        assertEquals(first.body, send(early, "key-b2").body)
        assertEquals(after, history())
    }

    @Test
    fun scn004_theOriginalDischargeSentAgainAfterCareStartsIsADuplicate() {
        send(arrival("EV-B1", "PAC-B", "10:00"))
        val early = discharge("EV-B2", "PAC-B", "10:10")
        send(early)
        send(triage("EV-B3", "PAC-B", "10:15"))
        send(start("EV-B4", "PAC-B", "10:20", "BOX-1"))

        assertEquals("duplicate" to null, outcome(send(early)))

        val transitions = rows(history(), "transitions")
        assertEquals("in_care", transitions.last()["toState"])
        assertEquals(listOf("rejected", "duplicate"), rows(history(), "items").map { it["kind"] })
    }

    @Test
    fun scn004_onlyADischargeWithANewIdClosesTheVisit() {
        send(arrival("EV-B1", "PAC-B", "10:00"))
        send(discharge("EV-B2", "PAC-B", "10:10"))
        send(triage("EV-B3", "PAC-B", "10:15"))
        send(start("EV-B4", "PAC-B", "10:20", "BOX-1"))

        assertEquals("accepted" to null, outcome(send(discharge("EV-B5", "PAC-B", "10:40"))))

        val transitions = rows(history(), "transitions")
        assertEquals(listOf("waiting_triage", "waiting", "in_care", "discharged"), transitions.map { it["toState"] })
        assertEquals(1, transitions.map { it["visitId"] }.toSet().size)
    }

    // SCN-033 and E1: discharges, hospitalizations, new episodes and the history after a restart.

    @Test
    fun scn033_dischargeAndHospitalizationCloseTheirVisitsAndTheHistorySurvivesARestart() {
        send(arrival("EV-001", "PAC-1", "08:00"))
        send(arrival("EV-002", "PAC-2", "08:05"))
        send(triage("EV-003", "PAC-1", "08:10", 2))
        send(triage("EV-004", "PAC-2", "08:12", 4))
        send(start("EV-005", "PAC-1", "08:30", "BOX-1"))
        send(start("EV-006", "PAC-2", "08:35", "BOX-2"))
        send(discharge("EV-007", "PAC-1", "09:10"))
        send(hospitalization("EV-008", "PAC-2", "09:20"))
        val duplicate = hospitalization("EV-008", "PAC-2", "09:20")
        send(duplicate)
        send(discharge("EV-009", "PAC-4", "09:25"))
        // The box of the discharged patient is free again and a new visit may take it.
        send(arrival("EV-010", "PAC-3", "09:30"))
        send(triage("EV-011", "PAC-3", "09:35"))
        send(start("EV-012", "PAC-3", "09:40", "BOX-1"))
        // The same patient comes back: the arrival opens another visit.
        send(arrival("EV-013", "PAC-1", "10:00"))

        val before = history()
        restart()
        val after = history()
        assertEquals(before, after)

        val transitions = rows(after, "transitions")
        assertEquals((1..12).map { it.toLong() }, transitions.map { (it["sequence"] as Number).toLong() })
        assertEquals((1..8).map { "EV-%03d".format(it) } + (10..13).map { "EV-%03d".format(it) }, transitions.map { it["correlationId"] })
        assertTrue(transitions.all { it["runId"] == run && it["subject"] == "visit" })
        assertEquals("2026-12-16T09:10:00-03:00", transitions[6]["at"])
        assertEquals("discharged", transitions[6]["toState"])
        assertEquals("in_care", transitions[6]["fromState"])
        assertEquals("alta", transitions[6]["reason"])
        assertEquals("hospitalized", transitions[7]["toState"])
        assertEquals("hospitalizacion", transitions[7]["reason"])
        val firstVisit = transitions[0]["visitId"]
        assertEquals("EV-001", firstVisit)
        assertEquals(firstVisit, transitions[6]["visitId"])
        assertEquals("EV-013", transitions[11]["visitId"])
        assertNotEquals(firstVisit, transitions[11]["visitId"])
        assertEquals("2026-12-16T10:00:00-03:00", after["simulatedAt"])
        // A repeat, a rejection and a read added no transition and no box overlap.
        assertEquals(listOf("duplicate" to "EV-008", "rejected" to "EV-009"), rows(after, "items").map { it["kind"] to it["eventId"] })
    }

    @Test
    fun scn033_aNewEpisodeOfTheSamePatientIsAnotherVisit() {
        send(arrival("EV-001", "PAC-1", "08:00"))
        send(triage("EV-002", "PAC-1", "08:05"))
        send(start("EV-003", "PAC-1", "08:10", "BOX-1"))
        send(discharge("EV-004", "PAC-1", "08:50"))
        // Closed visits accept only an arrival.
        assertEquals("rejected" to "invalid_transition", outcome(send(triage("EV-005", "PAC-1", "09:00"))))
        assertEquals("accepted" to null, outcome(send(arrival("EV-006", "PAC-1", "09:05"))))
        assertEquals("rejected" to "invalid_transition", outcome(send(arrival("EV-007", "PAC-1", "09:06"))))

        val transitions = rows(history(), "transitions")
        assertEquals(listOf("EV-001", "EV-001", "EV-001", "EV-001", "EV-006"), transitions.map { it["visitId"] })
    }

    // The box is held by one visit at a time and observed overlaps create no reservation.

    @Test
    fun aCareStartOnABoxInUseIsKeptAsAnObservationAndTheHolderStays() {
        send(arrival("EV-1", "PAC-1", "08:00"))
        send(triage("EV-1-t", "PAC-1", "08:10"))
        send(arrival("EV-2", "PAC-2", "08:01"))
        send(triage("EV-2-t", "PAC-2", "08:11"))
        send(start("EV-1-s", "PAC-1", "08:20", "BOX-1"))
        val observed = send(start("EV-2-s", "PAC-2", "08:21", "BOX-1"))

        assertEquals("accepted" to null, outcome(observed))
        val before = history()
        val items = rows(before, "items")
        assertEquals(1, items.size)
        assertEquals("box_overlap", items[0]["kind"])
        assertEquals("EV-2", items[0]["visitId"])
        assertEquals("BOX-1", items[0]["box"])
        assertEquals("in_care", rows(before, "transitions").last()["toState"])
        assertEquals(0, (before["metrics"] as Map<*, *>)["attempts"])
        assertEquals(0, (before["metrics"] as Map<*, *>)["retries"])

        // Closing the visit that only observed the box frees nothing: the holder keeps it.
        send(discharge("EV-2-d", "PAC-2", "08:40"))
        send(arrival("EV-3", "PAC-3", "08:41"))
        send(triage("EV-3-t", "PAC-3", "08:42"))
        send(start("EV-3-s", "PAC-3", "08:43", "BOX-1"))
        assertEquals(listOf("box_overlap", "box_overlap"), rows(history(), "items").map { it["kind"] })

        // The box stays in use while any visit that started on it is open, so the next start still overlaps.
        send(discharge("EV-1-d", "PAC-1", "09:00"))
        send(arrival("EV-4", "PAC-4", "09:01"))
        send(triage("EV-4-t", "PAC-4", "09:02"))
        send(start("EV-4-s", "PAC-4", "09:03", "BOX-1"))
        assertEquals(3, rows(history(), "items").size)

        // Once every visit of the box has closed it is free, and the next start takes it without an overlap.
        send(discharge("EV-3-d", "PAC-3", "09:10"))
        send(discharge("EV-4-d", "PAC-4", "09:11"))
        send(arrival("EV-5", "PAC-5", "09:12"))
        send(triage("EV-5-t", "PAC-5", "09:13"))
        send(start("EV-5-s", "PAC-5", "09:14", "BOX-1"))
        assertEquals(3, rows(history(), "items").size)
        assertEquals(19, rows(history(), "transitions").size)
    }

    // E2: a second event under a used identifier with other content.

    @Test
    fun e2_contentCollisionKeepsTheOriginalAndReportsTheRejection() {
        val original = arrival("EV-X", "PAC-1", "10:00")
        send(original)

        val collision = send(arrival("EV-X", "PAC-2", "10:05"))
        val again = send(arrival("EV-X", "PAC-2", "10:05"))

        assertEquals(200, collision.status)
        assertEquals("rejected" to "event_id_conflict", outcome(collision))
        assertEquals("rejected" to "event_id_conflict", outcome(again))
        val transitions = rows(history(), "transitions")
        assertEquals(1, transitions.size)
        assertEquals("EV-X", transitions[0]["visitId"])
        assertEquals("duplicate" to null, outcome(send(original)))
        restart()
        assertEquals("rejected" to "event_id_conflict", outcome(send(arrival("EV-X", "PAC-2", "10:05"))))
        assertEquals(1, rows(history(), "transitions").size)
        // The patient of the collision has no visit: the rejected arrival opened nothing.
        assertEquals("rejected" to "invalid_transition", outcome(send(triage("EV-Y", "PAC-2", "10:10"))))
    }

    // E3: the order of reception decides, the dates only have to keep a patient's own history moving forward.

    @Test
    fun e3_anEarlierTriageAfterALaterOneIsRejectedAndTheQuarterPastTenCutHoldsOnlyTheArrival() {
        send(arrival("EV-1", "PAC-1", "10:00"))
        send(triage("EV-2", "PAC-1", "10:30"))
        val back = send(triage("EV-3", "PAC-1", "10:10"))

        assertEquals("rejected" to "invalid_transition", outcome(back))
        val cut = processor.cut(run, at("10:15"))
        assertEquals(listOf("EV-1"), cut.map { it.eventId })
        assertEquals(listOf("EV-1", "EV-2", "EV-3"), processor.cut(run, at("23:00")).map { it.eventId })
    }

    @Test
    fun theCutClosesAtTheFirstRowDatedAfterItWhateverBecameOfThatRowAndLaterEarlierDatesDoNotReopenIt() {
        send(arrival("EV-1", "PAC-1", "11:00"))
        // Rejected by the visit flow, but with a valid date: it still counts as received at 13:30.
        val rejected = send(discharge("EV-2", "PAC-9", "13:30"))
        assertEquals("rejected" to "invalid_transition", outcome(rejected))
        send(arrival("EV-3", "PAC-2", "11:30"))
        send(arrival("EV-4", "PAC-3", "11:45"))

        assertEquals(listOf("EV-1"), processor.cut(run, at("12:00")).map { it.eventId })
        assertEquals(listOf("EV-1", "EV-2", "EV-3", "EV-4"), processor.cut(run, at("13:30")).map { it.eventId })
        assertEquals(4, processor.cut(run, at("23:00")).size)
    }

    @Test
    fun e3_anEventDatedBeforeTheLastOneOfTheSamePatientIsRejectedForGoingBackInTime() {
        send(arrival("EV-1", "PAC-1", "10:30"))

        val back = send(triage("EV-2", "PAC-1", "10:10"))

        assertEquals("rejected" to "time_regression", outcome(back))
        assertEquals("accepted" to null, outcome(send(triage("EV-3", "PAC-1", "10:30"))))
        // Another patient may carry an earlier date: only the history of one patient has to move forward.
        assertEquals("accepted" to null, outcome(send(arrival("EV-4", "PAC-2", "10:00"))))
    }

    // The clock moves with accepted events, up to 86400 s per event and 48 h from the origin of the run.

    @Test
    fun anEventBeyondOneDayOfAdvanceIsRefusedWithoutEffect() {
        send(arrival("EV-1", "PAC-1", "10:00"))
        val before = history()

        val refused = send(arrival("EV-2", "PAC-2", "10:00").copy(at = at("10:00").plusSeconds(86_401)))

        assertEquals(422, refused.status)
        assertEquals("""{"code":"clock_advance_exceeded"}""", refused.body)
        assertEquals(before, history())
        val exactly = send(arrival("EV-3", "PAC-3", "10:00").copy(at = at("10:00").plusSeconds(86_400)))
        assertEquals("accepted" to null, outcome(exactly))
        assertEquals("2026-12-17T10:00:00-03:00", history()["simulatedAt"])
    }

    @Test
    fun aRefusalForTheClockIsRepeatedUnderItsKeyEvenAfterTheClockMovedOn() {
        send(arrival("EV-1", "PAC-1", "10:00"))
        val beyond = arrival("EV-2", "PAC-2", "10:00").copy(at = at("10:00").plusSeconds(86_401))
        val refused = send(beyond, "key-far")
        assertEquals(422, refused.status)
        // The clock moves on, so that the same event would now be admitted if it were judged again.
        val onward = send(arrival("EV-3", "PAC-3", "10:00").copy(at = at("10:00").plusSeconds(86_400)))
        assertEquals("accepted" to null, outcome(onward))
        val before = history()

        val again = send(beyond, "key-far")

        assertEquals(422, again.status)
        assertEquals(refused.body, again.body)
        assertEquals(before, history())
        restart()
        val afterRestart = send(beyond, "key-far")
        assertEquals(422, afterRestart.status)
        assertEquals(refused.body, afterRestart.body)
        assertEquals(before, history())
        // Under a new key the same event is judged afresh and the clock now admits it.
        assertEquals("accepted" to null, outcome(send(beyond, "key-new")))
    }

    @Test
    fun aKeyThatCarriedARefusalForTheClockIsAConflictForAnotherEvent() {
        send(arrival("EV-1", "PAC-1", "10:00"))
        val beyond = arrival("EV-2", "PAC-2", "10:00").copy(at = RunClock.ORIGIN.plusSeconds(2 * 86_400 + 1))
        val refused = send(beyond, "key-far")
        assertEquals(422, refused.status)
        assertEquals("""{"code":"clock_horizon_exceeded"}""", refused.body)
        val before = history()

        val conflict = send(arrival("EV-4", "PAC-4", "10:00"), "key-far")

        assertEquals(409, conflict.status)
        assertEquals("""{"code":"idempotency_conflict"}""", conflict.body)
        assertEquals(before, history())
        assertEquals("accepted" to null, outcome(send(arrival("EV-4", "PAC-4", "10:00"), "key-other")))
    }

    @Test
    fun aKeyAlreadyUsedForAnotherEventIsAConflictBeforeTheClockIsJudged() {
        send(arrival("EV-1", "PAC-1", "10:00"), "key-1")
        val beyond = arrival("EV-2", "PAC-2", "10:00").copy(at = RunClock.ORIGIN.plusSeconds(2 * 86_400 + 1))
        val before = history()

        val conflict = send(beyond, "key-1")

        assertEquals(409, conflict.status)
        assertEquals("""{"code":"idempotency_conflict"}""", conflict.body)
        assertEquals(before, history())
    }

    @Test
    fun anEventBeyondFortyEightHoursFromTheOriginIsRefusedWithoutEffect() {
        val day = 86_400L
        val origin = RunClock.ORIGIN
        assertEquals("accepted" to null, outcome(send(arrival("EV-1", "PAC-1", "10:00").copy(at = origin.plusSeconds(day)))))
        assertEquals("accepted" to null, outcome(send(arrival("EV-2", "PAC-2", "10:00").copy(at = origin.plusSeconds(2 * day)))))
        val before = history()

        val refused = send(arrival("EV-3", "PAC-3", "10:00").copy(at = origin.plusSeconds(2 * day + 1)))

        assertEquals(422, refused.status)
        assertEquals("""{"code":"clock_horizon_exceeded"}""", refused.body)
        assertEquals(before, history())
        assertEquals("2026-12-18T00:00:00-03:00", before["simulatedAt"])
    }

    @Test
    fun aRejectedEventNeverMovesTheClockSoItIsNotLimitedByIt() {
        val reply = send(discharge("EV-0", "PAC-1", "10:00").copy(at = RunClock.ORIGIN.plusSeconds(10 * 86_400)))

        assertEquals("rejected" to "invalid_transition", outcome(reply))
        assertEquals("2026-12-16T00:00:00-03:00", history()["simulatedAt"])
    }

    @Test
    fun eventsDatedAtTheEdgesOfTheYearsTheApiWritesAreStoredAndReadBack() {
        val first = Instant.parse("0001-01-01T00:00:00Z")
        val last = Instant.parse("9999-12-31T00:00:00Z")

        assertEquals("accepted" to null, outcome(send(arrival("EV-1", "PAC-1", "10:00").copy(at = first))))
        assertEquals("rejected" to "invalid_transition", outcome(send(discharge("EV-2", "PAC-2", "10:00").copy(at = last))))

        val after = history()
        assertEquals("0001-01-01T00:00:00Z", rows(after, "transitions").single()["at"])
        assertEquals(HistoryView.wire(last), rows(after, "items").single()["at"])
        assertTrue((rows(after, "items").single()["at"] as String).startsWith("9999-12-30T"))
        restart()
        assertEquals(after, history())
    }

    // A day with duplicates and rejections, cut at noon.

    @Test
    fun theNoonCutHoldsTheRowsReceivedUpToTwelveWithTheirOutcomes() {
        val day = noonDay()
        assertEquals(161, day.size)
        day.forEach { send(it) }

        val cut = processor.cut(run, at("12:00"))

        assertEquals(161, cut.size)
        assertEquals(152, cut.count { it.outcome == Outcome.ACCEPTED })
        assertEquals(5, cut.count { it.outcome == Outcome.DUPLICATE })
        assertEquals(listOf("SYN-R1", "SYN-R2", "SYN-R3", "SYN-R4"), cut.filter { it.outcome == Outcome.REJECTED }.map { it.eventId })
        assertEquals(at("12:00"), cut.last().at)
        assertEquals(1, cut.count { it.holder == false })

        // The rows received after twelve, one of them dated earlier, leave the cut as it was before them.
        val late = afterNoon()
        assertEquals(listOf("12:30", "11:00", "12:45").map { at(it) }, late.map { it.at })
        late.forEach { send(it) }
        assertEquals(cut, processor.cut(run, at("12:00")))
        assertEquals(cut, processor.cut(run, at("23:00")).take(cut.size))
        assertEquals(164, processor.cut(run, at("23:00")).size)
        val full = history()
        assertEquals(155, rows(full, "transitions").size)
        assertEquals(listOf("rejected", "duplicate", "rejected", "duplicate", "rejected", "duplicate", "duplicate", "rejected", "duplicate", "box_overlap").sorted(), rows(full, "items").map { it["kind"] as String }.sorted())
    }

    private fun noonDay(): List<IncomingEvent> {
        val people = 38
        val admitted = (0 until people * 4).map { index ->
            val patient = "SYN-P%02d".format(index % people)
            val time = at("06:00").plusSeconds(60L * (index * 360 / (people * 4 - 1)))
            val id = "SYN-E%03d".format(index)
            when (index / people) {
                0 -> IncomingEvent(id, patient, EventKind.ARRIVAL, time, null, null)
                1 -> IncomingEvent(id, patient, EventKind.TRIAGE, time, 1 + index % 5, null)
                // The second patient observes the box of the first one.
                2 -> IncomingEvent(id, patient, EventKind.CARE_START, time, null, "SYN-BOX-%02d".format(if (index % people == 1) 0 else index % people))
                else -> IncomingEvent(id, patient, if (index % 2 == 0) EventKind.DISCHARGE else EventKind.HOSPITALIZATION, time, null, null)
            }
        }
        val after = admitted.associateBy { it.eventId }
        fun copy(index: Int) = after.getValue("SYN-E%03d".format(index))
        val extras = mapOf(
            20 to listOf(IncomingEvent("SYN-R1", "SYN-X1", EventKind.DISCHARGE, admitted[20].at, null, null)),
            40 to listOf(
                copy(3),
                IncomingEvent("SYN-R2", "SYN-P05", EventKind.CARE_START, admitted[40].at, null, "SYN-BOX-99"),
            ),
            60 to listOf(copy(10), IncomingEvent("SYN-R3", "SYN-X2", EventKind.TRIAGE, admitted[60].at, 3, null)),
            90 to listOf(copy(45), copy(46)),
            100 to listOf(IncomingEvent("SYN-R4", "SYN-P00", EventKind.ARRIVAL, admitted[100].at, null, null)),
            120 to listOf(copy(100)),
        )
        return admitted.flatMapIndexed { index, event -> listOf(event) + extras[index].orEmpty() }
    }

    /** Three arrivals received after the day above: the first one closes the noon cut, the second is dated earlier. */
    private fun afterNoon(): List<IncomingEvent> = listOf(
        IncomingEvent("SYN-L1", "SYN-Q1", EventKind.ARRIVAL, at("12:30"), null, null),
        IncomingEvent("SYN-L2", "SYN-Q2", EventKind.ARRIVAL, at("11:00"), null, null),
        IncomingEvent("SYN-L3", "SYN-Q3", EventKind.ARRIVAL, at("12:45"), null, null),
    )

    @Test
    fun aSessionKnowsNothingOfAnotherSession() {
        send(arrival("EV-1", "PAC-1", "10:00"))

        val other = newSession()
        enroll(other, "$run-other")
        val reply = processor.record(other, "key-1", arrival("EV-1", "PAC-1", "10:00"))

        assertEquals("accepted" to null, outcome(reply))
        assertEquals(1, rows(requireNotNull(processor.history(other)), "transitions").size)
        assertEquals(1, rows(history(), "transitions").size)
    }

    @Test
    fun withoutASessionNothingIsAppliedAndThereIsNoHistory() {
        val stranger = newSession()

        val reply = processor.record(stranger, "key-1", arrival("EV-1", "PAC-1", "10:00"))

        assertEquals(401, reply.status)
        assertEquals("""{"code":"session_required"}""", reply.body)
        assertEquals(null, processor.history(stranger))
        assertEquals(0, history()["revision"])
    }
}
