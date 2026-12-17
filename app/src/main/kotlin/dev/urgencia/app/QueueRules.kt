package dev.urgencia.app

import java.time.Instant

/**
 * The waiting targets and the escalation rule of the queue. Every comparison is made in whole seconds and is
 * strict: a visit is over its target one second after it, and rises one second after twice its target.
 */
object QueueRules {
    const val ESCALATION_CODE = "wait_above_double_target"
    const val SATURATION_COUNT = 5
    const val SATURATION_INTERVAL_SECONDS = 3600L

    /** Seconds from the triage to the start of care that the category allows. */
    fun target(category: Int): Long = 0L

    /** C3 to C5 rise one step when they wait more than twice their target. C1 and C2 never rise. */
    fun rises(category: Int): Boolean = false

    fun limit(category: Int): Long = 0L

    /** Whole seconds from the triage to [now]. A reading never goes below zero. */
    fun waited(triageAt: Instant, now: Instant): Long = 0L

    fun excess(category: Int, waited: Long): Long = 0L

    /** The first instant at which the wait is over the target of the original category. */
    fun overdueAt(triageAt: Instant, category: Int): Instant = triageAt

    /** The first instant at which the wait is over twice the target of the original category. */
    fun riseAt(triageAt: Instant, category: Int): Instant = triageAt

    /** The category used to order the queue, once the visit has risen or not. */
    fun effective(category: Int, risen: Boolean): Int = category

    /** The explanation of a rise. Only the minutes of the text are rounded up. */
    fun reason(category: Int, waited: Long): String = ""
}
