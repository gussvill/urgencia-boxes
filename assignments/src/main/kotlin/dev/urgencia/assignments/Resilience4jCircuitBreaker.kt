package dev.urgencia.assignments

import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig.SlidingWindowType
import java.time.Clock
import java.util.concurrent.TimeUnit
import java.util.function.LongSupplier
import io.github.resilience4j.circuitbreaker.CircuitBreaker as Breaker

/**
 * The protection of a run with the decisions of Resilience4j, over the state stored for the run.
 *
 * The library counts the row of exhausted operations against the threshold of the mode and decides whether the outcome
 * of the probe closes the protection. Its breaker lives in memory, so every call rebuilds one from the stored [Circuit],
 * gives it one outcome and stores what it decided: nothing of it outlives the call, and the lock of the run is held
 * meanwhile. The real wait before a probe, the single probe of the run and the revision stay with this service, in
 * [RealWait] and in the stored state, because the library would keep them in memory and measure the wait with the date.
 */
class Resilience4jCircuitBreaker(clock: Clock, ticker: LongSupplier) : CircuitBreaker {
    private val wait = RealWait(clock, ticker)

    override fun permits(circuit: Circuit): Boolean = !circuit.open

    override fun answered(circuit: Circuit): Circuit = circuit.copy(streak = 0)

    override fun exhausted(circuit: Circuit): Circuit {
        if (circuit.open) return circuit
        val breaker = closed(circuit)
        breaker.onError(0, TimeUnit.NANOSECONDS, Exhausted)
        if (breaker.state != Breaker.State.OPEN) return circuit.copy(streak = breaker.metrics.numberOfFailedCalls)
        return circuit.copy(open = true, revision = circuit.revision + 1, streak = 0, openUntil = wait.start(circuit.runId))
    }

    override fun claim(circuit: Circuit, token: String): ProbeClaim = wait.claim(circuit, token)

    override fun probed(circuit: Circuit, available: Boolean): Circuit {
        val breaker = Breaker.of(circuit.runId, settings(circuit.mode))
        breaker.transitionToOpenState()
        breaker.transitionToHalfOpenState()
        breaker.acquirePermission()
        if (available) breaker.onSuccess(0, TimeUnit.NANOSECONDS) else breaker.onError(0, TimeUnit.NANOSECONDS, Unavailable)
        val ended = circuit.copy(probe = null, probeUntil = null)
        if (breaker.state != Breaker.State.CLOSED) return ended.copy(openUntil = wait.start(circuit.runId))
        wait.forget(circuit.runId)
        return ended.copy(open = false, revision = circuit.revision + 1, streak = 0, openUntil = null)
    }

    /** A closed breaker with the stored row, short of the threshold even if the mode changed since it was counted. */
    private fun closed(circuit: Circuit): Breaker {
        val breaker = Breaker.of(circuit.runId, settings(circuit.mode))
        repeat(minOf(circuit.streak, CircuitBreaker.threshold(circuit.mode) - 1)) {
            breaker.onError(0, TimeUnit.NANOSECONDS, Exhausted)
        }
        return breaker
    }

    /** An operation used its whole budget without an answer. It carries no trace: nobody throws it. */
    private object Exhausted : RuntimeException("exhausted", null, false, false) {
        private fun readResolve(): Any = Exhausted
    }

    /** The probe could not read the bed system. */
    private object Unavailable : RuntimeException("unavailable", null, false, false) {
        private fun readResolve(): Any = Unavailable
    }

    companion object {
        private val SETTINGS = Mode.entries.associateWith { mode ->
            val threshold = CircuitBreaker.threshold(mode)
            CircuitBreakerConfig.custom()
                // The last [threshold] outcomes, and only when there are that many, all of them failed: a row.
                .slidingWindowType(SlidingWindowType.COUNT_BASED)
                .slidingWindowSize(threshold)
                .minimumNumberOfCalls(threshold)
                .failureRateThreshold(100f)
                .permittedNumberOfCallsInHalfOpenState(1)
                // The breaker never lives long enough to wait: the wait is measured by RealWait.
                .waitDurationInOpenState(CircuitBreaker.WAIT)
                .automaticTransitionFromOpenToHalfOpenEnabled(false)
                .build()
        }

        /** What the library receives for a run in [mode]. */
        fun settings(mode: Mode): CircuitBreakerConfig = SETTINGS.getValue(mode)
    }
}
