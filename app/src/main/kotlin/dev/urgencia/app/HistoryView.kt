package dev.urgencia.app

import java.time.Instant

/** The history document of a run, built only from the events it received. */
object HistoryView {
    fun wire(instant: Instant): String = instant.toString()

    fun document(state: RunState, events: List<StoredEvent>): Map<String, Any?> = linkedMapOf(
        "runId" to state.runId,
        "revision" to 0,
        "serverTime" to state.confirmedAt.toString(),
        "simulatedAt" to wire(state.clock),
        "items" to items(events),
        "transitions" to transitions(state.runId, events),
        "metrics" to linkedMapOf("attempts" to 0, "retries" to 0, "overdueVisits" to 0, "excessSeconds" to 0),
    )

    fun transitions(runId: String, events: List<StoredEvent>): List<Map<String, Any?>> = emptyList()

    fun items(events: List<StoredEvent>): List<Map<String, Any?>> = emptyList()

    fun cut(events: List<StoredEvent>, cutoff: Instant): List<StoredEvent> = emptyList()
}
