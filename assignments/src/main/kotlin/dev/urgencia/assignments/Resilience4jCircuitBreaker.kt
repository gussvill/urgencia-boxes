package dev.urgencia.assignments

import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig
import java.time.Clock
import java.util.function.LongSupplier

/** The protection of a run with the decisions of Resilience4j. Not written yet: every call leaves the state as it is. */
class Resilience4jCircuitBreaker(private val clock: Clock, private val ticker: LongSupplier) : CircuitBreaker {
    override fun permits(circuit: Circuit): Boolean = true

    override fun answered(circuit: Circuit): Circuit = circuit

    override fun exhausted(circuit: Circuit): Circuit = circuit

    override fun claim(circuit: Circuit, token: String): ProbeClaim = Probing

    override fun probed(circuit: Circuit, available: Boolean): Circuit = circuit

    companion object {
        fun settings(mode: Mode): CircuitBreakerConfig = CircuitBreakerConfig.ofDefaults()
    }
}
