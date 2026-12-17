package dev.urgencia.app

import java.time.Clock
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.stereotype.Component

/** The import of a JSONL file into a new replay run, and the evidence that run keeps. */
@Component
class ReplayService(
    private val processor: EventProcessor,
    private val store: EventStore,
    private val queue: QueueRecorder,
    private val clock: Clock,
) {
    @Autowired
    constructor(
        processor: EventProcessor,
        store: EventStore,
        queue: ObjectProvider<QueueRecorder>,
        clocks: ObjectProvider<Clock>,
    ) : this(processor, store, queue.getIfAvailable { QueueRecorder.NONE }, clocks.getIfAvailable { Clock.systemUTC() })

    /** Checks the file, then reads it into the empty run [runId] as a replay. */
    fun import(runId: String, bytes: ByteArray): Reply = Reply(501, """{"code":"not_implemented"}""")

    /** The evidence of an imported run: its totals, its two cuts and the projections of its last revision. */
    fun evidence(runId: String): Reply = Reply(404, """{"code":"evidence_not_found"}""")
}
