package dev.urgencia.app

import java.security.MessageDigest
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.HexFormat
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.stereotype.Component
import tools.jackson.databind.json.JsonMapper

/** Where the virtual clock of a run starts and how far events may move it. */
object RunClock {
    /** 2026-12-16T00:00:00 in America/Santiago. */
    val ORIGIN: Instant = Instant.parse("2026-12-16T03:00:00Z")
    val MAX_ADVANCE: Duration = Duration.ofSeconds(86_400)
    val HORIZON: Duration = Duration.ofHours(48)
}

/**
 * Applies events to a run in reception order. A request is atomic: its effects, its reply and the key it came
 * under are stored together, so retrying it, also after a restart, returns the first reply and changes nothing.
 */
@Component
class EventProcessor(
    private val store: EventStore,
    private val clock: Clock,
    private val queue: QueueRecorder = QueueRecorder.NONE,
) {
    @Autowired
    constructor(store: EventStore, clocks: ObjectProvider<Clock>, queue: ObjectProvider<QueueRecorder>) :
        this(store, clocks.getIfAvailable { Clock.systemUTC() }, queue.getIfAvailable { QueueRecorder.NONE })

    constructor(store: EventStore, clocks: ObjectProvider<Clock>) : this(store, clocks.getIfAvailable { Clock.systemUTC() })

    private val json = JsonMapper()

    /** Applies [event] to the active run of [session]. Without a session there is no run, so nothing is applied. */
    fun record(session: String, key: String, event: IncomingEvent): Reply = store.transaction {
        if (!store.lockSession(session)) return@transaction failure(401, "session_required")
        // Read under the lock: the request may have waited for it, and the revision it writes must not be dated
        // before the one of the request that held it.
        val now = now()
        val digest = digest(event)
        // The key is looked up before the run is: a retry is answered from the record whichever run is active now.
        val earlier = store.action(session, key)
        when {
            earlier == null -> {
                val active = store.activeRun(session) ?: return@transaction failure(401, "session_required")
                val run = store.lock(active.runId, now)
                // The mode is read under the lock: a file that was being imported into the run has committed by now.
                if (queue.mode(active.runId) == RunMode.REPLAY) return@transaction failure(409, REPLAY_READ_ONLY)
                receive(Request(session, key, active), run, digest, event, now, queue.session(run) { store.events(run.runId, run.receipts) })
            }
            earlier.digest == digest -> Reply(earlier.status, earlier.body)
            else -> failure(409, "idempotency_conflict")
        }
    }

    /** The history of the active run of [session], or null when the session has none. A read never writes. */
    @OptIn(RequiresOwnedRun::class)
    fun history(session: String): Map<String, Any?>? = store.transaction {
        store.activeRun(session)?.let { historyOfRun(it.runId) }
    }

    /**
     * The coherent view of the run: its last revision with every event received up to it and what the queue decided.
     * The caller must know that the run is the session's own.
     */
    @RequiresOwnedRun
    fun historyOfRun(runId: String): Map<String, Any?> = store.transaction {
        store.stable(runId, now()) { state ->
            QueueView.history(state, store.events(runId, state.receipts), queue.records(runId))
        }
    }

    /** The closed prefix of the events received up to [cutoff]. See [HistoryView.cut]. */
    fun cut(runId: String, cutoff: Instant): List<StoredEvent> = store.transaction {
        val state = store.run(runId, now())
        HistoryView.cut(store.events(runId, state.receipts), cutoff)
    }

    /**
     * Applies the events of an imported file in order, as one transaction, to an empty run that becomes a replay.
     * Returns null when the whole file was applied, or the code of the refusal that left the run untouched. The
     * [source] is `import` for a file that a session sends and `case` for the day of the case `jornada`.
     */
    fun replay(runId: String, sha256: String, lines: Int, events: List<IncomingEvent>, source: String = "import"): String? = try {
        store.transaction {
            val now = clock.instant().truncatedTo(ChronoUnit.MICROS)
            val first = store.lock(runId, now)
            if (first.receipts > 0 || queue.profile(runId) != null) return@transaction "run_not_empty"
            queue.open(runId, RunProfile(RunMode.REPLAY, source, sha256, lines))
            val session = queue.session(first) { emptyList() }
            var cut = false
            events.forEachIndexed { index, event ->
                // The noon cut closes at the first row dated after it, whatever became of that row.
                if (!cut && event.at > NOON) {
                    snapshot(runId, "noon", NOON)
                    cut = true
                }
                val reply = receive(null, store.lock(runId, now), digest(event), event, now, session)
                if (reply.status != 200) throw Refused(json.readTree(reply.body).get("code").asString())
            }
            if (!cut) snapshot(runId, "noon", NOON)
            snapshot(runId, "final", store.run(runId, now).clock)
            null
        }
    } catch (refusal: Refused) {
        refusal.code
    }

    private class Refused(val code: String) : RuntimeException(code)

    /**
     * Applies the [events] of a scenario, in order, to the live run [runId] that was just opened, and moves its clock
     * to [until]. The events are the scenario's own, so none of them may be refused unless the scenario says which
     * outcomes it expects ([allowed]): a case about a repeated or refused event expects them. Nothing is recorded under
     * a key, because no request asked for them one by one.
     */
    fun seed(runId: String, events: List<IncomingEvent>, until: Instant, allowed: Set<Outcome> = setOf(Outcome.ACCEPTED)) {
        store.transaction {
            val now = now()
            val tracker = queue.session(store.lock(runId, now)) { emptyList() }
            events.forEach { event ->
                val reply = receive(null, store.lock(runId, now), digest(event), event, now, tracker)
                check(reply.status == 200 && json.readTree(reply.body).get("outcome").asString() in allowed.map { it.wire }) {
                    "The scenario event ${event.eventId} did not have the outcome the scenario expects"
                }
            }
            val run = store.lock(runId, now)
            if (until > run.clock) {
                tracker.before(until, run.receipts, Place.CLOCK)
                tracker.after()
                store.save(RunState(runId, run.revision + 1, until, now, run.receipts, tracker.last))
            }
        }
    }

    /** Stores the cut of the replay at [at]: the rows received so far and the queue read at that instant. */
    private fun snapshot(runId: String, name: String, at: Instant) {
        val state = store.run(runId, at)
        val document = QueueView.snapshot(store.events(runId, state.receipts), queue.records(runId), at)
        queue.snapshot(runId, name, json.writeValueAsString(document))
    }

    /** The request an event comes in: the session, the key it came under and the run it applies to. */
    private class Request(val session: String, val key: String, val run: RunRef)

    /** Applies [event] to [run]. The reply is stored under the key of [request]; an imported row has no request. */
    private fun receive(
        request: Request?,
        run: RunState,
        digest: String,
        event: IncomingEvent,
        now: Instant,
        queueSession: QueueSession,
    ): Reply {
        val runId = run.runId
        val original = store.original(runId, event.eventId)
        val verdict = when {
            original == null -> VisitFlow.decide(store.lastAccepted(runId, event.patientId), event)
            original.matches(event) -> Repeat
            else -> Refuse(VisitFlow.EVENT_ID_CONFLICT)
        }
        val admitted = verdict as? Admit
        // A valid event can only move the clock within limits. Outside them the request changes nothing of the run,
        // but its refusal is stored under the key, so retrying it answers the same and the key stays bound to it.
        if (admitted != null) {
            limit(run, event.at)?.let { code ->
                val refusal = failure(422, code)
                request?.let { store.record(it.session, it.key, it.run, run.revision, StoredReply(digest, refusal.status, refusal.body)) }
                return refusal
            }
        }
        val receipt = run.receipts + 1
        // The thresholds the event crosses are recorded before it, so a rise takes its sequence ahead of the event.
        if (admitted != null) queueSession.before(event.at, receipt)
        val sequence = if (admitted != null) queueSession.next() else null
        val holder = if (admitted != null && event.kind == EventKind.CARE_START) {
            store.occupant(runId, requireNotNull(event.box)) == null
        } else {
            null
        }
        val outcome = when (verdict) {
            is Admit -> Outcome.ACCEPTED
            is Refuse -> Outcome.REJECTED
            Repeat -> Outcome.DUPLICATE
        }
        val reason = (verdict as? Refuse)?.reason
        val stored = StoredEvent(
            receipt, event.eventId, original == null, event.patientId, event.kind, event.at, event.category,
            event.box, outcome, reason, admitted?.visitId, sequence, admitted?.fromState, admitted?.toState, holder,
        )
        store.add(runId, stored)
        if (admitted != null && event.kind.closesVisit) store.release(runId, admitted.visitId, receipt)
        if (admitted != null) {
            queueSession.applied(stored)
            queueSession.after()
        }
        val clockAfter = if (admitted != null) maxOf(run.clock, event.at) else run.clock
        store.save(RunState(runId, run.revision + 1, clockAfter, now, receipt, queueSession.last))
        val reply = Reply(200, json.writeValueAsString(linkedMapOf("outcome" to outcome.wire, "reason" to reason)))
        request?.let { store.record(it.session, it.key, it.run, run.revision + 1, StoredReply(digest, reply.status, reply.body)) }
        return reply
    }

    private fun now(): Instant = clock.instant().truncatedTo(ChronoUnit.MICROS)

    private fun limit(run: RunState, at: Instant): String? = when {
        at > RunClock.ORIGIN + RunClock.HORIZON -> "clock_horizon_exceeded"
        at > run.clock && Duration.between(run.clock, at) > RunClock.MAX_ADVANCE -> "clock_advance_exceeded"
        else -> null
    }

    private companion object {
        const val REPLAY_READ_ONLY = "replay_read_only"

        /** The cut of the day the replay reports: noon in Santiago, inclusive. */
        val NOON: Instant = RunClock.ORIGIN.plus(Duration.ofHours(12))
    }

    private fun failure(status: Int, code: String) = Reply(status, json.writeValueAsString(mapOf("code" to code)))

    private fun digest(event: IncomingEvent): String {
        val canonical = json.writeValueAsString(
            linkedMapOf(
                "event_id" to event.eventId, "paciente_id" to event.patientId, "tipo" to event.kind.wire,
                "fecha_hora" to event.at.toString(), "categoria" to event.category, "box" to event.box,
            ),
        )
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest("POST /api/v1/events $canonical".toByteArray()))
    }
}
