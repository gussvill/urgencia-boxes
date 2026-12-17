package dev.urgencia.app

import java.time.Instant

/** The five event types of a visit. Each one moves a visit from one state to the next. */
enum class EventKind(val wire: String, val from: String, val to: String) {
    ARRIVAL("llegada", "none", "waiting_triage"),
    TRIAGE("triage", "waiting_triage", "waiting"),
    CARE_START("inicio_atencion", "waiting", "in_care"),
    DISCHARGE("alta", "in_care", "discharged"),
    HOSPITALIZATION("hospitalizacion", "in_care", "hospitalized"),
    ;

    val closesVisit: Boolean get() = to == "discharged" || to == "hospitalized"

    companion object {
        fun of(wire: String?): EventKind? = entries.firstOrNull { it.wire == wire }
    }
}

/** A well formed event. Instants keep microseconds, the precision PostgreSQL stores. */
data class IncomingEvent(
    val eventId: String,
    val patientId: String,
    val kind: EventKind,
    val at: Instant,
    val category: Int?,
    val box: String?,
)

enum class Outcome(val wire: String) {
    ACCEPTED("accepted"),
    REJECTED("rejected"),
    DUPLICATE("duplicate"),
}

/**
 * One received event in reception order. [original] marks the first event received under an identifier, accepted
 * or rejected; repeats and content collisions are kept as further rows. An accepted row is also the visit
 * transition it caused. [holder] tells whether a care start took its box or only observed it already taken.
 */
data class StoredEvent(
    val receipt: Long,
    val eventId: String,
    val original: Boolean,
    val patientId: String,
    val kind: EventKind,
    val at: Instant,
    val category: Int?,
    val box: String?,
    val outcome: Outcome,
    val reason: String?,
    val visitId: String?,
    val sequence: Long?,
    val fromState: String?,
    val toState: String?,
    val holder: Boolean?,
) {
    fun matches(event: IncomingEvent): Boolean =
        kind == event.kind && patientId == event.patientId && at == event.at &&
            category == event.category && box == event.box
}

/** The state of one run. Counters are the last receipt and the last transition sequence handed out. */
data class RunState(
    val runId: String,
    val revision: Int,
    val clock: Instant,
    val confirmedAt: Instant,
    val receipts: Long,
    val sequence: Long,
)

/** The first reply to an action, returned again when the same request is retried. */
data class RecordedAction(val digest: String, val status: Int, val body: String)

/** The answer to one request: the status and the JSON document. */
class Reply(val status: Int, val body: String)

/** What the visit rules decide about an event. */
sealed interface Verdict

data class Admit(val visitId: String, val fromState: String, val toState: String) : Verdict

data class Refuse(val reason: String) : Verdict

data object Repeat : Verdict
