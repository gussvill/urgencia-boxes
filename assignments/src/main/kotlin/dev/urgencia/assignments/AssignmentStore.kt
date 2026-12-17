package dev.urgencia.assignments

import java.time.Instant

/**
 * Storage of the operations, their attempts, their results and the protection of each run. Every call runs inside
 * [transaction], and every one that decides or writes calls [lock] first. The lock of the run is what makes a
 * decision exclusive between workers, requests and replicas.
 */
interface AssignmentStore {
    fun <T> transaction(work: () -> T): T

    /** Keeps the run until the transaction ends, and returns its protection as it is then. */
    fun lock(runId: String): Circuit

    fun save(circuit: Circuit)

    fun find(key: Key): Operation?

    fun operations(runId: String): List<Operation>

    fun add(operation: Operation)

    fun save(operation: Operation)

    /** Keeps that the attempt was consumed. The same ordinal cannot be consumed twice. */
    fun consume(key: Key, ordinal: Int, at: Instant)

    fun end(key: Key, ordinal: Int, ending: Ending, at: Instant)

    /** The attempts of an operation in order, with no ending for the one that has no outcome. */
    fun attempts(key: Key): List<Ending?>

    fun add(notice: Notice)

    /** The oldest result of the operation that was not delivered. */
    fun nextNotice(key: Key): Notice?

    fun delivered(key: Key, version: Int, at: Instant)

    /** Operations with work to do at [now] that no worker has taken, the ones waiting longer first. */
    fun due(now: Instant, limit: Int): List<Key>
}
