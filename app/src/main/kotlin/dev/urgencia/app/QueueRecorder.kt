package dev.urgencia.app

import java.time.Instant

/**
 * What the queue does for one write of a run, which is one event, one clock advance or a whole imported file. The
 * writer calls it in this order for each admitted event: [before], [next] for the event, [applied], [after]. It
 * hands out the transition sequence, because a rise takes its place among the events by when it is detected.
 */
interface QueueSession {
    /** The last transition sequence handed out. */
    val last: Long

    fun next(): Long

    /**
     * Moves the batch to [at] and records every threshold crossed on the way, before the event closes any wait.
     * [phase] is [Place.CLOCK] for an advance that carries no event.
     */
    fun before(at: Instant, receipt: Long, phase: Int = Place.BEFORE)

    /** The event was stored. A care start may close a wait that had been alerted. */
    fun applied(event: StoredEvent)

    /** Records what the event itself crossed and checks the saturation once for the whole batch. */
    fun after()
}

/** Records the decisions of the queue next to the events and gives them back for reading. */
class QueueRecorder(private val store: QueueStore?, private val orders: OrderStore? = null) {
    fun mode(runId: String): RunMode = profile(runId)?.mode ?: RunMode.LIVE

    fun profile(runId: String): RunProfile? = store?.profile(runId)

    fun open(runId: String, profile: RunProfile) {
        store?.open(runId, profile)
    }

    fun records(runId: String): QueueRecords {
        val records = store?.records(runId) ?: QueueRecords()
        return if (orders == null) records else records.copy(orders = orders.records(runId))
    }

    fun snapshots(runId: String): Map<String, String> = store?.snapshots(runId).orEmpty()

    fun snapshot(runId: String, name: String, document: String) {
        store?.snapshot(runId, name, document)
    }

    /** A session over the run as it is, with [events] the ones received up to its last receipt. */
    fun session(run: RunState, events: () -> List<StoredEvent>): QueueSession {
        val records = store ?: return Counting(run.sequence)
        val live = records.profile(run.runId)?.mode != RunMode.REPLAY
        val received = events()
        val engine = QueueEngine(run.runId, records, live, run.clock, run.sequence, received, records.records(run.runId))
        return if (orders != null && live) OrderTracker(engine, run, received, orders) else engine
    }

    /** Only the sequence: the queue stays silent. */
    private class Counting(override var last: Long) : QueueSession {
        override fun next(): Long = ++last

        override fun before(at: Instant, receipt: Long, phase: Int) {}

        override fun applied(event: StoredEvent) {}

        override fun after() {}
    }

    companion object {
        /** A recorder with no storage, for a processor that only keeps events. */
        val NONE = QueueRecorder(null)
    }
}
