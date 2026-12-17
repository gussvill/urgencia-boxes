package dev.urgencia.assignments

import java.time.Clock

sealed interface Admission

data class Admitted(val operation: Operation) : Admission

data class Conflict(val code: String) : Admission

/** Urgencia did not answer, so the order cannot be verified and nothing was stored. */
data object Unverified : Admission

sealed interface Reconciliation

/** The operation after the reading. [probed] says that the reading was the probe of an open protection. */
data class Reconciled(val operation: Operation, val probed: Boolean) : Reconciliation

data object Missing : Reconciliation

data class TooSoon(val seconds: Int) : Reconciliation

data object ProbeRunning : Reconciliation

data object ProbeLost : Reconciliation

data object NoReading : Reconciliation

/** Takes each order from its admission to a box, or to a pending state that a person can resolve. */
class Assignments(
    private val store: AssignmentStore,
    private val beds: Beds,
    private val urgency: Urgency,
    private val breaker: CircuitBreaker,
    private val clock: Clock,
) {
    fun admit(identity: Identity): Admission = Unverified

    fun find(key: Key): Operation? = null

    fun step(key: Key): Boolean = false

    fun reconcile(key: Key): Reconciliation = Missing

    fun release(key: Key, visitId: String, box: String): Command? = null

    fun simulate(runId: String, mode: Mode, operationId: String?): Command = Command.REFUSED
}
