package dev.urgencia.assignments

import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.concurrent.ConcurrentHashMap
import java.util.function.LongSupplier

/**
 * The protection of one run, as it is stored. [revision] grows only when the protection opens or closes, so the two
 * changes can be told apart and ordered by whoever is notified. [streak] counts the operations exhausted in a row.
 */
data class Circuit(
    val runId: String,
    val mode: Mode = Mode.NORMAL,
    val open: Boolean = false,
    val revision: Int = 0,
    val streak: Int = 0,
    val openUntil: Instant? = null,
    val probe: String? = null,
    val probeUntil: Instant? = null,
)

sealed interface ProbeClaim

/** The wait since the opening has not ended. [seconds] is rounded up, so a retry at that moment is accepted. */
data class NotDue(val seconds: Int) : ProbeClaim

/** Another request is already probing. */
data object Probing : ProbeClaim

data class Granted(val circuit: Circuit) : ProbeClaim

/**
 * Decides when the protection of a run opens, who may probe the bed system and when it closes again.
 *
 * It keeps no state of its own: every call takes the stored [Circuit] and returns the one to store, and the caller
 * holds the lock of the run meanwhile. An implementation backed by a library restores its breaker from that state,
 * applies one call and gives the state back.
 */
interface CircuitBreaker {
    /** Whether a send may be made now. */
    fun permits(circuit: Circuit): Boolean

    /** The bed system answered an operation, whatever the answer: the operations exhausted in a row start again. */
    fun answered(circuit: Circuit): Circuit

    /** An operation used its whole budget without an answer. */
    fun exhausted(circuit: Circuit): Circuit

    /** Reserves the only probe of the run for [token], if the wait since the opening has ended. */
    fun claim(circuit: Circuit, token: String): ProbeClaim

    /** The probe ended. Only a probe that found the bed system [available] closes the protection. */
    fun probed(circuit: Circuit, available: Boolean): Circuit

    companion object {
        /** Real time between the opening and the first probe, and between a failed probe and the next one. */
        val WAIT: Duration = Duration.ofSeconds(30)

        /** How long a probe may stay without an outcome before another request takes its place. */
        val PROBE_LEASE: Duration = Duration.ofSeconds(10)

        /** Operations exhausted in a row that open the protection: one in a declared outage, two otherwise. */
        fun threshold(mode: Mode): Int = if (mode == Mode.OFFLINE) 1 else 2
    }
}

/**
 * The real wait of the protection of every run and its single probe: what a breaker of a library cannot keep, because
 * it lives in memory and measures the wait with the date of the computer.
 *
 * The process that opened the protection measures the wait with the monotonic [ticker], so a change of the date cannot
 * shorten it. Another process, or this one after a restart, starts from the stored deadline and never waits more than
 * the whole period. The probe belongs to the token stored for the run until its lease ends.
 */
internal class RealWait(private val clock: Clock, private val ticker: LongSupplier) {
    private class Deadline(val until: Instant, val nanos: Long)

    private val deadlines = ConcurrentHashMap<String, Deadline>()

    /** Starts the whole wait of [runId] now and returns the deadline to store. */
    fun start(runId: String): Instant {
        val until = now() + CircuitBreaker.WAIT
        deadlines[runId] = Deadline(until, ticker.asLong + CircuitBreaker.WAIT.toNanos())
        return until
    }

    /** The protection of [runId] closed: nothing is left to wait. */
    fun forget(runId: String) {
        deadlines.remove(runId)
    }

    fun claim(circuit: Circuit, token: String): ProbeClaim {
        val left = left(circuit)
        val now = now()
        return when {
            left > 0 -> NotDue(((left + NANOS - 1) / NANOS).toInt())
            circuit.probeUntil != null && circuit.probeUntil > now -> Probing
            else -> Granted(circuit.copy(probe = token, probeUntil = now + CircuitBreaker.PROBE_LEASE))
        }
    }

    /** Nanoseconds until the next probe. */
    private fun left(circuit: Circuit): Long {
        val until = circuit.openUntil ?: return 0
        val known = deadlines[circuit.runId]?.takeIf { it.until == until } ?: Deadline(
            until,
            ticker.asLong + Duration.between(now(), until).coerceIn(Duration.ZERO, CircuitBreaker.WAIT).toNanos(),
        ).also { deadlines[circuit.runId] = it }
        return known.nanos - ticker.asLong
    }

    // PostgreSQL keeps microseconds, and the stored deadline has to be recognised when it is read again.
    private fun now(): Instant = clock.instant().truncatedTo(ChronoUnit.MICROS)

    private companion object {
        const val NANOS = 1_000_000_000L
    }
}
