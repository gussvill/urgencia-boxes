package dev.urgencia.app

/**
 * The visit rules, applied to events in reception order. The last accepted event of a patient tells the state of
 * the visit: while it is open the next event must continue it, otherwise only an arrival may start another one.
 * Event times are never used to sort. They only have to keep each patient's own history from going backwards.
 */
object VisitFlow {
    const val INVALID_TRANSITION = "invalid_transition"
    const val TIME_REGRESSION = "time_regression"
    const val EVENT_ID_CONFLICT = "event_id_conflict"

    private val open = setOf("waiting_triage", "waiting", "in_care")

    fun decide(last: StoredEvent?, event: IncomingEvent): Verdict {
        val current = last?.takeIf { it.toState in open }
        val from = current?.toState ?: "none"
        if (from != event.kind.from) return Refuse(INVALID_TRANSITION)
        if (last != null && event.at < last.at) return Refuse(TIME_REGRESSION)
        // The arrival event names the visit, so a new episode of the same patient is another visit.
        return Admit(current?.visitId ?: event.eventId, from, event.kind.to)
    }
}
