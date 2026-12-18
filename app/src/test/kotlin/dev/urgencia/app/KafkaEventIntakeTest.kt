package dev.urgencia.app

import java.time.Duration
import java.time.Instant
import java.util.UUID
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Test
import tools.jackson.databind.json.JsonMapper

/**
 * The intake of the events topic over the in-memory store, with the cases of the contract: the delivery of a
 * message is the same use case as an HTTP request, so a technical redelivery has one effect, the reception order of
 * a run decides, and what cannot be applied is set aside by a code without stopping the messages behind it.
 */
@OptIn(RequiresOwnedRun::class)
class KafkaEventIntakeTest {
    private val clock = EventScenariosTest.Ticking(Instant.parse("2026-12-17T12:00:00Z"))
    private val store = EventProcessorTest.MemoryStore()
    private val sessions = KafkaRunSessions(clock)
    private val json = JsonMapper()
    private var receipts = 0
    private val processor = EventProcessor(store, clock)
    private val intake = KafkaEventIntake(processor, store, sessions, clock)

    private fun newSession(): String = (UUID.randomUUID().toString() + UUID.randomUUID().toString()).replace("-", "").take(64)

    /** A session with [run] as its only run. */
    private fun enroll(run: String): String = newSession().also {
        store.directory.add(it, run)
        sessions.enroll(run, it)
    }

    private fun startRun(session: String, run: String) {
        store.directory.add(session, run)
        sessions.enroll(run, session)
    }

    private fun body(id: String, patient: String, kind: String, time: String, extra: Map<String, Any?> = emptyMap()): String =
        json.writeValueAsString(
            linkedMapOf<String, Any?>("event_id" to id, "paciente_id" to patient, "tipo" to kind, "fecha_hora" to "2026-12-16T$time:00-03:00") + extra,
        )

    private fun arrival(id: String, patient: String, time: String) = body(id, patient, "llegada", time)

    private fun triage(id: String, patient: String, time: String) = body(id, patient, "triage", time, mapOf("categoria" to 3))

    private fun discharge(id: String, patient: String, time: String) = body(id, patient, "alta", time)

    private fun message(run: String?, body: String, key: String? = "rcpt-${++receipts}") =
        EventMessage(run, listOfNotNull(key), body.toByteArray())

    private fun processed(result: Intake): Reply = assertInstanceOf(Intake.Processed::class.java, result).reply

    private fun isolated(result: Intake): String = assertInstanceOf(Intake.Isolated::class.java, result).code

    private fun outcome(reply: Reply): Pair<String?, String?> {
        val tree = json.readTree(reply.body)
        return tree.get("outcome")?.asString() to tree.get("reason")?.takeUnless { it.isNull }?.asString()
    }

    private fun history(run: String): Map<String, Any?> = processor.historyOfRun(run)

    @Suppress("UNCHECKED_CAST")
    private fun rows(history: Map<String, Any?>, name: String): List<Map<String, Any?>> = history[name] as List<Map<String, Any?>>

    /** The events that moved a visit, in order. */
    private fun applied(run: String): List<Any?> = rows(history(run), "transitions").map { it["correlationId"] }

    /** The events that were rejected or repeated, in order of reception, with what became of each. */
    private fun reported(run: String): List<Pair<Any?, Any?>> = rows(history(run), "items").map { it["eventId"] to (it["reason"] ?: it["kind"]) }

    // SCN-003: a technical redelivery has one effect.

    @Test
    fun scn003_theSameMessageDeliveredAgainIsAnsweredWithTheFirstReplyAndChangesNothing() {
        enroll("run-a")
        val first = message("run-a", arrival("EV-A1", "PAC-A", "10:00"), "rcpt-a1")
        val reply = processed(intake.receive(first))
        processed(intake.receive(message("run-a", triage("EV-A2", "PAC-A", "10:05"))))
        val before = history("run-a")

        val again = processed(intake.receive(first))

        assertEquals(200, again.status)
        assertEquals(reply.body, again.body)
        assertEquals("accepted" to null, outcome(again))
        assertEquals(before, history("run-a"))
        assertEquals(listOf<Any?>("EV-A1", "EV-A2"), applied("run-a"))
    }

    @Test
    fun scn003_aRedeliveryAfterARestartOfTheConsumerStillChangesNothing() {
        enroll("run-a")
        val first = message("run-a", arrival("EV-A1", "PAC-A", "10:00"), "rcpt-a1")
        processed(intake.receive(first))
        val before = history("run-a")

        clock.now = clock.now.plusSeconds(90)
        val restarted = KafkaEventIntake(EventProcessor(store, clock), store, sessions, clock)
        val again = processed(restarted.receive(first))

        assertEquals("accepted" to null, outcome(again))
        assertEquals(before, history("run-a"))
    }

    @Test
    fun scn003_theSameReceiptWithOtherContentIsAnIdempotencyConflictThatChangesNothing() {
        enroll("run-a")
        processed(intake.receive(message("run-a", arrival("EV-A1", "PAC-A", "10:00"), "rcpt-a1")))
        val before = history("run-a")

        val conflict = processed(intake.receive(message("run-a", arrival("EV-A9", "PAC-Z", "10:30"), "rcpt-a1")))

        assertEquals(409, conflict.status)
        assertEquals("idempotency_conflict", json.readTree(conflict.body).get("code").asString())
        assertEquals(before, history("run-a"))
    }

    @Test
    fun scn003_aRedeliveryIsAnsweredFromTheRecordEvenWhenTheRunIsNoLongerTheActiveOne() {
        val session = enroll("run-a")
        val first = message("run-a", arrival("EV-A1", "PAC-A", "10:00"), "rcpt-a1")
        val reply = processed(intake.receive(first))
        val before = history("run-a")
        startRun(session, "run-b")

        val again = processed(intake.receive(first))

        assertEquals(reply.body, again.body)
        assertEquals(before, history("run-a"))
    }

    @Test
    fun scn003_theReceiptsOfHttpAndOfKafkaAreOneNamespaceSoARetryOnTheOtherChannelChangesNothing() {
        val session = enroll("run-a")
        val event = requireNotNull(EventInput.fields(arrival("EV-A1", "PAC-A", "10:00"))?.let(EventInput::event))
        val http = processor.record(session, "rcpt-a1", event)
        val before = history("run-a")

        val kafka = processed(intake.receive(message("run-a", arrival("EV-A1", "PAC-A", "10:00"), "rcpt-a1")))

        assertEquals(http.body, kafka.body)
        assertEquals(before, history("run-a"))
    }

    // SCN-004: duplicates, reception order and disorder.

    @Test
    fun scn004_theSameEventUnderAnotherReceiptIsReportedAsADuplicateAndAddsNoVisit() {
        enroll("run-a")
        processed(intake.receive(message("run-a", arrival("EV-A1", "PAC-A", "10:00"))))
        processed(intake.receive(message("run-a", triage("EV-A2", "PAC-A", "10:05"))))
        val before = rows(history("run-a"), "transitions")

        val duplicate = processed(intake.receive(message("run-a", arrival("EV-A1", "PAC-A", "10:00"))))

        assertEquals("duplicate" to null, outcome(duplicate))
        assertEquals(before, rows(history("run-a"), "transitions"))
        assertEquals(listOf<Pair<Any?, Any?>>("EV-A1" to "duplicate"), reported("run-a"))
    }

    @Test
    fun scn004_theReceptionOrderDecidesWhenTheTimeOfAnEventGoesBack() {
        enroll("run-a")
        processed(intake.receive(message("run-a", arrival("EV-A1", "PAC-A", "10:30"))))

        val late = processed(intake.receive(message("run-a", triage("EV-A2", "PAC-A", "10:00"))))
        val next = processed(intake.receive(message("run-a", triage("EV-A3", "PAC-A", "10:45"))))

        assertEquals("rejected" to "time_regression", outcome(late))
        assertEquals("accepted" to null, outcome(next))
        assertEquals(listOf<Any?>("EV-A1", "EV-A3"), applied("run-a"))
        assertEquals(listOf<Pair<Any?, Any?>>("EV-A2" to "time_regression"), reported("run-a"))
    }

    @Test
    fun scn004_anEventThatArrivesBeforeItsPredecessorIsRejectedWhereverItsTimeFalls() {
        enroll("run-a")

        val early = processed(intake.receive(message("run-a", triage("EV-A2", "PAC-A", "10:05"))))
        val first = processed(intake.receive(message("run-a", arrival("EV-A1", "PAC-A", "10:00"))))
        val retried = processed(intake.receive(message("run-a", triage("EV-A3", "PAC-A", "10:06"))))

        assertEquals("rejected" to "invalid_transition", outcome(early))
        assertEquals("accepted" to null, outcome(first))
        assertEquals("accepted" to null, outcome(retried))
        assertEquals(listOf<Any?>("EV-A1", "EV-A3"), applied("run-a"))
    }

    @Test
    fun scn004_turnsOfTwoRunsInterleavedInOnePartitionKeepTheOrderOfEachRun() {
        enroll("run-a")
        enroll("run-b")
        val sequence = listOf(
            message("run-a", arrival("EV-1", "PAC-A", "10:00")),
            message("run-b", arrival("EV-1", "PAC-B", "10:01")),
            message("run-a", discharge("EV-2", "PAC-A", "10:10")),
            message("run-b", triage("EV-2", "PAC-B", "10:11")),
            message("run-a", triage("EV-3", "PAC-A", "10:12")),
        )

        val outcomes = sequence.map { outcome(processed(intake.receive(it))) }

        assertEquals(
            listOf("accepted" to null, "accepted" to null, "rejected" to "invalid_transition", "accepted" to null, "accepted" to null),
            outcomes,
        )
        assertEquals(listOf<Any?>("EV-1", "EV-3"), applied("run-a"))
        assertEquals(listOf<Any?>("EV-1", "EV-2"), applied("run-b"))
        assertEquals(listOf<Pair<Any?, Any?>>("EV-2" to "invalid_transition"), reported("run-a"))
        assertEquals(emptyList<Pair<Any?, Any?>>(), reported("run-b"))
    }

    @Test
    fun scn004_theSameEventIdentifierInTwoRunsIsTwoEventsNotADuplicate() {
        enroll("run-a")
        enroll("run-b")

        val one = processed(intake.receive(message("run-a", arrival("EV-1", "PAC-A", "10:00"))))
        val two = processed(intake.receive(message("run-b", arrival("EV-1", "PAC-A", "10:00"))))

        assertEquals("accepted" to null, outcome(one))
        assertEquals("accepted" to null, outcome(two))
    }

    @Test
    fun scn004_aRunThatTheSessionNoLongerActsOnIsNotTouchedByItsLateMessages() {
        val session = enroll("run-a")
        startRun(session, "run-b")
        val before = history("run-a")

        val late = isolated(intake.receive(message("run-a", arrival("EV-1", "PAC-A", "10:00"))))

        assertEquals("run_not_active", late)
        assertEquals(before, history("run-a"))
        assertEquals(emptyList<Any?>(), applied("run-b"))
    }

    @Test
    fun scn004_aMessageForARunNobodyOwnsIsSetAside() {
        enroll("run-a")

        assertEquals("run_not_found", isolated(intake.receive(message("run-zz", arrival("EV-1", "PAC-A", "10:00")))))
    }

    // SCN-012: what cannot be applied is set aside and the rejections keep the order of reception.

    @Test
    fun scn012_rejectionsAreReportedInTheOrderOfReceptionAlsoAfterARedelivery() {
        enroll("run-a")
        val sequence = listOf(
            message("run-a", arrival("EV-1", "PAC-A", "10:00")),
            message("run-a", discharge("EV-2", "PAC-A", "10:05")),
            message("run-a", triage("EV-3", "PAC-A", "10:10")),
            message("run-a", triage("EV-4", "PAC-A", "10:15")),
        )
        sequence.forEach { processed(intake.receive(it)) }
        val before = history("run-a")

        sequence.forEach { processed(intake.receive(it)) }

        assertEquals(before, history("run-a"))
        assertEquals(listOf<Any?>("EV-1", "EV-3"), applied("run-a"))
        assertEquals(listOf<Pair<Any?, Any?>>("EV-2" to "invalid_transition", "EV-4" to "invalid_transition"), reported("run-a"))
    }

    @Test
    fun scn012_aMessageThatCannotBeReadIsSetAsideByItsCodeAndTheNextOneIsApplied() {
        enroll("run-a")
        val good = arrival("EV-1", "PAC-A", "10:00")
        val cases = listOf(
            "run_required" to message(null, good),
            "run_required" to message("not a run!", good),
            "run_required" to message("", good),
            "idempotency_key_required" to EventMessage("run-a", emptyList(), good.toByteArray()),
            "idempotency_key_required" to EventMessage("run-a", listOf(null), good.toByteArray()),
            "idempotency_key_required" to EventMessage("run-a", listOf("one", "two"), good.toByteArray()),
            "idempotency_key_required" to message("run-a", good, "k".repeat(257)),
            "idempotency_key_required" to message("run-a", good, ""),
            "idempotency_key_required" to message("run-a", good, "with\u0000nul"),
            "malformed_body" to EventMessage("run-a", listOf("rcpt-x"), null),
            "malformed_body" to EventMessage("run-a", listOf("rcpt-x"), byteArrayOf(0x7b, 0xc3.toByte(), 0x28, 0x7d)),
            "malformed_body" to message("run-a", "not json"),
            "malformed_body" to message("run-a", "[]"),
            "malformed_body" to message("run-a", "{\"event_id\":\"EV-1\",\"event_id\":\"EV-2\"}"),
            "payload_too_large" to EventMessage("run-a", listOf("rcpt-x"), ByteArray(16_385) { 0x20 }),
            "invalid_event" to message("run-a", "{}"),
            "invalid_event" to message("run-a", body("EV-1", "PAC-A", "desconocido", "10:00")),
            "invalid_event" to message("run-a", body("bad id", "PAC-A", "llegada", "10:00")),
            "invalid_event" to message("run-a", body("EV-1", "PAC-A", "triage", "10:00", mapOf("categoria" to 9))),
            "invalid_event" to message("run-a", good.replace("-03:00", "")),
        )

        cases.forEachIndexed { index, (code, case) -> assertEquals(code, isolated(intake.receive(case)), "case $index") }
        assertEquals(emptyList<Any?>(), applied("run-a"))
        assertEquals(emptyList<Pair<Any?, Any?>>(), reported("run-a"))
        assertEquals("accepted" to null, outcome(processed(intake.receive(message("run-a", good)))))
        assertEquals(listOf<Any?>("EV-1"), applied("run-a"))
    }

    @Test
    fun scn012_theBodyLimitIsTheOneOfHttpUnlessAnotherIsGiven() {
        enroll("run-a")
        val body = arrival("EV-1", "PAC-A", "10:00").toByteArray()
        val tight = KafkaEventIntake(processor, store, sessions, clock, body.size - 1L)
        val exact = KafkaEventIntake(processor, store, sessions, clock, body.size.toLong())

        assertEquals("payload_too_large", isolated(tight.receive(EventMessage("run-a", listOf("rcpt-1"), body))))
        assertEquals("accepted" to null, outcome(processed(exact.receive(EventMessage("run-a", listOf("rcpt-1"), body)))))
    }

    @Test
    fun scn012_aSessionThatDisappearedBetweenTheLookupAndTheLockIsSetAside() {
        enroll("run-a")
        val vanished = RunSessions { null }
        val racing = KafkaEventIntake(processor, store, vanished, clock)

        assertEquals("run_not_found", isolated(racing.receive(message("run-a", arrival("EV-1", "PAC-A", "10:00")))))
        assertEquals(emptyList<Any?>(), applied("run-a"))
    }

    // SCN-003: the session of the run lives by the rule of HTTP, whose limits are an hour idle and four hours open.

    private val idle = Duration.ofMinutes(60)
    private val lifetime = Duration.ofHours(4)

    @Test
    fun scn003_aSessionSeenJustUnderAnHourAgoStillTakesMessages() {
        val start = clock.now
        enroll("run-a")
        clock.now = start.plus(idle).minusNanos(1)

        val reply = processed(intake.receive(message("run-a", arrival("EV-1", "PAC-A", "10:00"))))

        assertEquals("accepted" to null, outcome(reply))
        assertEquals(listOf<Any?>("EV-1"), applied("run-a"))
    }

    @Test
    fun scn003_aSessionIdleForAnHourIsSetAsideAsExpiredAndNothingIsStored() {
        val start = clock.now
        enroll("run-a")
        val before = history("run-a")
        clock.now = start.plus(idle)

        val code = isolated(intake.receive(message("run-a", arrival("EV-1", "PAC-A", "10:00"))))

        assertEquals("session_expired", code)
        assertEquals(before, history("run-a"))
        assertEquals(emptyList<Any?>(), applied("run-a"))
    }

    @Test
    fun scn003_aSessionOpenedFourHoursAgoIsSetAsideHoweverRecentlyItWasSeen() {
        val start = clock.now
        val first = enroll("run-a")
        val second = enroll("run-b")
        val seen = start.plus(lifetime).minusSeconds(60)
        sessions.age(first, start, seen)
        sessions.age(second, start, seen)

        clock.now = start.plus(lifetime).minusNanos(1)
        val inside = processed(intake.receive(message("run-a", arrival("EV-1", "PAC-A", "10:00"))))
        clock.now = start.plus(lifetime)
        val outside = isolated(intake.receive(message("run-b", arrival("EV-1", "PAC-B", "10:00"))))

        assertEquals("accepted" to null, outcome(inside))
        assertEquals("session_expired", outside)
        assertEquals(emptyList<Any?>(), applied("run-b"))
    }

    @Test
    fun scn003_aMessageIsNotActivityOfTheSessionSoItDoesNotKeepItAlive() {
        val start = clock.now
        enroll("run-a")
        clock.now = start.plusSeconds(59 * 60)
        val first = processed(intake.receive(message("run-a", arrival("EV-1", "PAC-A", "10:00"))))

        clock.now = start.plusSeconds(61 * 60)
        val second = isolated(intake.receive(message("run-a", triage("EV-2", "PAC-A", "10:05"))))

        assertEquals("accepted" to null, outcome(first))
        assertEquals("session_expired", second)
        assertEquals(listOf<Any?>("EV-1"), applied("run-a"))
    }

    @Test
    fun scn003_aRedeliveryForASessionThatExpiredIsSetAsideTooAsHttpAnswers401ToAnyRequest() {
        val start = clock.now
        enroll("run-a")
        val first = message("run-a", arrival("EV-1", "PAC-A", "10:00"), "rcpt-a1")
        processed(intake.receive(first))
        val before = history("run-a")
        clock.now = start.plus(idle).plusSeconds(1)

        assertEquals("session_expired", isolated(intake.receive(first)))
        assertEquals(before, history("run-a"))
    }

    @Test
    fun scn003_theIntakeAcceptsTheSessionsThatTheRuleOfSessionsKeepsActiveAndNoOthers() {
        val start = clock.now
        val cases = listOf(
            Triple(Duration.ZERO, Duration.ZERO, Duration.ofMinutes(59)),
            Triple(Duration.ZERO, Duration.ZERO, idle),
            Triple(Duration.ZERO, Duration.ofHours(3), Duration.ofHours(3).plusMinutes(59)),
            Triple(Duration.ZERO, Duration.ofHours(3), Duration.ofHours(4).minusNanos(1)),
            Triple(Duration.ZERO, Duration.ofHours(3), lifetime),
            Triple(Duration.ZERO, Duration.ofHours(3).plusMinutes(30), lifetime.plusMinutes(1)),
            Triple(Duration.ofHours(1), Duration.ofHours(1), Duration.ofHours(2).minusNanos(1)),
            Triple(Duration.ofHours(1), Duration.ofHours(1), Duration.ofHours(2)),
        )

        cases.forEachIndexed { index, (opened, seen, now) ->
            val run = "run-$index"
            val digest = enroll(run)
            sessions.age(digest, start + opened, start + seen)
            clock.now = start + now

            val answer = intake.receive(message(run, arrival("EV-1", "PAC-A", "10:00")))

            val active = Sessions.isActive(sessions.stored(digest), clock.now)
            assertEquals(active, answer is Intake.Processed, "case $index")
            if (!active) assertEquals("session_expired", isolated(answer), "case $index")
        }
    }

    // SCN-003: the receipt is read as the header of an HTTP request is.

    @Test
    fun scn003_aReceiptMayHoldATabAndTheUpperHalfOfLatin1AsAnHttpHeaderMay() {
        enroll("run-a")

        val tab = processed(intake.receive(message("run-a", arrival("EV-A1", "PAC-A", "10:00"), "with\ttab")))
        val accent = processed(intake.receive(message("run-a", triage("EV-A2", "PAC-A", "10:05"), "caf\u00e9")))

        assertEquals("accepted" to null, outcome(tab))
        assertEquals("accepted" to null, outcome(accent))
        assertEquals(listOf<Any?>("EV-A1", "EV-A2"), applied("run-a"))
    }

    @Test
    fun scn003_theOtherControlCharactersAreNotAReceipt() {
        enroll("run-a")
        val good = arrival("EV-1", "PAC-A", "10:00")

        listOf("line\nfeed", "carriage\rreturn", "bell\u0007", "unit\u001fseparator", "del\u007f").forEach {
            assertEquals("idempotency_key_required", isolated(intake.receive(message("run-a", good, it))), it)
        }
        assertEquals(emptyList<Any?>(), applied("run-a"))
    }
}
