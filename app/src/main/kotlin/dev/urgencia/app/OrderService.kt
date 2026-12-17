package dev.urgencia.app

import java.time.Clock

/** The orders of a run: who gets the next one, what Asignaciones says about them and what a person decides. */
class OrderService(
    private val store: EventStore,
    private val queue: QueueRecorder,
    private val orders: OrderStore,
    private val assignments: AssignmentsGateway,
    private val clock: Clock,
) {
    fun dispatch(session: String, key: String, expectedRunId: String, expectedRevision: Long): Reply = Reply(501, "{}")

    fun order(session: String, operationId: String): Reply = Reply(501, "{}")

    fun control(session: String, key: String, action: String, operationId: String?, closureId: String?): Reply = Reply(501, "{}")

    fun simulate(session: String, key: String, mode: String, operationId: String?): Reply = Reply(501, "{}")

    fun eligibility(runId: String, operationId: String): Reply = Reply(501, "{}")

    fun result(operationId: String, fields: Map<String, Any?>): Reply = Reply(501, "{}")

    /** Tells Asignaciones what it still has to know about one order. Returns whether it is done. */
    fun tell(runId: String, operationId: String): Boolean = false
}
