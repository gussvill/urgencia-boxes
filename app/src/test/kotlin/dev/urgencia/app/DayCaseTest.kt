package dev.urgencia.app

import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.time.Instant
import java.time.OffsetDateTime
import java.util.HexFormat
import java.util.UUID
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tools.jackson.databind.json.JsonMapper

/**
 * The case `jornada` with the file of the day that the deployment hands to the service: the day replays into the run of
 * the case, with its cuts at noon and at the end, and its evidence is checked against the literals of the official day.
 * The files here are synthetic, so their checks fail and say what they observed; the official day itself is contrasted
 * by the Newman suite, which mounts it and has the private reference. Without the file the case stays blocked.
 */
@OptIn(RequiresOwnedRun::class)
class DayCaseTest {
    private val clock = EventScenariosTest.Ticking(Instant.parse("2026-12-17T12:00:00Z"))
    private val events = EventProcessorTest.MemoryStore()
    private val orderStore = MemoryOrderStore()
    private val recorder = QueueRecorder(QueueScenariosTest.MemoryQueueStore(), orderStore)
    private val processor = EventProcessor(events, clock, recorder)
    private val reading = QueueService(events, recorder, clock)
    private val orders = OrderService(events, recorder, orderStore, OrderScenariosTest.FakeAssignments(), clock)
    private val opening = RunOpening { who ->
        events.directory.add(who, "run-" + UUID.randomUUID().toString().take(8))
        requireNotNull(events.directory.active(who))
    }
    private val json = JsonMapper()
    private val session = (UUID.randomUUID().toString() + UUID.randomUUID().toString()).replace("-", "").take(64)
    private var keys = 0

    @BeforeEach
    fun enroll() {
        events.directory.add(session, "run-first")
    }

    private fun service(day: DayFile) =
        CaseService(processor, events, recorder, CaseRecorder(MemoryCaseStore()), orders, reading, clock, opening, day)

    private fun start(service: CaseService): String {
        val reply = service.run(session, "case-key-${++keys}", "jornada")
        assertEquals(202, reply.status, reply.body)
        return json.readTree(reply.body).get("runId").asString()
    }

    private fun evidence(service: CaseService, runId: String): Map<String, Any?> = requireNotNull(service.of(runId)).also {
        assertNull(ContractSchema.fault("Evidence", it), "the evidence of $runId against the contract")
    }

    @Suppress("UNCHECKED_CAST")
    private fun rows(document: Any?, name: String) = (document as Map<String, Any?>)[name] as List<Map<String, Any?>>

    private fun sha256(bytes: ByteArray): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

    @Test
    fun theDayThatTheDeploymentHandsReplaysIntoTheRunOfTheCaseWithItsTwoCuts() {
        val day = ReplayScenariosTest.syntheticDay()
        val service = service { day }

        val runId = start(service)
        val evidence = evidence(service, runId)

        assertEquals(
            listOf(runId, "replay", "case", "jornada", sha256(day)),
            listOf(evidence["runId"], evidence["mode"], evidence["source"], evidence["caseId"], evidence["inputSha256"]),
        )
        val snapshots = evidence["snapshots"] as Map<*, *>
        assertEquals(listOf("2026-12-16T12:00:00-03:00", 12, 10), (snapshots["noon"] as Map<*, *>).let { listOf(it["simulatedAt"], it["rows"], it["accepted"]) })
        assertEquals(16, (snapshots["final"] as Map<*, *>)["rows"])
        for (view in listOf("queue", "alerts", "history")) {
            assertEquals(listOf(runId, evidence["revision"]), (evidence[view] as Map<*, *>).let { listOf(it["runId"], it["revision"]) }, view)
        }
        val noonWaiting = rows(snapshots["noon"], "queue").size
        val alerts = rows(evidence["alerts"], "items").count { it["type"] == "saturation" }
        assertEquals(
            listOf("rows=311/16", "noonWaiting=25/$noonWaiting", "alerts=11/$alerts"),
            rows(evidence, "checks").map { "${it["name"]}=${it["expected"]}/${it["observed"]}" },
        )
        assertEquals(listOf("failed", false), listOf(evidence["status"], rows(evidence, "checks").all { it["passed"] == true }), "a synthetic day is not the official one")
        assertEquals(evidence, evidence(service, runId), "reading again changes nothing")
        val refused = processor.record(session, "late", IncomingEvent("visit-902", "PAC-902", EventKind.ARRIVAL, at("08:00"), null, null))
        assertEquals("{\"code\":\"replay_read_only\"}", refused.body, "the day is read-only")
    }

    @Test
    fun theChecksOfTheDayPassOnlyWithTheCountsOfTheOfficialDayAndTheWholeFile() {
        fun day(rows: Int, lines: Int, noon: Int, alerts: Int): Map<String, Any?> {
            val queue = linkedMapOf<String, Any?>("runId" to "run-day", "revision" to 7, "mode" to "replay", "items" to emptyList<Any>())
            val marks = List(alerts) { mapOf("type" to "saturation", "at" to "2026-12-16T10:00:00-03:00") }
            val snapshots = mapOf("noon" to mapOf("queue" to List(noon) { mapOf("patientId" to "PAC-$it") }), "final" to mapOf("queue" to emptyList<Any>()))
            return CaseEvidence.day(rows, lines, "0".repeat(64), snapshots, queue, mapOf("items" to marks), mapOf("items" to emptyList<Any>()))
        }

        assertEquals("failed", day(311, 311, 25, 11)["status"])
        for (failed in listOf(day(310, 310, 25, 11), day(311, 312, 25, 11), day(311, 311, 24, 11), day(311, 311, 25, 10))) {
            assertEquals(listOf("failed", CaseEvidence.NOT_MET), listOf(failed["status"], failed["reason"]))
        }
    }

    @Test
    fun theOfficialFileAndItsOrderedResultsAreBothRequired() {
        val path = System.getenv("URGENCY_OFFICIAL_EVENTS")?.takeIf { it.isNotBlank() }
        org.junit.jupiter.api.Assumptions.assumeTrue(path != null)
        val bytes = Files.readAllBytes(Path.of(requireNotNull(path)))
        val original = service { bytes }
        val proof = evidence(original, start(original))
        assertEquals("passed", proof["status"], proof["reason"].toString())
        val changed = service { bytes.decodeToString().replace("PAC-204", "PAC-904").toByteArray() }
        val wrong = evidence(changed, start(changed))
        assertEquals("failed", wrong["status"])
        assertEquals(true, rows(wrong, "checks").all { it["passed"] == true })
        @Suppress("UNCHECKED_CAST")
        fun view(name: String) = proof[name] as Map<String, Any?>
        val cuts = view("snapshots")
        val noon = cuts["noon"] as Map<*, *>
        val reversed = rows(noon, "queue").reversed()
        val alerts = view("alerts")
        for (change in listOf("queue" to reversed, "rejectedIds" to emptyList<String>(), "saturationAlerts" to emptyList<String>())) {
            val modified = cuts + ("noon" to (noon + change))
            val result = CaseEvidence.day(311, 311, sha256(bytes), modified, view("queue"), alerts, view("history"))
            assertEquals("failed", result["status"], change.first)
        }
    }

    @Test
    fun withoutTheFileOfTheDayTheCaseIsBlockedWithItsReason() {
        val service = service(DayFile.NONE)
        val evidence = evidence(service, start(service))

        assertEquals(listOf("blocked", CaseEvidence.NO_PACKAGE), listOf(evidence["status"], evidence["reason"]))
        assertFalse("checks" in evidence)
    }

    @Test
    fun theConfiguredFileIsReadOnlyWhenItIsARegularFileOfTheDay(@TempDir directory: Path) {
        val file = directory.resolve("day.jsonl")
        Files.write(file, ReplayScenariosTest.syntheticDay())

        assertEquals(sha256(ReplayScenariosTest.syntheticDay()), ConfiguredDayFile(file.toString()).read()?.let(::sha256))
        assertNull(ConfiguredDayFile("").read(), "no path names no file")
        assertNull(ConfiguredDayFile(directory.toString()).read(), "a directory is not a day")
        assertNull(ConfiguredDayFile(directory.resolve("absent.jsonl").toString()).read(), "a missing file is not a day")
    }

    private fun at(time: String): Instant = OffsetDateTime.parse("2026-12-16T$time:00-03:00").toInstant()
}
