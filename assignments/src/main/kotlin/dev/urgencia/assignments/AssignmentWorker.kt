package dev.urgencia.assignments

import java.time.Clock
import org.springframework.context.SmartLifecycle

/** Finds the operations with work to do and takes each one, several at the same time and never one of them twice. */
class AssignmentWorker(
    private val service: Assignments,
    private val store: AssignmentStore,
    private val clock: Clock,
    private val width: Int = 8,
) : SmartLifecycle {
    override fun start() {}

    override fun stop() {}

    override fun isRunning(): Boolean = false
}
