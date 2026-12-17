package dev.urgencia.app

import java.time.Instant
import org.springframework.dao.TransientDataAccessResourceException

/**
 * Reads what a run holds at one revision. [read] gets the last state of the run and fetches what belongs to it, such
 * as the events up to its receipt and the records the queue made. Each fetch is its own statement, so a write may
 * commit between two of them. A write moves the revision in the same transaction as the rows it adds, so the read
 * counts only when the revision is still the same afterwards, and otherwise starts again on the newer one.
 */
internal fun <T> EventStore.stable(runId: String, now: Instant, read: (RunState) -> T): T {
    repeat(ATTEMPTS) {
        val state = run(runId, now)
        val value = read(state)
        if (run(runId, now).revision == state.revision) return value
    }
    // Writes kept landing between the reads: the caller may ask again, as with any storage that is not answering.
    throw TransientDataAccessResourceException("the run kept changing while it was read")
}

private const val ATTEMPTS = 5
