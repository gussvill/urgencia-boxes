package dev.urgencia.app

import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.stereotype.Service

/** A rejection that is safe to show: the code never carries input, identifiers or infrastructure details. */
class ApiFailure(val status: Int, val code: String, val retryAfter: Long? = null) :
    RuntimeException(code, null, false, false)

/** What a browser needs to continue. Without a session there is only a token to open one. */
class Access(val csrfToken: String, val run: Run?)

class OpenedSession(val cookie: String, val access: Access, val recovery: String)

/**
 * Anonymous sessions on the real clock. The simulated clock of a run never extends or expires them. A scenario other
 * than the empty one is loaded into its new run by the loader of [scenarios] that offers it, in the transaction that
 * opens the run.
 */
@Service
class Sessions(
    private val store: SessionStore,
    private val clock: Clock,
    private val limits: SessionLimits,
    private val scenarios: ScenarioLoader = ScenarioLoader.NONE,
) {
    @Autowired
    constructor(store: SessionStore, clock: Clock, limits: SessionLimits, scenarios: ObjectProvider<ScenarioLoader>) :
        this(store, clock, limits, ScenarioLoader.of(scenarios.orderedStream().toList()))

    // Read once and kept. Concurrent first requests may repeat the query, but none of them waits for another.
    private val signingKey by lazy(LazyThreadSafetyMode.PUBLICATION) { store.transaction { store.signingKey() } }

    fun bootstrap(cookie: String?): Access {
        val now = clock.instant()
        return resume(cookie, now) ?: Access(SessionTokens.issueOpening(signingKey, now + OPENING_LIFETIME), null)
    }

    private fun resume(cookie: String?, now: Instant): Access? {
        val digest = SessionTokens.sessionDigest(cookie) ?: return null
        val csrf = tokenOf(cookie)
        return store.transaction {
            active(store.lockSession(digest), now)?.let { session ->
                store.saveSession(session.copy(lastSeenAt = now))
                Access(csrf, store.activeRun(digest))
            }
        }
    }

    /** Opening always creates another session. The one in the cookie, if still active, ends here with its runs. */
    fun open(cookie: String?, csrf: String?, recovery: String? = null): OpenedSession {
        val now = clock.instant()
        // Only the server can sign a proof. Once its key is in memory, an attempt without one uses no connection and
        // waits for no lock. Until then every attempt needs the storage, which holds the key.
        val opening = SessionTokens.readOpening(signingKey, csrf, now)
        val replaced = SessionTokens.sessionDigest(cookie)
        val ownsReplaced = replaced != null && ownsSession(cookie, csrf)
        if (opening == null && !ownsReplaced) throw invalidToken()

        // An active session ends only with its own token. Without one, only an opening token is enough.
        fun requireProof(session: StoredSession?) {
            val proven = if (session == null) opening != null else ownsReplaced
            if (!proven) throw invalidToken()
        }
        return store.transaction {
            // Read without locks first: the token of a session that already ended never waits for the gate.
            requireProof(active(replaced?.let(store::findSession), now))
            // First the gate and then the session: every opening takes the locks in this order.
            val openings = store.lockOpenings()
            val stored = replaced?.let(store::lockSession)
            val previous = active(stored, now)
            requireProof(previous)
            if (previous != null) {
                store.removeSession(previous.digest)
            } else if (opening == null || !store.consume(opening)) {
                throw invalidToken()
            }
            val spent = openings.spend(now, limits.openingsPerMinute)
            store.saveOpenings(spent ?: throw exhausted("session_quota", openings, now))
            store.removeExpired(now - IDLE_LIFETIME, now - SESSION_LIFETIME, now, now - RETENTION)

            val identifier = SessionTokens.newSession()
            val digest = SessionTokens.digest(identifier)
            store.addSession(StoredSession(digest, now, now, Budget(now, 0)))
            val proven = previous == null && SessionTokens.matches(SessionTokens.recovery(signingKey, cookie.orEmpty()), recovery)
            val source = if (proven) recoverable(requireNotNull(replaced), now) else null
            val run = if (source != null) {
                store.transfer(source.digest, digest, now + REPEAT)
                store.activeRun(digest)
            } else {
                addRun(digest, 1)
            }
            OpenedSession(identifier, Access(tokenOf(identifier), run), SessionTokens.recovery(signingKey, identifier))
        }
    }

    /**
     * The session whose work a browser gets back with a fresh opening proof and both cookies of [digest]. It is that
     * session while it is retained, or the one that took its work a moment ago, when the answer that carried the new
     * cookies was lost. A session without runs left to start gives nothing back: only a clean one lets its person go on.
     */
    private fun recoverable(digest: String, now: Instant): StoredSession? =
        (store.lockSession(digest) ?: store.lockReplacement(digest, now))
            ?.takeIf { it.lastSeenAt > now - RETENTION && store.activeRun(it.digest).ordinal < limits.runsPerSession }

    /** Every accepted request counts as activity. Writes also need the token of this session and some budget. */
    fun authenticate(cookie: String?, csrf: String?, write: Boolean): StoredSession {
        val digest = SessionTokens.sessionDigest(cookie) ?: throw sessionRequired()
        val permitted = !write || ownsSession(cookie, csrf)
        return store.transaction {
            val now = clock.instant()
            val session = active(store.lockSession(digest), now) ?: throw sessionRequired()
            if (!permitted) throw invalidToken()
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
        if (scenario != "empty" && !scenarios.offers(scenario)) throw ApiFailure(422, "scenario_unavailable")
        val run = nextRun(digest)
        if (scenario == "empty") return run
        scenarios.load(run.runId, scenario)
        // The scenario moved the revision of the run, and the answer is the run as it begins.
        return store.ownedRun(digest, run.runId) ?: run
    }

    /**
     * Adds another run to the session and makes it the active one, unless the session has used its quota. The caller
     * holds the lock of the session, so the run it adds is the next one and no other action sees the previous run active.
     */
    fun nextRun(digest: String): Run {
        val ordinal = store.activeRun(digest).ordinal + 1
        if (ordinal > limits.runsPerSession) throw ApiFailure(429, "run_quota")
        return addRun(digest, ordinal)
    }

    private fun addRun(digest: String, ordinal: Int): Run =
        Run("run-${UUID.randomUUID()}", ordinal, 0).also { store.addRun(digest, it) }

    private fun active(session: StoredSession?, now: Instant): StoredSession? = session?.takeIf { isActive(it, now) }

    private fun tokenOf(cookie: String?): String = SessionTokens.csrf(signingKey, cookie.orEmpty())

    private fun ownsSession(cookie: String?, csrf: String?): Boolean = SessionTokens.matches(tokenOf(cookie), csrf)

    private fun sessionRequired() = ApiFailure(401, "session_required")

    private fun invalidToken() = ApiFailure(403, "csrf_rejected")

    private fun exhausted(code: String, budget: Budget, now: Instant) = ApiFailure(429, code, budget.secondsLeft(now))

    companion object {
        private val OPENING_LIFETIME: Duration = Duration.ofMinutes(5)
        private val RETENTION: Duration = Duration.ofHours(12)
        private val REPEAT: Duration = Duration.ofMinutes(5)
        private val IDLE_LIFETIME: Duration = Duration.ofMinutes(60)
        private val SESSION_LIFETIME: Duration = Duration.ofHours(4)

        /**
         * Whether the session still lives at [now]: it was seen less than an hour ago and was opened less than four
         * hours ago. It is the rule for every entry that acts for a session, so none of them accepts what another refuses.
         */
        fun isActive(session: StoredSession, now: Instant): Boolean =
            now < session.lastSeenAt + IDLE_LIFETIME && now < session.openedAt + SESSION_LIFETIME
    }
}
