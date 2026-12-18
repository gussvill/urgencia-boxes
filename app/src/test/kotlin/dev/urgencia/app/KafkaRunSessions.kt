package dev.urgencia.app

import java.time.Clock
import java.time.Instant

/**
 * The runs of a test and the sessions that own them. A session is opened and seen the moment it is first named, unless
 * a test sets its instants with [age].
 */
class KafkaRunSessions(private val clock: Clock) : RunSessions {
    private val owners = HashMap<String, String>()
    private val sessions = HashMap<String, StoredSession>()

    fun enroll(run: String, digest: String) {
        val now = clock.instant()
        sessions.getOrPut(digest) { StoredSession(digest, now, now, Budget(now, 0)) }
        owners[run] = digest
    }

    /** Sets the instants at which the session was opened and last seen. */
    fun age(digest: String, opened: Instant, seen: Instant) {
        sessions[digest] = StoredSession(digest, opened, seen, Budget(opened, 0))
    }

    fun digestOf(run: String): String = requireNotNull(owners[run])

    fun stored(digest: String): StoredSession = requireNotNull(sessions[digest])

    override fun lockOwnerOf(runId: String): StoredSession? = owners[runId]?.let { sessions[it] }
}
