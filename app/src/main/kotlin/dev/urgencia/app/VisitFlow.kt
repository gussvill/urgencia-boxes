package dev.urgencia.app

/** The visit rules, applied to events in reception order. */
object VisitFlow {
    const val INVALID_TRANSITION = "invalid_transition"
    const val TIME_REGRESSION = "time_regression"
    const val EVENT_ID_CONFLICT = "event_id_conflict"

    fun decide(last: StoredEvent?, event: IncomingEvent): Verdict = Admit(event.eventId, event.kind.from, event.kind.to)
}
