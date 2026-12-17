package dev.urgencia.app

import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.util.unit.DataSize

/** Order of the checks of the session service, observed on the storage double: what is refused never locks. */
class SessionOrderTest {
    private val store = MemorySessionStore()
    private val sessions = Sessions(
        store,
        Clock.fixed(Instant.parse("2026-12-16T12:00:00Z"), ZoneOffset.UTC),
        SessionLimits(60, 60, 20, DataSize.ofKilobytes(16), DataSize.ofMegabytes(2)),
    )

    private fun openFresh(): OpenedSession = sessions.open(null, sessions.bootstrap(null).csrfToken)

    @Test
    fun anActiveSessionIsNotReplacedWithAnOpeningTokenAndTheGateIsNeverLocked() {
        val active = openFresh()
        val gates = store.gates
        val failure = assertThrows<ApiFailure> { sessions.open(active.cookie, sessions.bootstrap(null).csrfToken) }
        assertEquals(403, failure.status)
        assertEquals("csrf_rejected", failure.code)
        assertEquals(gates, store.gates, "a refused replacement must not wait for the gate of the openings")
        assertEquals(1, store.state.sessions.size)
    }

    @Test
    fun theReadUnderTheLockDecidesWhetherAnActiveSessionEnds() {
        val active = openFresh()
        // The read without locks did not see the session yet (another opening committed it in between).
        val late = object : SessionStore by store {
            override fun findSession(digest: String): StoredSession? = null
        }
        val racing = Sessions(
            late,
            Clock.fixed(Instant.parse("2026-12-16T12:00:00Z"), ZoneOffset.UTC),
            SessionLimits(60, 60, 20, DataSize.ofKilobytes(16), DataSize.ofMegabytes(2)),
        )
        val failure = assertThrows<ApiFailure> { racing.open(active.cookie, racing.bootstrap(null).csrfToken) }
        assertEquals(403 to "csrf_rejected", failure.status to failure.code)
        assertEquals(1, store.state.sessions.size, "an opening token alone never ends an active session")
    }

    @Test
    fun theIdempotencyKeyHasOneToTwoHundredFiftySixCharacters() {
        openFresh()
        val session = store.state.sessions.values.single()
        for (key in listOf("", "k".repeat(257))) {
            val failure = assertThrows<ApiFailure> { sessions.startScenario(session, key, "empty") }
            assertEquals(400 to "idempotency_key_required", failure.status to failure.code)
        }
        assertEquals(2, sessions.startScenario(session, "k", "empty").ordinal)
        assertEquals(3, sessions.startScenario(session, "k".repeat(256), "empty").ordinal)
    }
}
