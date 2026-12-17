package dev.urgencia.app

import java.io.File
import java.security.MessageDigest
import java.time.Instant
import java.time.OffsetDateTime
import java.util.HexFormat
import java.util.UUID
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.support.StaticListableBeanFactory
import org.springframework.mock.web.MockHttpServletRequest
import tools.jackson.databind.json.JsonMapper

/**
 * The import of a day of events into a replay run (SCN-014, SCN-007): the two cuts, the alerts at the instants of the
 * admitted events, the refusal of every new action and the separation from the live shift. The file of the tests is
 * synthetic. The official day is contrasted only when `URGENCY_OFFICIAL_EVENTS` and `URGENCY_OFFICIAL_EXAMPLES` name
 * its files, so nothing of the package is kept in the repository.
 */
@Tag("replay")
@Suppress("UNCHECKED_CAST")
abstract class ReplayScenariosTest {
    companion object {
        private fun line(id: String, patient: String, kind: String, time: String, category: Int? = null, box: String? = null): String {
            val extra = (category?.let { ",\"categoria\":$it" } ?: "") + (box?.let { ",\"box\":\"$it\"" } ?: "")
            return """{"event_id":"$id","paciente_id":"$patient","tipo":"$kind","fecha_hora":"2026-12-16T$time"$extra}"""
        }

        /**
         * A short day with a duplicate and a rejection before noon, a row dated after noon that closes the cut, and a row
         * dated before noon that arrives after it. The twelve first rows are the noon cut and the sixteen are the day.
         */
        fun syntheticDay(): ByteArray = listOf(
            line("visit-104", "PAC-104", "llegada", "06:55"),
            line("triage-104", "PAC-104", "triage", "07:00", 4),
            line("visit-101", "PAC-101", "llegada", "09:55"),
            line("triage-101", "PAC-101", "triage", "10:00", 3),
            line("visit-102", "PAC-102", "llegada", "10:00"),
            line("triage-102", "PAC-102", "triage", "10:05", 4),
            line("visit-103", "PAC-103", "llegada", "10:15"),
            line("triage-103", "PAC-103", "triage", "10:20", 2),
            line("triage-103", "PAC-103", "triage", "10:20", 2),
            line("end-102", "PAC-102", "alta", "11:00"),
            line("visit-105", "PAC-105", "llegada", "11:50"),
            line("triage-105", "PAC-105", "triage", "11:55", 3),
            line("visit-106", "PAC-106", "llegada", "12:05"),
            line("start-103", "PAC-103", "inicio_atencion", "12:10", box = "BOX-1"),
            line("start-101", "PAC-101", "inicio_atencion", "11:58", box = "BOX-2"),
            line("triage-106", "PAC-106", "triage", "13:00", 4),
        ).joinToString("\n", postfix = "\n").toByteArray()

        /**
         * Sixteen C3 triaged every 25 minutes from 08:00, each arriving five minutes before. There are always five of them
         * waiting, so the saturation is seen at every event and the hour between alerts decides: it ends between events,
         * and the next alert comes with the next event that is admitted. Expected by hand: 09:40, 10:50, 12:05 and 13:20.
         */
        fun busyDay(): ByteArray = (0 until 16).flatMap { n ->
            val triaged = 8 * 60 + 25 * n
            fun wall(minutes: Int) = "%02d:%02d".format(minutes / 60, minutes % 60)
            listOf(
                line("visit-c$n", "PAC-C$n", "llegada", wall(triaged - 5)),
                line("triage-c$n", "PAC-C$n", "triage", wall(triaged), 3),
            )
        }.joinToString("\n", postfix = "\n").toByteArray()

        /** Four C3 of 10:40 and a C4 of 07:00 that rises at 11:00:01, then an arrival at 11:05. */
        fun saturatedDay(): ByteArray = (
            listOf(
                line("visit-old", "PAC-OLD", "llegada", "06:55"),
                line("triage-old", "PAC-OLD", "triage", "07:00", 4),
            ) + (1..4).flatMap { n ->
                listOf(
                    line("visit-b$n", "PAC-B$n", "llegada", "10:35"),
                    line("triage-b$n", "PAC-B$n", "triage", "10:40", 3),
                )
            } + line("visit-z", "PAC-Z", "llegada", "11:05")
            ).joinToString("\n", postfix = "\n").toByteArray()
    }

    private val clock = EventScenariosTest.Ticking(Instant.parse("2026-12-17T12:00:00Z"))
    private val json = JsonMapper()
    protected val run = "run-" + UUID.randomUUID().toString().take(8)
    protected lateinit var events: EventStore
    protected lateinit var records: QueueStore
    private lateinit var recorder: QueueRecorder
    private lateinit var processor: EventProcessor
    private lateinit var service: QueueService
    private lateinit var replay: ReplayService

    /** The storage under test. Calling it again must find what the earlier calls stored. */
    protected abstract fun stores(): Pair<EventStore, QueueStore>

    /** How many rows the run has of its own in the table of runs: one once any request locked it. */
    protected abstract fun runRows(runId: String): Int

    protected open fun close() {}

    @BeforeEach
    fun start() = build()

    @AfterEach
    fun stop() = close()

    /** The services are replaced by new ones over the stored rows. */
    protected fun restart() {
        close()
        build()
    }

    private fun build() {
        val (eventStore, recordStore) = stores()
        events = eventStore
        records = recordStore
        recorder = QueueRecorder(recordStore)
        processor = EventProcessor(eventStore, clock, recorder)
        service = QueueService(eventStore, recorder, clock)
        replay = ReplayService(processor, eventStore, recorder, clock)
    }

    protected fun import(bytes: ByteArray, runId: String = run): Reply = replay.import(runId, bytes)

    private fun evidence(runId: String = run): Map<String, Any?> {
        val reply = replay.evidence(runId)
        assertEquals(200, reply.status)
        return json.readValue(reply.body, Map::class.java) as Map<String, Any?>
    }

    private fun rows(document: Map<String, Any?>, name: String) = document[name] as List<Map<String, Any?>>

    private fun snapshot(document: Map<String, Any?>, name: String) = (document["snapshots"] as Map<String, Any?>)[name] as Map<String, Any?>

    private fun normalized(document: Map<String, Any?>): Any? = json.readValue(json.writeValueAsString(document), Map::class.java)

    private fun wire(time: String) = HistoryView.wire(OffsetDateTime.parse("2026-12-16T$time:00-03:00").toInstant())

    private fun sha256(bytes: ByteArray) = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

    // SCN-014: one import of the whole file gives a replay run with the two cuts.

    @Test
    fun scn014_theImportOfAFileAnswers202WithTheRunItCreated() {
        val reply = import(syntheticDay())

        assertEquals(202, reply.status)
        assertEquals(mapOf("runId" to run), json.readValue(reply.body, Map::class.java))
        assertEquals(RunMode.REPLAY, recorder.mode(run))
    }

    @Test
    fun scn014_theEvidenceKeepsTheOriginOfTheRunTheTotalsAndTheDigestOfTheFile() {
        val bytes = syntheticDay()
        import(bytes)

        val evidence = evidence()

        assertEquals(run, evidence["runId"])
        assertEquals("import", evidence["source"])
        assertEquals("replay", evidence["mode"])
        assertEquals("passed", evidence["status"])
        assertEquals(sha256(bytes), evidence["inputSha256"])
        assertEquals(14, evidence["accepted"])
        assertEquals(1, evidence["duplicates"])
        assertEquals(1, evidence["rejected"])
        assertNull(evidence["caseId"])
        assertEquals(
            listOf(mapOf("name" to "rows", "passed" to true, "expected" to "16", "observed" to "16")),
            evidence["checks"],
        )
        val lines = rows(evidence, "lines")
        assertEquals((1..16).toList(), lines.map { it["line"] })
        assertEquals("duplicate", lines[8]["outcome"])
        assertEquals("rejected", lines[9]["outcome"])
        assertEquals("end-102", lines[9]["eventId"])
        assertTrue((lines[9]["reason"] as String).isNotBlank())
        assertEquals(setOf("line", "eventId", "outcome", "reason"), lines[0].keys)
        assertEquals(wire("13:00"), evidence["queue"].let { (it as Map<*, *>)["simulatedAt"] })
    }

    @Test
    fun scn014_theNoonCutClosesAtTheFirstRowDatedAfterNoonAndTheFinalCutIsTheLastRow() {
        import(syntheticDay())

        val evidence = evidence()
        val noon = snapshot(evidence, "noon")
        val final = snapshot(evidence, "final")

        assertEquals(wire("12:00"), noon["simulatedAt"])
        assertEquals(12, noon["rows"])
        assertEquals(10, noon["accepted"])
        assertEquals(1, noon["duplicates"])
        assertEquals(1, noon["rejected"])
        assertEquals(listOf("end-102"), noon["rejectedIds"])
        assertEquals(
            listOf(
                mapOf("patientId" to "PAC-103", "category" to 2, "escalated" to false),
                mapOf("patientId" to "PAC-104", "category" to 3, "escalated" to true),
                mapOf("patientId" to "PAC-101", "category" to 3, "escalated" to false),
                mapOf("patientId" to "PAC-105", "category" to 3, "escalated" to false),
                mapOf("patientId" to "PAC-102", "category" to 4, "escalated" to false),
            ),
            noon["queue"],
        )
        assertEquals(wire("13:00"), final["simulatedAt"])
        assertEquals(16, final["rows"])
        assertEquals(14, final["accepted"])
        assertEquals(listOf("end-102"), final["rejectedIds"])
        assertEquals(listOf("PAC-104", "PAC-105", "PAC-102", "PAC-106"), rows(final, "queue").map { it["patientId"] })
        assertEquals(listOf(true, false, false, false), rows(final, "queue").map { it["escalated"] })
        assertEquals(emptyList<Any?>(), final["saturationAlerts"])
        assertEquals(setOf("simulatedAt", "rows", "accepted", "duplicates", "rejected", "rejectedIds", "queue", "saturationAlerts"), final.keys)
    }

    @Test
    fun scn014_aDayThatEndsBeforeNoonHasItsNoonCutAtTheEnd() {
        import(syntheticDay().decodeToString().lines().filter { it.isNotBlank() }.take(8).joinToString("\n").toByteArray())

        val evidence = evidence()

        assertEquals(wire("12:00"), snapshot(evidence, "noon")["simulatedAt"])
        assertEquals(8, snapshot(evidence, "noon")["rows"])
        assertEquals(wire("10:20"), snapshot(evidence, "final")["simulatedAt"])
        assertEquals(
            listOf("PAC-103", "PAC-104", "PAC-101", "PAC-102"),
            rows(snapshot(evidence, "noon"), "queue").map { it["patientId"] },
        )
    }

    @Test
    fun scn014_theProjectionsOfTheEvidenceAreThoseOfTheLastRevisionOfTheReplay() {
        import(syntheticDay())

        val evidence = evidence()

        val queue = evidence["queue"] as Map<*, *>
        val alerts = evidence["alerts"] as Map<*, *>
        val history = evidence["history"] as Map<*, *>
        assertEquals(normalized(service.queue(run)), queue)
        assertEquals(normalized(service.alerts(run)), alerts)
        assertEquals(normalized(processor.history(run)), history)
        assertEquals(evidence["revision"], queue["revision"])
        assertEquals("replay", queue["mode"])
        assertEquals("replay", alerts["mode"])
        assertEquals(null, queue["nextEligibleVisitId"])
        assertTrue(rows(queue as Map<String, Any?>, "items").all { it["eligible"] == false })
    }

    // SCN-014: a replay is read only, and the live shift is another run with its own clock.

    @Test
    fun scn014_everyNewActionOnAReplayAnswers409AndChangesNothing() {
        import(syntheticDay())
        val before = evidence()

        val event = IncomingEvent("visit-107", "PAC-107", EventKind.ARRIVAL, Instant.parse("2026-12-16T17:00:00Z"), null, null)
        val posted = processor.record(run, "key-after", event)
        val advanced = service.advance(run, "advance-after", 60)

        assertEquals(409, posted.status)
        assertEquals("""{"code":"replay_read_only"}""", posted.body)
        assertEquals(409, advanced.status)
        assertEquals("""{"code":"replay_read_only"}""", advanced.body)
        assertEquals(before, evidence())
        assertEquals(409, processor.record(run, "key-after", event).status)
    }

    @Test
    fun scn014_theLiveShiftKeepsItsOwnClockWhileAReplayIsImported() {
        val live = "$run-live"
        processor.record(live, "key-1", IncomingEvent("visit-1", "PAC-1", EventKind.ARRIVAL, Instant.parse("2026-12-16T13:00:00Z"), null, null))
        val before = service.queue(live)

        import(syntheticDay())

        assertEquals(before, service.queue(live))
        assertEquals("live", service.queue(live)["mode"])
        assertEquals(wire("10:00"), service.queue(live)["simulatedAt"])
        assertEquals(wire("13:00"), service.queue(run)["simulatedAt"])
        assertEquals(200, service.advance(live, "advance-1", 60).status)
        assertEquals(wire("13:00"), service.queue(run)["simulatedAt"])
    }

    @Test
    fun scn014_aReplayCanOnlyBeCreatedInAnEmptyRun() {
        processor.record(run, "key-1", IncomingEvent("visit-1", "PAC-1", EventKind.ARRIVAL, Instant.parse("2026-12-16T13:00:00Z"), null, null))

        val refused = import(syntheticDay())

        assertEquals(409, refused.status)
        assertEquals("""{"code":"run_not_empty"}""", refused.body)
        assertEquals(RunMode.LIVE, recorder.mode(run))
        import(syntheticDay(), "$run-two")
        assertEquals(409, import(syntheticDay(), "$run-two").status)
    }

    // SCN-007 in replay: the alert is dated at the admitted event that observes the saturation.

    @Test
    fun scn007_theReplayDatesTheAlertAtTheNextAdmittedEventNotAtTheRise() {
        import(saturatedDay())

        val evidence = evidence()

        assertEquals(listOf(wire("11:05")), snapshot(evidence, "final")["saturationAlerts"])
        assertEquals(
            listOf("saturation" to wire("11:05")),
            rows(evidence["alerts"] as Map<String, Any?>, "items").filter { it["type"] == "saturation" }.map { it["type"] to it["at"] },
        )
        val rises = rows(evidence["history"] as Map<String, Any?>, "transitions").filter { it["reason"] == "wait_above_double_target" }
        assertEquals(listOf(wire("11:05")), rises.map { it["at"] })
    }

    // The file is checked before any run changes.

    @Test
    fun theFileIsCheckedBeforeTheRunChanges() {
        val good = line("visit-1", "PAC-1", "llegada", "10:00")
        val cases = mapOf(
            "empty" to Pair("".toByteArray(), 422),
            "blank lines only" to Pair("\n\n".toByteArray(), 422),
            "not json" to Pair("$good\nnot json\n".toByteArray(), 422),
            "outside the schema" to Pair("""$good
{"event_id":"EV-2","paciente_id":"PAC-2","tipo":"salto","fecha_hora":"2026-12-16T10:00"}""".toByteArray(), 422),
            "not utf-8" to Pair(byteArrayOf('{'.code.toByte(), 0xC3.toByte(), 0x28, '}'.code.toByte()), 400),
            "too many lines" to Pair(List(5001) { good }.joinToString("\n").toByteArray(), 422),
            "too large" to Pair(ByteArray(2 * 1024 * 1024 + 1) { 'a'.code.toByte() }, 413),
        )

        for ((name, case) in cases) {
            val reply = import(case.first)
            assertEquals(case.second, reply.status, name)
            assertEquals(RunMode.LIVE, recorder.mode(run), name)
            assertEquals(0, service.queue(run)["revision"], name)
        }
        assertEquals(202, import(List(5000) { good }.joinToString("\n").toByteArray()).status)
    }

    @Test
    fun theEvidenceOfARunThatWasNotImportedIsNotFound() {
        assertEquals(404, replay.evidence(run).status)
        processor.record(run, "key-1", IncomingEvent("visit-1", "PAC-1", EventKind.ARRIVAL, Instant.parse("2026-12-16T13:00:00Z"), null, null))
        assertEquals(404, replay.evidence(run).status)
        assertEquals("""{"code":"evidence_not_found"}""", replay.evidence(run).body)
    }

    @Test
    fun aFileWhoseEventsLeaveTheLimitsOfTheClockIsRefusedWhole() {
        val far = listOf(
            line("visit-1", "PAC-1", "llegada", "10:00"),
            """{"event_id":"visit-2","paciente_id":"PAC-2","tipo":"llegada","fecha_hora":"2026-12-17T12:00"}""",
        ).joinToString("\n").toByteArray()

        val refused = import(far)

        assertEquals(422, refused.status)
        assertEquals("""{"code":"clock_advance_exceeded"}""", refused.body)
        assertEquals(RunMode.LIVE, recorder.mode(run))
        assertEquals(0, service.queue(run)["revision"])
    }

    // A write that waits for the lock of a run while a file becomes its replay must find the replay once it has the lock.

    private fun becomingReplayOnLock(): EventStore {
        var pending = true
        val inner = events
        return object : EventStore by inner {
            override fun lock(runId: String, now: Instant): RunState {
                val state = inner.lock(runId, now)
                if (pending) {
                    pending = false
                    records.open(runId, RunProfile(RunMode.REPLAY, "import", sha256(syntheticDay()), 16))
                }
                return state
            }
        }
    }

    @Test
    fun scn014_anEventThatWaitsForTheLockWhileTheRunBecomesAReplayAnswers409() {
        val arrival = IncomingEvent("visit-9", "PAC-9", EventKind.ARRIVAL, Instant.parse("2026-12-16T13:00:00Z"), null, null)

        val answer = EventProcessor(becomingReplayOnLock(), clock, recorder).record(run, "key-race", arrival)

        assertEquals(409, answer.status)
        assertEquals("""{"code":"replay_read_only"}""", answer.body)
        assertEquals(0, service.queue(run)["revision"])
        assertEquals(emptyList<Any?>(), rows(service.queue(run), "waitingTriage"))
    }

    @Test
    fun scn014_anAdvanceThatWaitsForTheLockWhileTheRunBecomesAReplayAnswers409() {
        val answer = QueueService(becomingReplayOnLock(), recorder, clock).advance(run, "advance-race", 60)

        assertEquals(409, answer.status)
        assertEquals("""{"code":"replay_read_only"}""", answer.body)
        assertEquals(0, service.queue(run)["revision"])
        assertEquals(wire("00:00"), service.queue(run)["simulatedAt"])
    }

    // The import opens the run of the session and reads the file in one transaction, so a file that fails leaves nothing.

    private fun upload(bytes: ByteArray): MockHttpServletRequest {
        val request = MockHttpServletRequest("POST", "/api/v1/imports")
        request.contentType = "application/x-ndjson"
        request.addHeader("Idempotency-Key", "key-import")
        request.setContent(bytes)
        return request
    }

    /** An import route whose session opens [fresh] by taking its lock, as the session layer does with its own tables. */
    private fun importApi(fresh: String): ImportApi {
        val beans = StaticListableBeanFactory()
        beans.addBean("scope", RunScope { "run-active" })
        beans.addBean("opening", RunOpening { events.lock(fresh, Instant.now()); fresh })
        return ImportApi(replay, beans.getBeanProvider(RunScope::class.java), beans.getBeanProvider(RunOpening::class.java))
    }

    @Test
    fun scn014_aFileThatFailsWhileItIsAppliedLeavesNoRunBehind() {
        val fresh = "$run-fresh"
        val file = listOf(
            line("end-1", "PAC-1", "alta", "20:00"),
            """{"event_id":"visit-2","paciente_id":"PAC-2","tipo":"llegada","fecha_hora":"2026-12-17T10:00"}""",
        ).joinToString("\n").toByteArray()
        val api = importApi(fresh)

        val answer = api.import(upload(file))

        assertEquals(422, answer.statusCode.value())
        assertEquals("""{"code":"clock_advance_exceeded"}""", answer.body)
        assertEquals(0, runRows(fresh))
        assertNull(records.profile(fresh))
        assertEquals(emptyMap<String, String>(), records.snapshots(fresh))
        assertEquals(202, api.import(upload(syntheticDay())).statusCode.value())
        assertEquals(1, runRows(fresh))
        assertEquals(RunMode.REPLAY, recorder.mode(fresh))
    }

    @Test
    fun aRejectedRowOutsideTheLimitsOfTheClockDoesNotRefuseTheFile() {
        val far = """{"event_id":"end-9","paciente_id":"PAC-9","tipo":"alta","fecha_hora":"2026-12-31T10:00"}"""

        val reply = import(syntheticDay() + "$far\n".toByteArray())

        assertEquals(202, reply.status)
        val evidence = evidence()
        assertEquals(2, evidence["rejected"])
        assertEquals(17, rows(evidence, "lines").size)
        assertEquals(wire("13:00"), snapshot(evidence, "final")["simulatedAt"])
    }

    @Test
    fun scn014_theCutsAndTheEvidenceAreTheSameAfterARestart() {
        import(syntheticDay())
        val before = evidence()
        val arrival = IncomingEvent("visit-9", "PAC-9", EventKind.ARRIVAL, Instant.parse("2026-12-16T13:00:00Z"), null, null)

        restart()

        assertEquals(before, evidence())
        assertEquals(RunMode.REPLAY, recorder.mode(run))
        assertEquals(409, processor.record(run, "key-after-restart", arrival).status)
        assertEquals(before, evidence())
    }

    // SCN-007 in replay: the hour between alerts ends between events, and the next admitted event brings the next alert.

    @Test
    fun scn007_aBusyDayHasOneAlertPerHourAtTheNextAdmittedEvent() {
        import(busyDay())

        val evidence = evidence()
        val noon = snapshot(evidence, "noon")

        assertEquals(listOf("09:40", "10:50", "12:05", "13:20").map { wire(it) }, snapshot(evidence, "final")["saturationAlerts"])
        assertEquals(listOf("09:40", "10:50").map { wire(it) }, noon["saturationAlerts"])
        assertEquals(20, noon["rows"])
        assertEquals(32, snapshot(evidence, "final")["rows"])
        assertEquals(
            listOf("09:40", "10:50", "12:05", "13:20").map { wire(it) },
            rows(evidence["alerts"] as Map<String, Any?>, "items").filter { it["type"] == "saturation" }.map { it["at"] },
        )
        assertEquals(wire("14:15"), snapshot(evidence, "final")["simulatedAt"])
    }

    // The official day, contrasted with the figures of its own example file when both files are given.

    @Test
    fun scn014_theOfficialDayHasTheCutsAndTheAlertsOfItsExample() {
        val eventsPath = System.getenv("URGENCY_OFFICIAL_EVENTS")?.takeIf { it.isNotBlank() }
        val examplesPath = System.getenv("URGENCY_OFFICIAL_EXAMPLES")?.takeIf { it.isNotBlank() }
        assumeTrue(eventsPath != null && examplesPath != null, "URGENCY_OFFICIAL_EVENTS and URGENCY_OFFICIAL_EXAMPLES name the files of the package")
        val bytes = File(requireNotNull(eventsPath)).readBytes()
        val example = (json.readValue(File(requireNotNull(examplesPath)).readText(), Map::class.java)["dia_completo"] as Map<*, *>)

        assertEquals(202, import(bytes).status)
        val evidence = evidence()
        val noon = snapshot(evidence, "noon")
        val final = snapshot(evidence, "final")

        assertEquals(sha256(bytes), evidence["inputSha256"])
        assertEquals(wire("12:00"), noon["simulatedAt"])
        assertEquals(161, noon["rows"])
        assertEquals(152, noon["accepted"])
        assertEquals(5, noon["duplicates"])
        assertEquals(4, noon["rejected"])
        assertEquals(example["rechazados"], noon["rejectedIds"])
        val expected = (example["cola_esperada"] as List<*>).map { it as Map<*, *> }
        assertEquals(25, expected.size)
        assertEquals(
            expected.map { Triple(it["paciente_id"], it["categoria_efectiva"], it["escalada"]) },
            rows(noon, "queue").map { Triple(it["patientId"], it["category"], it["escalated"]) },
        )
        val official = (example["alertas_saturacion_a_lo_largo_del_dia"] as List<*>).map { instantOf(it as String) }
        assertEquals(11, official.size)
        assertEquals(official, (final["saturationAlerts"] as List<*>).map { instantOf(it as String) })
        assertEquals(official.take(4), (noon["saturationAlerts"] as List<*>).map { instantOf(it as String) })
        assertEquals(wire("18:37"), final["simulatedAt"])
        assertEquals(311, final["rows"])
        assertEquals(298, final["accepted"])
        assertEquals(9, final["duplicates"])
        assertEquals(4, final["rejected"])
        assertEquals(46, (final["queue"] as List<*>).size)
        val categories = rows(final, "queue").map { it["category"] as Int }
        assertEquals(categories.sorted(), categories)
        assertEquals(409, processor.record(run, "key-after", IncomingEvent("visit-x", "PAC-X", EventKind.ARRIVAL, Instant.parse("2026-12-17T01:00:00Z"), null, null)).status)
    }

    private fun instantOf(text: String): Instant =
        (EventTime.parseLocal(text) ?: OffsetDateTime.parse(text)).toInstant()
}
