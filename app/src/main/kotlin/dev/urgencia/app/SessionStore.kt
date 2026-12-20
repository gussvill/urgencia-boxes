package dev.urgencia.app

import java.time.Duration
import java.time.Instant

/** Operations used in a fixed window. The first one starts with its owner, the next ones with their first operation. */
data class Budget(val startedAt: Instant, val used: Int) {
    /** The budget after one more operation, or null when the window has none left. */
    fun spend(now: Instant, limit: Int): Budget? = when {
        now >= startedAt + WINDOW -> Budget(now, 1)
        used < limit -> copy(used = used + 1)
        else -> null
    }

    /** Seconds until the window ends, rounded up so that a retry at that moment is accepted. */
    fun secondsLeft(now: Instant): Long = Duration.between(now, startedAt + WINDOW).plusNanos(999_999_999).seconds

    companion object {
        val WINDOW: Duration = Duration.ofMinutes(1)
    }
}

data class StoredSession(val digest: String, val openedAt: Instant, val lastSeenAt: Instant, val writes: Budget)

/** A run belongs to one session. The highest [ordinal] is the active run of that session. */
data class Run(val runId: String, val ordinal: Int, val revision: Int)

/** The first result of an action, returned again when the same request is retried. */
data class RecordedAction(val requestDigest: String, val run: Run)

/** All calls run inside [transaction]. A locked row stays locked, and a failure undoes every change. */
interface SessionStore {
    fun <T> transaction(work: () -> T): T

    /** The key of the server, which signs opening tokens and CSRF tokens. It never changes. */
    fun signingKey(): ByteArray

    fun lockOpenings(): Budget

    fun saveOpenings(openings: Budget)

    /** Returns false when the token was already used. */
    fun consume(opening: Opening): Boolean

    /** Reads a session without waiting for its lock, so the answer can be out of date. */
    fun findSession(digest: String): StoredSession?

    fun lockSession(digest: String): StoredSession?

    fun addSession(session: StoredSession)

    fun saveSession(session: StoredSession)

    fun removeSession(digest: String)

    /**
     * Moves the runs and their idempotency records to the replacement session under the opening lock. Until [repeatUntil]
     * the previous session, and every one that led to it, still names the session that has its work.
     */
    fun transfer(previous: String, replacement: String, repeatUntil: Instant)

    /** Locks the session that took the work of [previous], while the previous one may still ask for it. */
    fun lockReplacement(previous: String, now: Instant): StoredSession?

    /** Expired sessions with work remain inaccessible but recoverable until their retention window ends. */
    fun removeExpired(lastSeen: Instant, opened: Instant, now: Instant, retainSince: Instant = now)

    fun activeRun(digest: String): Run

    fun ownedRun(digest: String, runId: String): Run?

    fun addRun(digest: String, run: Run)

    fun recordedAction(digest: String, key: String): RecordedAction?

    fun recordAction(digest: String, key: String, action: RecordedAction)
}
