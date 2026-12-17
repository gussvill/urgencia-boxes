package dev.urgencia.app

import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID
import org.springframework.stereotype.Service

/** A rejection that is safe to show: the code never carries input, identifiers or infrastructure details. */
class ApiFailure(val status: Int, val code: String, val retryAfter: Long? = null) :
    RuntimeException(code, null, false, false)

/** What a browser needs to continue. Without a session there is only a token to open one. */
class Access(val csrfToken: String, val run: Run?)

class OpenedSession(val cookie: String, val access: Access)

/** Anonymous sessions on the real clock. The simulated clock of a run never extends or expires them. */
@Service
class Sessions(private val store: SessionStore, private val clock: Clock, private val limits: SessionLimits) {
    // Read once and kept. Concurrent first requests may repeat the query, but none of them waits for another.
    private val openingKey by lazy(LazyThreadSafetyMode.PUBLICATION) { store.transaction { store.openingKey() } }

    fun bootstrap(cookie: String?): Access {
        val now = clock.instant()
        return resume(cookie, now) ?: Access(SessionTokens.issueOpening(openingKey, now + OPENING_LIFETIME), null)
    }

    private fun resume(cookie: String?, now: Instant): Access? {
        val digest = SessionTokens.sessionDigest(cookie) ?: return null
        return store.transaction {
            active(digest, now)?.let { session ->
                store.saveSession(session.copy(lastSeenAt = now))
                Access(SessionTokens.csrf(cookie.orEmpty()), store.activeRun(digest))
            }
        }
    }

    /** Opening always creates another session. The one in the cookie, if still active, ends here with its runs. */
    fun open(cookie: String?, csrf: String?): OpenedSession {
        val now = clock.instant()
        // Both proofs are checked before the storage: an invalid attempt uses no connection and waits for no lock.
        val opening = SessionTokens.readOpening(openingKey, csrf, now)
        val replaced = SessionTokens.sessionDigest(cookie)
        val ownsReplaced = replaced != null && ownsSession(cookie, csrf)
        if (opening == null && !ownsReplaced) throw invalidToken()
        return store.transaction {
            // First the gate and then the session: every opening takes the locks in this order.
            val openings = store.lockOpenings()
            val previous = replaced?.let { active(it, now) }
            if (previous != null) {
                if (!ownsReplaced) throw invalidToken()
                store.removeSession(previous.digest)
            } else if (opening == null || !store.consume(opening)) {
                throw invalidToken()
            }
            val spent = openings.spend(now, limits.openingsPerMinute)
            store.saveOpenings(spent ?: throw exhausted("session_quota", openings, now))
            store.removeExpired(now - IDLE_LIFETIME, now - SESSION_LIFETIME, now)

            val identifier = SessionTokens.newSession()
            val digest = SessionTokens.digest(identifier)
            store.addSession(StoredSession(digest, now, now, Budget(now, 0)))
            OpenedSession(identifier, Access(SessionTokens.csrf(identifier), addRun(digest, 1)))
        }
    }

    /** Every accepted request counts as activity. Writes also need the token of this session and some budget. */
    fun authenticate(cookie: String?, csrf: String?, write: Boolean): StoredSession {
        val digest = SessionTokens.sessionDigest(cookie) ?: throw sessionRequired()
        return store.transaction {
            val now = clock.instant()
            val session = active(digest, now) ?: throw sessionRequired()
            if (write && !ownsSession(cookie, csrf)) throw invalidToken()
            val writes = if (write) session.writes.spend(now, limits.writesPerMinute) else session.writes
            session.copy(lastSeenAt = now, writes = writes ?: throw exhausted("write_quota", session.writes, now))
                .also(store::saveSession)
        }
    }

    fun ownedRun(session: StoredSession, runId: String): Run =
        store.transaction { store.ownedRun(session.digest, runId) } ?: throw ApiFailure(404, "run_not_found")

    fun startScenario(session: StoredSession, key: String?, scenario: String): Run {
        if (key == null || key.length !in 1..256) throw ApiFailure(400, "idempotency_key_required")
        val request = SessionTokens.digest("POST /api/v1/scenarios $scenario")
        return store.transaction {
            store.lockSession(session.digest) ?: throw sessionRequired()
            val recorded = store.recordedAction(session.digest, key)
            when {
                recorded == null -> startRun(session.digest, scenario).also {
                    store.recordAction(session.digest, key, RecordedAction(request, it))
                }
                recorded.requestDigest == request -> recorded.run
                else -> throw ApiFailure(409, "idempotency_conflict")
            }
        }
    }

    private fun startRun(digest: String, scenario: String): Run {
        if (scenario != "empty") throw ApiFailure(422, "scenario_unavailable")
        val ordinal = store.activeRun(digest).ordinal + 1
        if (ordinal > limits.runsPerSession) throw ApiFailure(429, "run_quota")
        return addRun(digest, ordinal)
    }

    private fun addRun(digest: String, ordinal: Int): Run =
        Run("run-${UUID.randomUUID()}", ordinal, 0).also { store.addRun(digest, it) }

    private fun active(digest: String, now: Instant): StoredSession? = store.lockSession(digest)
        ?.takeIf { now < it.lastSeenAt + IDLE_LIFETIME && now < it.openedAt + SESSION_LIFETIME }

    private fun ownsSession(cookie: String?, csrf: String?): Boolean =
        SessionTokens.matches(SessionTokens.csrf(cookie.orEmpty()), csrf)

    private fun sessionRequired() = ApiFailure(401, "session_required")

    private fun invalidToken() = ApiFailure(403, "csrf_rejected")

    private fun exhausted(code: String, budget: Budget, now: Instant) = ApiFailure(429, code, budget.secondsLeft(now))

    private companion object {
        val OPENING_LIFETIME: Duration = Duration.ofMinutes(5)
        val IDLE_LIFETIME: Duration = Duration.ofMinutes(60)
        val SESSION_LIFETIME: Duration = Duration.ofHours(4)
    }
}
