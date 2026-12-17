package dev.urgencia.app

import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/** The history document of a run, built only from the events it received. */
object HistoryView {
    private val santiago: ZoneId = ZoneId.of("America/Santiago")

    /** An instant as the API writes it: in Santiago time, or in UTC where that offset has seconds. */
    fun wire(instant: Instant): String = DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(written(instant))

    /** Whether [wire] writes [instant] with a year from 0001 to 9999, as the contract expects of a date. */
    fun writable(instant: Instant): Boolean = written(instant).year in 1..9999

    private fun written(instant: Instant): OffsetDateTime {
        val offset = santiago.rules.getOffset(instant)
        return instant.atOffset(if (offset.totalSeconds % 60 == 0) offset else ZoneOffset.UTC)
    }

    fun document(state: RunState, events: List<StoredEvent>): Map<String, Any?> = linkedMapOf(
        "runId" to state.runId,
        "revision" to state.revision,
        "serverTime" to state.confirmedAt.toString(),
        "simulatedAt" to wire(state.clock),
        "items" to items(events),
        "transitions" to transitions(state.runId, events),
        // Waits, escalations and reservations belong to later work: this run has none.
        "metrics" to linkedMapOf("attempts" to 0, "retries" to 0, "overdueVisits" to 0, "excessSeconds" to 0),
    )

    /** One transition per accepted event, in sequence. A repeat, a rejection or a read adds none. */
    fun transitions(runId: String, events: List<StoredEvent>): List<Map<String, Any?>> =
        events.filter { it.outcome == Outcome.ACCEPTED }.map {
            linkedMapOf(
                "runId" to runId,
                "visitId" to it.visitId,
                "sequence" to it.sequence,
                "at" to wire(it.at),
                "subject" to "visit",
                "fromState" to it.fromState,
                "toState" to it.toState,
                "reason" to it.kind.wire,
                "correlationId" to it.eventId,
            )
        }

    /** Rejections and repeats, and the care starts that found their box in use by another visit. */
    fun items(events: List<StoredEvent>): List<Map<String, Any?>> = events.mapNotNull {
        when {
            it.outcome == Outcome.REJECTED ->
                linkedMapOf("at" to wire(it.at), "kind" to "rejected", "patientId" to it.patientId, "eventId" to it.eventId, "reason" to it.reason)
            it.outcome == Outcome.DUPLICATE ->
                linkedMapOf("at" to wire(it.at), "kind" to "duplicate", "patientId" to it.patientId, "eventId" to it.eventId)
            it.holder == false ->
                linkedMapOf("at" to wire(it.at), "kind" to "box_overlap", "patientId" to it.patientId, "visitId" to it.visitId, "eventId" to it.eventId, "box" to it.box)
            else -> null
        }
    }

    /**
     * The events received before the first one dated after [cutoff]. Every received row counts for this, whatever
     * became of it: a rejected or repeated event carries a valid date like any other and closes the prefix too. The
     * prefix closes there: a later event with an earlier date does not reopen it, and the order of the dates never
     * changes which events came first.
     */
    fun cut(events: List<StoredEvent>, cutoff: Instant): List<StoredEvent> = events.takeWhile { it.at <= cutoff }
}
