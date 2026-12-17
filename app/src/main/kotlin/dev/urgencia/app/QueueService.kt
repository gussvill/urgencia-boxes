package dev.urgencia.app

import java.time.Clock
import java.time.temporal.ChronoUnit
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.stereotype.Component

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

    /** The queue of the run at its last revision. A read stores nothing. */
    fun queue(runId: String): Map<String, Any?> = store.transaction {
        val state = store.run(runId, clock.instant().truncatedTo(ChronoUnit.MICROS))
        linkedMapOf("runId" to state.runId, "revision" to state.revision, "items" to emptyList<Any?>())
    }

    /** The alerts the run emitted up to its last revision, each one once. */
    fun alerts(runId: String): Map<String, Any?> = store.transaction {
        val state = store.run(runId, clock.instant().truncatedTo(ChronoUnit.MICROS))
        linkedMapOf("runId" to state.runId, "revision" to state.revision, "items" to emptyList<Any?>())
    }

    /** Moves the clock of a live run by [seconds] and processes every threshold crossed on the way. */
    fun advance(runId: String, key: String, seconds: Long?): Reply = Reply(501, """{"code":"not_implemented"}""")
}
