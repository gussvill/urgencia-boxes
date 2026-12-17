package dev.urgencia.app

import java.time.Instant

/** The run that an action applies to: the active run of a session is the one with the highest ordinal. */
data class RunRef(val runId: String, val ordinal: Int)

/**
 * Storage of the events of a run. Every call except [transaction] runs inside one, and [lock] keeps the run
 * until it ends, which serializes the writers of a run.
 */
interface EventStore {
    fun <T> transaction(work: () -> T): T

    /** Keeps the session until the transaction ends. False when the session no longer exists. */
    fun lockSession(session: String): Boolean

    /** The active run of the session, or null when the session has none. */
    fun activeRun(session: String): RunRef?

    /**
     * The state of the run. A run that never had events is at its origin with revision 0, confirmed at the instant it
     * was created, so that reading it again answers the same, and reading it stores nothing: a read never writes.
     * [now] dates a run the store has no record of having created, which a store that keeps the creation does not use.
     */
    fun run(runId: String, now: Instant): RunState

    /**
     * The state of the run for a writer, which creates it at its origin if it is not there yet. The new state is
     * confirmed at the creation of the run, as [run] answers it, so creating it changes nothing a reader sees.
     */
    fun lock(runId: String, now: Instant): RunState

    fun save(state: RunState)

    /**
     * What the session recorded first under [key], in whichever of its runs. The key is shared by every action of the
     * session, so one that started a scenario has no reply here: it is answered with status 0, which no request
     * matches.
     */
    fun action(session: String, key: String): StoredReply?

    /** Records [reply] under the key of the session, with the run it was applied to and that run's revision after it. */
    fun record(session: String, key: String, run: RunRef, revision: Int, reply: StoredReply)

    /** The first event received under this identifier, whatever became of it. */
    fun original(runId: String, eventId: String): StoredEvent?

    fun lastAccepted(runId: String, patientId: String): StoredEvent?

    /** A visit that has the box in use, holder or not, if any. */
    fun occupant(runId: String, box: String): String?

    fun add(runId: String, event: StoredEvent)

    /** Frees the box this visit had in use, and only that one, when the visit closes with [receipt]. */
    fun release(runId: String, visitId: String, receipt: Long)

    /** The events received up to [upTo] inclusive, in reception order. */
    fun events(runId: String, upTo: Long): List<StoredEvent>
}
