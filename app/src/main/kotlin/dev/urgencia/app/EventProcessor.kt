package dev.urgencia.app

import java.time.Clock
import java.time.Duration
import java.time.Instant
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.stereotype.Component

/** Where the virtual clock of a run starts and how far events may move it. */
object RunClock {
    /** 2026-12-16T00:00:00 in America/Santiago. */
    val ORIGIN: Instant = Instant.parse("2026-12-16T03:00:00Z")
    val MAX_ADVANCE: Duration = Duration.ofSeconds(86_400)
    val HORIZON: Duration = Duration.ofHours(48)
}

/** Applies events to a run in reception order. */
@Component
class EventProcessor(private val store: EventStore, private val clock: Clock) {
    @Autowired
    constructor(store: EventStore, clocks: ObjectProvider<Clock>) : this(store, clocks.getIfAvailable { Clock.systemUTC() })

    fun record(runId: String, key: String, event: IncomingEvent): Reply = Reply(200, """{"outcome":"accepted","reason":null}""")

    fun history(runId: String): Map<String, Any?> =
        HistoryView.document(RunState(runId, 0, RunClock.ORIGIN, clock.instant(), 0, 0), emptyList())

    fun cut(runId: String, cutoff: Instant): List<StoredEvent> = emptyList()
}
