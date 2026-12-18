package dev.urgencia.app

import java.time.Duration
import java.time.Instant
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** The rule that keeps a session active, at the instants where it changes its answer. */
class SessionsActiveRuleTest {
    private val opened = Instant.parse("2026-12-17T08:00:00Z")

    private fun session(seen: Instant) = StoredSession("digest-a", opened, seen, Budget(opened, 0))

    @Test
    fun aSessionSeenAMomentAgoIsActive() {
        assertTrue(Sessions.isActive(session(opened), opened))
    }

    @Test
    fun aSessionIsActiveUntilItHasBeenIdleForAnHourAndNotAfter() {
        val seen = opened.plus(Duration.ofHours(1))
        val limit = seen.plus(Duration.ofMinutes(60))

        assertTrue(Sessions.isActive(session(seen), limit.minusNanos(1)))
        assertFalse(Sessions.isActive(session(seen), limit))
        assertFalse(Sessions.isActive(session(seen), limit.plusNanos(1)))
    }

    @Test
    fun aSessionEndsFourHoursAfterItWasOpenedHoweverRecentlyItWasSeen() {
        val limit = opened.plus(Duration.ofHours(4))

        assertTrue(Sessions.isActive(session(limit.minusSeconds(1)), limit.minusNanos(1)))
        assertFalse(Sessions.isActive(session(limit.minusSeconds(1)), limit))
        assertFalse(Sessions.isActive(session(limit.minusSeconds(1)), limit.plusNanos(1)))
    }
}
