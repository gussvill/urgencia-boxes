package dev.urgencia.app

import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID
import org.springframework.stereotype.Service

/** A rejection that is safe to show: the code never carries input, identifiers or infrastructure details. */
class ApiFailure(val status: Int, val code: String, val retryAfter: Duration? = null) :
    RuntimeException(code, null, false, false)

/** What a browser needs to continue. Without a session there is only a token to open one. */
class Access(val csrfToken: String, val run: Run?)

class OpenedSession(val cookie: String, val access: Access)

/** Anonymous sessions on the real clock. The simulated clock of a run never extends or expires them. */
@Service
class Sessions(private val store: SessionStore, private val clock: Clock, private val limits: SessionLimits) {
    fun bootstrap(cookie: String?): Access = store.transaction {
        val now = clock.instant()
        val session = active(cookie, now)
        if (session == null) {
            Access(SessionTokens.issueOpening(store.openingKey(), now + OPENING_LIFETIME), null)
        } else {
            store.saveSession(session.copy(lastSeenAt = now))
            Access(SessionTokens.csrf(cookie.orEmpty()), store.activeRun(session.digest))
        }
    }

    /** Opening always creates another session. The one in the cookie, if still active, ends here with its runs. */
    fun open(cookie: String?, csrf: String?): OpenedSession = store.transaction {
        val now = clock.instant()
        // Openings are serialized, which makes the shared budget and the single use of a token exact.
        val openings = store.lockOpenings()
        val previous = active(cookie, now)
        val opening = SessionTokens.readOpening(store.openingKey(), csrf, now).takeIf { previous == null }
        val permitted = opening != null ||
            previous != null && SessionTokens.matches(SessionTokens.csrf(cookie.orEmpty()), csrf)
        if (!permitted) throw invalidToken()
        store.saveOpenings(openings.spend(now, limits.openingsPerMinute) ?: throw exhausted("session_quota"))
        if (opening != null && !store.consume(opening)) throw invalidToken()
        if (previous != null) store.removeSession(previous.digest)
        store.removeExpired(now - IDLE_LIFETIME, now - SESSION_LIFETIME, now)

        val identifier = SessionTokens.newSession()
        val digest = SessionTokens.digest(identifier)
        store.addSession(StoredSession(digest, now, now, Budget(now, 0)))
        OpenedSession(identifier, Access(SessionTokens.csrf(identifier), addRun(digest, 1)))
    }

    /** Every accepted request counts as activity. Writes also need the token of this session and some budget. */
    fun authenticate(cookie: String?, csrf: String?, write: Boolean): StoredSession = store.transaction {
        val now = clock.instant()
        val session = active(cookie, now) ?: throw sessionRequired()
        if (write && !SessionTokens.matches(SessionTokens.csrf(cookie.orEmpty()), csrf)) throw invalidToken()
        val writes = if (write) session.writes.spend(now, limits.writesPerMinute) else session.writes
        session.copy(lastSeenAt = now, writes = writes ?: throw exhausted("write_quota")).also(store::saveSession)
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

    private fun active(cookie: String?, now: Instant): StoredSession? =
        SessionTokens.sessionDigest(cookie)?.let(store::lockSession)
            ?.takeIf { now < it.lastSeenAt + IDLE_LIFETIME && now < it.openedAt + SESSION_LIFETIME }

    private fun sessionRequired() = ApiFailure(401, "session_required")

    private fun invalidToken() = ApiFailure(403, "csrf_rejected")

    private fun exhausted(code: String) = ApiFailure(429, code, Budget.WINDOW)

    private companion object {
        val OPENING_LIFETIME: Duration = Duration.ofMinutes(5)
        val IDLE_LIFETIME: Duration = Duration.ofMinutes(60)
        val SESSION_LIFETIME: Duration = Duration.ofHours(4)
    }
}
