package dev.urgencia.app

import java.nio.ByteBuffer
import java.security.MessageDigest
import java.time.Clock
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.HexFormat
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.stereotype.Component
import tools.jackson.databind.json.JsonMapper

/**
 * The explicit cases of the criteria. A case opens a new run for the session, in the same transaction that stores the
 * answer under the key of the action, and fills it with the events of its script. The cases that order a box then ask
 * Camas for their mode and order the box, which is what the run shows when Asignaciones answers. The evidence of the
 * run is the check of the case, calculated from the public projections of one revision of the run. The case `jornada`
 * replays the file of the day that the deployment hands to the service, with the cuts of an import, and is blocked
 * without it.
 */
@Component
class CaseService(
    private val processor: EventProcessor,
    private val store: EventStore,
    private val queue: QueueRecorder,
    private val cases: CaseRecorder,
    private val orders: OrderService,
    private val reading: QueueService,
    private val clock: Clock,
    private val opening: RunOpening,
    private val days: DayFile = DayFile.NONE,
) : RunEvidence {
    @Autowired
    constructor(
        processor: EventProcessor,
        store: EventStore,
        queue: ObjectProvider<QueueRecorder>,
        cases: CaseRecorder,
        orders: OrderService,
        reading: QueueService,
        clocks: ObjectProvider<Clock>,
        opening: RunOpening,
        days: ObjectProvider<DayFile>,
    ) : this(
        processor, store, queue.getIfAvailable { QueueRecorder.NONE }, cases, orders, reading,
        clocks.getIfAvailable { Clock.systemUTC() }, opening, days.getIfAvailable { DayFile.NONE },
    )

    private val log = LoggerFactory.getLogger(javaClass)
    private val json = JsonMapper()

    /**
     * Opens the run of [name] for [session]. The same request under the same [key] answers the same run and opens no
     * other. A name that is not a case is not found. A case that orders a box is accepted only when its order is placed:
     * until then the answer is `503 assignments_unavailable`, and repeating the request under the same key goes on from
     * the step that did not end.
     */
    fun run(session: String, key: String, name: String): Reply {
        val case = CaseId.of(name) ?: return failure(404, "not_found")
        val digest = digest(case)
        val reply = store.transaction {
            if (!store.lockSession(session)) return@transaction failure(401, "session_required")
            val earlier = store.action(session, key)
            when {
                earlier == null -> open(session, key, digest, case)
                earlier.digest == digest -> Reply(earlier.status, earlier.body)
                else -> failure(409, "idempotency_conflict")
            }
        }
        if (reply.status != 202) return reply
        return order(session, case, json.readTree(reply.body).get("runId").asString()) ?: reply
    }

    private fun open(session: String, key: String, digest: String, case: CaseId): Reply {
        val opened = opening.open(session)
        val runId = opened.runId
        // The run exists at its origin before the case refers to it.
        store.lock(runId, now())
        cases.open(runId, case)
        val script = CaseScripts.of(case)
        if (script != null) {
            processor.seed(runId, script.events, script.until, script.allowed)
            if (CaseScripts.simulation(case) == null) cases.capture(store.run(runId, now()), store, queue)
        } else {
            val day = days.read()?.let(::day)
            // Without the file of the day the case can only be a replay with nothing in it.
            if (day == null) {
                queue.open(runId, RunProfile(RunMode.REPLAY, SOURCE, null, null))
            } else {
                val refusal = processor.replay(runId, day.sha256, day.lines, day.events, SOURCE)
                check(refusal == null) { "The file of the day was refused: $refusal" }
            }
        }
        val reply = Reply(202, json.writeValueAsString(mapOf("runId" to runId)))
        store.record(session, key, opened, store.run(runId, now()).revision, StoredReply(digest, reply.status, reply.body))
        return reply
    }

    /**
     * The order of the cases that make one, outside the transaction that opened the run: Asignaciones asks back
     * for the permission of the order. Both steps carry keys of the new run, so repeating the request repeats nothing.
     * Returns null when the order is placed, or the refusal that tells the caller to repeat the request.
     *
     * The mode is asked for the run of the case, and the service refuses it, before asking Camas, when another page
     * made another run the active one in between. The dispatch carries the revision that this call read, so a key that
     * already holds its answer is looked up first: its digest has the revision of the first call, which the run has
     * left behind.
     */
    private fun order(session: String, case: CaseId, runId: String): Reply? {
        val mode = CaseScripts.simulation(case) ?: return null
        val taken = orders.simulate(session, "$runId-mode", mode, null, runId)
        if (taken.status != 200) return unplaced("mode", taken)
        val (placed, revision) = store.transaction { store.action(session, "$runId-dispatch") to store.run(runId, now()).revision }
        if (placed?.status == 202) return null
        val ordered = orders.dispatch(session, "$runId-dispatch", runId, revision.toLong())
        return if (ordered.status == 202) null else unplaced("dispatch", ordered)
    }

    /** The events of the file of the day, or null when one of its lines is not an event. */
    private fun day(bytes: ByteArray): Day? {
        val text = runCatching { Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString() }.getOrNull() ?: return null
        val lines = text.split('\n').let { if (it.last().isEmpty()) it.dropLast(1) else it }.map { it.removeSuffix("\r") }
        if (lines.isEmpty()) return null
        val events = lines.map { line -> JsonlEventAdapter.normalizeLine(line)?.let(EventInput::event) ?: return null }
        return Day(events, HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)), lines.size)
    }

    private class Day(val events: List<IncomingEvent>, val sha256: String, val lines: Int)

    /** The order was not placed, and nothing says that it never will be: the same request goes on from this step. */
    private fun unplaced(step: String, refusal: Reply): Reply {
        log.warn("case_order_unplaced {} {}", step, refusal.status)
        return failure(503, "assignments_unavailable")
    }

    /**
     * The evidence of the run when it answers a case, or null when it does not. The caller must know that the run is
     * the session's own. The three projections have to share a revision, so a run that moves while it is read is read
     * again, and one that does not settle reports no result yet.
     */
    @RequiresOwnedRun
    override fun of(runId: String): Map<String, Any?>? {
        val case = store.transaction { cases.caseOf(runId) } ?: return null
        if (case == CaseId.JORNADA) return day(runId) ?: CaseEvidence.blocked(runId, revision(runId))
        store.transaction { cases.evidence(runId) }?.let { return it }
        // Pending orders and runs created before evidence was persisted still need a consistent live projection.
        repeat(READS) {
            val projected = reading.queueOfRun(runId)
            val alerts = reading.alertsOfRun(runId)
            val history = processor.historyOfRun(runId)
            val shown = projected["revision"] as Int
            if (alerts["revision"] == shown && history["revision"] == shown) {
                return CaseEvidence.of(case, projected, alerts, history) ?: CaseEvidence.processing(case, runId, shown)
            }
        }
        return CaseEvidence.processing(case, runId, revision(runId))
    }

    /**
     * The evidence of the day of [runId], or null when its run replays no file. The views and the cuts come from one
     * transaction: the run is read-only, so they share the last revision.
     */
    private fun day(runId: String): Map<String, Any?>? = store.transaction {
        val profile = queue.profile(runId)
        val lines = profile?.lines ?: return@transaction null
        val state = store.run(runId, now())
        val events = store.events(runId, state.receipts)
        val records = queue.records(runId)
        val snapshots = queue.snapshots(runId).mapValues { json.readValue(it.value, Map::class.java) }
        CaseEvidence.day(
            events.size, lines, profile.inputSha256, snapshots, QueueView.queue(state, events, records, RunMode.REPLAY),
            QueueView.alerts(state, records, RunMode.REPLAY), QueueView.history(state, events, records),
        )
    }

    private fun revision(runId: String): Int = store.transaction { store.run(runId, now()).revision }

    private fun now(): Instant = clock.instant().truncatedTo(ChronoUnit.MICROS)

    private fun digest(case: CaseId): String =
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest("POST /api/v1/cases/${case.wire} {}".toByteArray()))

    private fun failure(status: Int, code: String) = Reply(status, json.writeValueAsString(mapOf("code" to code)))

    private companion object {
        const val SOURCE = "case"
        const val READS = 3
    }
}
