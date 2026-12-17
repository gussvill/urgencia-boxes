package dev.urgencia.assignments

import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig.SlidingWindowType
import java.time.Duration
import java.time.Instant
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test

/** The rules of CB1 over the port, for every implementation of it. [restored] is the same one in a new process. */
abstract class CircuitBreakerContractTest {
    protected val time = TestTime()

    protected abstract fun restored(): CircuitBreaker

    private fun open(breaker: CircuitBreaker, mode: Mode = Mode.OFFLINE): Circuit = breaker.exhausted(Circuit("run-1", mode))

    private fun claim(breaker: CircuitBreaker, circuit: Circuit, token: String = "probe"): Circuit =
        (breaker.claim(circuit, token) as Granted).circuit

    @Test
    fun scn036_normalOpensAfterTwoInARowAndAnOutageAfterOne() {
        val breaker = restored()
        for (mode in Mode.entries - Mode.OFFLINE) {
            val once = breaker.exhausted(Circuit("run-1", mode))
            assertTrue(breaker.permits(once), mode.wire)
            val twice = breaker.exhausted(once)
            assertFalse(breaker.permits(twice), mode.wire)
            assertEquals(listOf(true, 1), listOf(twice.open, twice.revision))
        }
        assertFalse(breaker.permits(open(breaker)))
    }

    @Test
    fun scn036_anAnswerBreaksTheRowButDoesNotClose() {
        val breaker = restored()
        val once = breaker.exhausted(Circuit("run-1"))
        assertTrue(breaker.permits(breaker.exhausted(breaker.answered(once))))
        val opened = open(breaker)
        assertFalse(breaker.permits(breaker.answered(opened)))
        assertEquals(opened, breaker.exhausted(opened), "an order that was in flight does not open it again")
    }

    @Test
    fun scn036_aRowCountedBeforeAnOutageOpensItOnce() {
        val breaker = restored()
        val once = breaker.exhausted(Circuit("run-1"))
        assertEquals(listOf(false, 1), listOf(once.open, once.streak))
        val opened = breaker.exhausted(once.copy(mode = Mode.OFFLINE))
        assertEquals(listOf(true, 1, 0), listOf(opened.open, opened.revision, opened.streak))
    }

    @Test
    fun scn036_theRowOfOneRunDoesNotCountForAnother() {
        val breaker = restored()
        val first = breaker.exhausted(Circuit("run-1"))
        val second = breaker.exhausted(Circuit("run-2"))
        assertEquals(listOf(1, 1), listOf(first.streak, second.streak))
        assertTrue(breaker.permits(second))
        assertFalse(breaker.permits(breaker.exhausted(first)))
    }

    @Test
    fun scn036_theProbeWaitsThirtyRealSecondsRoundedUp() {
        val breaker = restored()
        val circuit = open(breaker)
        assertEquals(NotDue(30), breaker.claim(circuit, "probe"))
        time.pass(Duration.ofMillis(1))
        assertEquals(NotDue(30), breaker.claim(circuit, "probe"))
        time.pass(Duration.ofMillis(29_998))
        assertEquals(NotDue(1), breaker.claim(circuit, "probe"))
        time.pass(Duration.ofMillis(1))
        assertTrue(breaker.claim(circuit, "probe") is Granted)
    }

    @Test
    fun scn036_theWaitIsRecoveredFromTheStoredDeadlineAndNeverGrows() {
        val circuit = open(restored())
        time.pass(Duration.ofSeconds(20))
        assertEquals(NotDue(10), restored().claim(circuit, "probe"))
        // The stored deadline is read with a clock that was moved back an hour: the wait is thirty seconds at most.
        time.jump(Duration.ofHours(-1))
        assertEquals(NotDue(30), restored().claim(circuit, "probe"))
    }

    @Test
    fun scn036_changingTheDateOfTheComputerDoesNotShortenTheWait() {
        val breaker = restored()
        val circuit = open(breaker)
        time.jump(Duration.ofHours(2))
        assertEquals(NotDue(30), breaker.claim(circuit, "probe"))
        time.pass(Duration.ofSeconds(30))
        assertTrue(breaker.claim(circuit, "probe") is Granted)
    }

    @Test
    fun scn036_onlyOneProbeRunsAndItsPlaceIsRecoveredIfItNeverEnds() {
        val breaker = restored()
        val opened = open(breaker)
        time.pass(CircuitBreaker.WAIT)
        val probing = claim(breaker, opened, "first")
        assertEquals("first", probing.probe)
        assertEquals(Probing, breaker.claim(probing, "second"))
        assertEquals(Probing, restored().claim(probing, "second"))
        assertFalse(breaker.permits(probing))
        time.pass(CircuitBreaker.PROBE_LEASE)
        assertEquals("second", claim(restored(), probing, "second").probe)
    }

    @Test
    fun scn036_aProbeClosesOrWaitsAgain() {
        val breaker = restored()
        val opened = open(breaker)
        time.pass(CircuitBreaker.WAIT)
        val failed = breaker.probed(claim(breaker, opened), false)
        assertEquals(listOf(true, 1, null), listOf(failed.open, failed.revision, failed.probe))
        assertEquals(NotDue(30), breaker.claim(failed, "probe"))
        time.pass(CircuitBreaker.WAIT)
        val closed = breaker.probed(claim(breaker, failed), true)
        assertTrue(breaker.permits(closed))
        assertEquals(listOf(false, 2, 0, null), listOf(closed.open, closed.revision, closed.streak, closed.openUntil))
        assertEquals(3, breaker.exhausted(closed).revision)
    }

    @Test
    fun scn036_eachRunHasItsOwnProtection() {
        val breaker = restored()
        val first = open(breaker)
        time.pass(Duration.ofSeconds(15))
        val second = breaker.exhausted(Circuit("run-2", Mode.OFFLINE))
        assertEquals(NotDue(15), breaker.claim(first, "probe"))
        assertEquals(NotDue(30), breaker.claim(second, "probe"))
    }

    @Test
    fun theDeadlineFitsWhatTheDatabaseStores() {
        time.now = Instant.parse("2026-12-17T12:00:00.123456789Z")
        assertEquals(0, requireNotNull(open(restored()).openUntil).nano % 1_000)
    }
}

@Tag("assignment")
class CircuitBreakerTest : CircuitBreakerContractTest() {
    override fun restored(): CircuitBreaker = Resilience4jCircuitBreaker(time, time)

    @Test
    fun scn036_theLibraryCountsTheRowOfEachModeAndOneProbe() {
        for (mode in Mode.entries) {
            val settings = Resilience4jCircuitBreaker.settings(mode)
            val threshold = CircuitBreaker.threshold(mode)
            assertEquals(SlidingWindowType.COUNT_BASED, settings.slidingWindowType, mode.wire)
            assertEquals(listOf(threshold, threshold), listOf(settings.slidingWindowSize, settings.minimumNumberOfCalls), mode.wire)
            assertEquals(100f, settings.failureRateThreshold, mode.wire)
            assertEquals(1, settings.permittedNumberOfCallsInHalfOpenState, mode.wire)
            // The wait belongs to this service: the library never moves on its own from open to probing.
            assertFalse(settings.isAutomaticTransitionFromOpenToHalfOpenEnabled, mode.wire)
        }
    }
}
