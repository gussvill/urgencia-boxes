package dev.urgencia.app

import java.time.Instant

/** How a run keeps time: a live shift moves only by events and advances, a replay is a closed reading of a file. */
enum class RunMode(val wire: String) {
    LIVE("live"),
    REPLAY("replay"),
}

enum class AlertKind(val wire: String) {
    OVERDUE("overdue"),
    SATURATION("saturation"),
}

/**
 * Where a record happened among the events of the run: the receipt it was detected under and the step of that
 * batch. The history uses it to put each record next to the event that caused it.
 */
data class Place(val receipt: Long, val phase: Int) : Comparable<Place> {
    override fun compareTo(other: Place): Int = compareValuesBy(this, other, Place::receipt, Place::phase)

    companion object {
        /** Thresholds crossed before the event of the batch is applied. */
        const val BEFORE = 0

        /** The event itself. */
        const val EVENT = 1

        /** Thresholds crossed by the event, such as a triage dated long ago, and the saturation count. */
        const val AFTER = 2

        /** A clock advance that carries no event. */
        const val CLOCK = 3
    }
}

/** An alert that was emitted. An overdue alert belongs to one visit and is emitted once. */
data class AlertRecord(
    val kind: AlertKind,
    val at: Instant,
    val visitId: String?,
    val patientId: String?,
    val place: Place,
)

/** The single rise of a visit to the next category. [waitSeconds] is the wait at the moment of detection. */
data class EscalationRecord(
    val visitId: String,
    val patientId: String,
    val from: Int,
    val to: Int,
    val at: Instant,
    val waitSeconds: Long,
    val sequence: Long,
    val place: Place,
)

/** The note that a care start dated before a recorded limit corrected the wait, kept apart from the detection. */
data class CorrectionRecord(
    val visitId: String,
    val patientId: String,
    val eventId: String,
    val notedAt: Instant,
    val place: Place,
)

data class QueueRecords(
    val alerts: List<AlertRecord> = emptyList(),
    val escalations: List<EscalationRecord> = emptyList(),
    val corrections: List<CorrectionRecord> = emptyList(),
    val orders: OrderRecords = OrderRecords(),
)

/**
 * What a run is: its mode and, for an imported file, where it came from, the digest of its bytes and how many lines
 * it had. A run without a profile is live.
 */
data class RunProfile(val mode: RunMode, val source: String?, val inputSha256: String?, val lines: Int?)

/**
 * Storage of what the queue decided. Calls run inside the transaction of the [EventStore] they accompany, so a
 * request stores its events, its records and its reply together or none of them.
 */
interface QueueStore {
    fun profile(runId: String): RunProfile?

    fun open(runId: String, profile: RunProfile)

    fun records(runId: String): QueueRecords

    fun add(runId: String, alert: AlertRecord)

    fun add(runId: String, escalation: EscalationRecord)

    fun add(runId: String, correction: CorrectionRecord)

    /** The stored cut documents of a replay, by name. */
    fun snapshots(runId: String): Map<String, String>

    fun snapshot(runId: String, name: String, document: String)
}
