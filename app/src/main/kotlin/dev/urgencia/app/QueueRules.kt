package dev.urgencia.app

import java.time.Duration
import java.time.Instant

/**
 * The waiting targets and the escalation rule of the queue. Every comparison is made in whole seconds and is
 * strict: a visit is over its target one second after it, and rises one second after twice its target.
 */
object QueueRules {
    const val ESCALATION_CODE = "wait_above_double_target"
    const val SATURATION_COUNT = 5
    const val SATURATION_INTERVAL_SECONDS = 3600L

    private val targets = mapOf(1 to 0L, 2 to 600L, 3 to 3600L, 4 to 7200L, 5 to 14_400L)

    /** Seconds from the triage to the start of care that the category allows. */
    fun target(category: Int): Long = targets.getValue(category)

    /** C3 to C5 rise one step when they wait more than twice their target. C1 and C2 never rise. */
    fun rises(category: Int): Boolean = category >= 3

    fun limit(category: Int): Long = 2 * target(category)

    /** Whole seconds from the triage to [now]. A reading never goes below zero. */
    fun waited(triageAt: Instant, now: Instant): Long = maxOf(0L, Duration.between(triageAt, now).seconds)

    fun excess(category: Int, waited: Long): Long = maxOf(0L, waited - target(category))

    /** The first instant at which the wait is over the target of the original category. */
    fun overdueAt(triageAt: Instant, category: Int): Instant = triageAt.plusSeconds(target(category) + 1)

    /** The first instant at which the wait is over twice the target of the original category. */
    fun riseAt(triageAt: Instant, category: Int): Instant = triageAt.plusSeconds(limit(category) + 1)

    /** The category used to order the queue, once the visit has risen or not. */
    fun effective(category: Int, risen: Boolean): Int = if (risen) category - 1 else category

    /** The explanation of a rise. Only the minutes of the text are rounded up. */
    fun reason(category: Int, waited: Long): String =
        "escalada de C$category a C${category - 1}: espera ${(waited + 59) / 60} min > 2 x ${target(category) / 60} min"
}
