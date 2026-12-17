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

/** The readings of the queue and the alerts of a run, and the advance of its clock. */
@Component
class QueueService(
    private val store: EventStore,
    private val queue: QueueRecorder,
    private val clock: Clock,
) {
    @Autowired
    constructor(store: EventStore, queue: ObjectProvider<QueueRecorder>, clocks: ObjectProvider<Clock>) :
        this(store, queue.getIfAvailable { QueueRecorder.NONE }, clocks.getIfAvailable { Clock.systemUTC() })

    private val json = JsonMapper()

    /** The queue of the active run of [session], or null when the session has none. A read stores nothing. */
    @OptIn(RequiresOwnedRun::class)
    fun queue(session: String): Map<String, Any?>? = store.transaction {
        store.activeRun(session)?.let { queueOfRun(it.runId) }
    }

    /** The queue of the run at its last revision. The caller must know that the run is the session's own. */
    @RequiresOwnedRun
    fun queueOfRun(runId: String): Map<String, Any?> = store.transaction {
        store.stable(runId, now()) { state ->
            QueueView.queue(state, store.events(runId, state.receipts), queue.records(runId), queue.mode(runId))
        }
    }

    /** The alerts of the active run of [session], or null when the session has none. A read stores nothing. */
    @OptIn(RequiresOwnedRun::class)
    fun alerts(session: String): Map<String, Any?>? = store.transaction {
        store.activeRun(session)?.let { alertsOfRun(it.runId) }
    }

    /** The alerts the run emitted up to its last revision, each one once. The caller must know that the run is the session's own. */
    @RequiresOwnedRun
    fun alertsOfRun(runId: String): Map<String, Any?> = store.transaction {
        store.stable(runId, now()) { state -> QueueView.alerts(state, queue.records(runId), queue.mode(runId)) }
    }

    /**
     * Moves the clock of the live run of [session] by [seconds], from one to a day, and records every threshold crossed
     * on the way even if no event falls in between. The answer is stored under [key], refusals of the limits too, so a
     * retry answers the same and changes nothing. A request that is not a whole number of seconds leaves its key free.
     */
    fun advance(session: String, key: String, seconds: Long?): Reply = store.transaction {
        if (!store.lockSession(session)) return@transaction failure(401, "session_required")
        // Read under the lock: the request may have waited for it, and the revision it writes must not be dated
        // before the one of the request that held it.
        val now = now()
        val wanted = seconds?.takeIf { it >= 1 }
        val digest = wanted?.let(::digest)
        // The key is looked up before the run is: a retry is answered from the record whichever run is active now.
        val earlier = digest?.let { store.action(session, key) }
        if (earlier != null) {
            return@transaction if (earlier.digest == digest) Reply(earlier.status, earlier.body) else failure(409, "idempotency_conflict")
        }
        val active = store.activeRun(session) ?: return@transaction failure(401, "session_required")
        // A replay answers first, so asking to move it never depends on the number of seconds.
        if (queue.mode(active.runId) == RunMode.REPLAY) return@transaction failure(409, "replay_read_only")
        if (wanted == null || digest == null) return@transaction failure(422, "invalid_seconds")
        val run = store.lock(active.runId, now)
        // The mode is read again under the lock: a file that was being imported into the run has committed by now.
        if (queue.mode(active.runId) == RunMode.REPLAY) return@transaction failure(409, "replay_read_only")
        val tooLong = wanted > RunClock.MAX_ADVANCE.seconds
        val target = if (tooLong) run.clock else run.clock.plusSeconds(wanted)
        val refused = when {
            tooLong -> "clock_advance_exceeded"
            target > RunClock.ORIGIN + RunClock.HORIZON -> "clock_horizon_exceeded"
            else -> null
        }
        if (refused != null) {
            val refusal = failure(422, refused)
            store.record(session, key, active, run.revision, StoredReply(digest, refusal.status, refusal.body))
            return@transaction refusal
        }
        val tracker = queue.session(run) { store.events(run.runId, run.receipts) }
        tracker.before(target, run.receipts, Place.CLOCK)
        tracker.after()
        val revision = run.revision + 1
        store.save(RunState(run.runId, revision, target, now, run.receipts, tracker.last))
        val reply = Reply(200, json.writeValueAsString(linkedMapOf("now" to HistoryView.wire(target), "revision" to revision)))
        store.record(session, key, active, revision, StoredReply(digest, reply.status, reply.body))
        reply
    }

    private fun now(): Instant = clock.instant().truncatedTo(ChronoUnit.MICROS)

    private fun failure(status: Int, code: String) = Reply(status, json.writeValueAsString(mapOf("code" to code)))

    private fun digest(seconds: Long): String = HexFormat.of().formatHex(
        MessageDigest.getInstance("SHA-256").digest("POST /api/v1/clock/advance {\"seconds\":$seconds}".toByteArray()),
    )
}
