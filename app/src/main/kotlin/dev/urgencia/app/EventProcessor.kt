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
class EventProcessor(private val store: EventStore, private val clock: Clock) {
    @Autowired
    constructor(store: EventStore, clocks: ObjectProvider<Clock>) : this(store, clocks.getIfAvailable { Clock.systemUTC() })

    private val json = JsonMapper()

    fun record(runId: String, key: String, event: IncomingEvent): Reply = store.transaction {
        val now = clock.instant().truncatedTo(ChronoUnit.MICROS)
        val run = store.lock(runId, now)
        val digest = digest(event)
        val earlier = store.action(runId, key)
        when {
            earlier == null -> receive(run, key, digest, event, now)
            earlier.digest == digest -> Reply(earlier.status, earlier.body)
            else -> failure(409, "idempotency_conflict")
        }
    }

    /** The coherent view of the run: its last revision with every event received up to it. */
    fun history(runId: String): Map<String, Any?> = store.transaction {
        val state = store.run(runId, clock.instant().truncatedTo(ChronoUnit.MICROS))
        HistoryView.document(state, store.events(runId, state.receipts))
    }

    /** The closed prefix of the events received up to [cutoff]. See [HistoryView.cut]. */
    fun cut(runId: String, cutoff: Instant): List<StoredEvent> = store.transaction {
        val state = store.run(runId, clock.instant().truncatedTo(ChronoUnit.MICROS))
        HistoryView.cut(store.events(runId, state.receipts), cutoff)
    }

    private fun receive(run: RunState, key: String, digest: String, event: IncomingEvent, now: Instant): Reply {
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
                store.record(runId, key, StoredReply(digest, refusal.status, refusal.body))
                return refusal
            }
        }
        val receipt = run.receipts + 1
        val sequence = if (admitted != null) run.sequence + 1 else null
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
        store.add(
            runId,
            StoredEvent(
                receipt, event.eventId, original == null, event.patientId, event.kind, event.at, event.category,
                event.box, outcome, reason, admitted?.visitId, sequence, admitted?.fromState, admitted?.toState, holder,
            ),
        )
        if (admitted != null && event.kind.closesVisit) store.release(runId, admitted.visitId, receipt)
        val clockAfter = if (admitted != null) maxOf(run.clock, event.at) else run.clock
        store.save(RunState(runId, run.revision + 1, clockAfter, now, receipt, sequence ?: run.sequence))
        val reply = Reply(200, json.writeValueAsString(linkedMapOf("outcome" to outcome.wire, "reason" to reason)))
        store.record(runId, key, StoredReply(digest, reply.status, reply.body))
        return reply
    }

    private fun limit(run: RunState, at: Instant): String? = when {
        at > RunClock.ORIGIN + RunClock.HORIZON -> "clock_horizon_exceeded"
        at > run.clock && Duration.between(run.clock, at) > RunClock.MAX_ADVANCE -> "clock_advance_exceeded"
        else -> null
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
