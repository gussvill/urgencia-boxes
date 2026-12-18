package dev.urgencia.app

import java.security.MessageDigest
import java.time.Clock
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.HexFormat
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.stereotype.Component
import tools.jackson.databind.json.JsonMapper

/**
 * The explicit cases of the criteria. A case opens a new run for the session, in the same transaction that stores the
 * answer under the key of the action, and fills it with the events of its script. The cases that order a box then ask
 * Camas for their mode and order the box, which is what the run shows when Asignaciones answers. The evidence of the
 * run is the check of the case, calculated from the public projections of one revision of the run.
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
    ) : this(
        processor, store, queue.getIfAvailable { QueueRecorder.NONE }, cases, orders, reading,
        clocks.getIfAvailable { Clock.systemUTC() }, opening,
    )

    private val json = JsonMapper()

    /**
     * Opens the run of [name] for [session]. The same request under the same [key] answers the same run and opens no
     * other. A name that is not a case is not found.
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
        if (reply.status == 202) order(session, case, json.readTree(reply.body).get("runId").asString())
        return reply
    }

    private fun open(session: String, key: String, digest: String, case: CaseId): Reply {
        val opened = opening.open(session)
        val runId = opened.runId
        // The run exists at its origin before the case refers to it.
        store.lock(runId, now())
        cases.open(runId, case)
        val script = CaseScripts.of(case)
        // Without the package of the day the case can only be a replay with nothing in it.
        if (script == null) queue.open(runId, RunProfile(RunMode.REPLAY, SOURCE, null, null)) else processor.seed(runId, script.events, script.until, script.allowed)
        val reply = Reply(202, json.writeValueAsString(mapOf("runId" to runId)))
        store.record(session, key, opened, store.run(runId, now()).revision, StoredReply(digest, reply.status, reply.body))
        return reply
    }

    /**
     * The order of the cases that make one, outside the transaction that opened the run: Asignaciones asks back
     * for the permission of the order. Both steps carry keys of the new run, so repeating the request repeats nothing.
     * Nothing is ordered when another page made another run the active one in between.
     */
    private fun order(session: String, case: CaseId, runId: String) {
        val mode = CaseScripts.simulation(case) ?: return
        if (store.transaction { store.activeRun(session)?.runId } != runId) return
        if (orders.simulate(session, "$runId-mode", mode, null).status != 200) return
        val revision = store.transaction { store.run(runId, now()).revision }
        orders.dispatch(session, "$runId-dispatch", runId, revision.toLong())
    }

    /**
     * The evidence of the run when it answers a case, or null when it does not. The caller must know that the run is
     * the session's own. The three projections have to share a revision, so a run that moves while it is read is read
     * again, and one that does not settle reports no result yet.
     */
    @RequiresOwnedRun
    override fun of(runId: String): Map<String, Any?>? {
        val case = store.transaction { cases.caseOf(runId) } ?: return null
        if (case == CaseId.JORNADA) return CaseEvidence.blocked(runId, revision(runId))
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
