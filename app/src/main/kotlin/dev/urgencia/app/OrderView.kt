package dev.urgencia.app

import java.time.Instant

/** One line of the history and where it goes among the others. */
internal class HistoryEntry(private val place: Place, private val at: Instant, val document: Map<String, Any?>) : Comparable<HistoryEntry> {
    // An event has its own place. What happens between two events has only its instant to tell what came first.
    override fun compareTo(other: HistoryEntry): Int =
        place.compareTo(other.place).takeIf { it != 0 || place.phase != Place.CLOCK } ?: at.compareTo(other.at)
}

/** The orders of a run as the documents of the queue, the alerts and the history show them. */
internal object OrderView {
    const val UNASSIGNED = "unassigned"
    private val UNSAFE = Regex("[^A-Za-z0-9_-]")
    private const val LONGEST_NAME = 128

    /** What the last order of a waiting visit says about its box. */
    fun status(order: Order?): String = when {
        order == null || order.status == OrderStatus.CANCELLED -> UNASSIGNED
        order.status == OrderStatus.RESERVED && order.conflict -> "conflict"
        order.status == OrderStatus.PENDING && order.resolution == OrderResolution.NO_CAPACITY -> order.resolution.wire
        else -> order.status.wire
    }

    /** The orders with something left to do. A doubt stays until it is resolved, also when its visit does not wait any more. */
    fun pending(records: OrderRecords, waiting: List<Any?>): List<Map<String, Any?>> = records.orders
        .filter { order ->
            order === records.of(order.visitId) && when (order.status) {
                OrderStatus.TRANSPORT_PENDING, OrderStatus.PROCESSING -> true
                OrderStatus.PENDING -> order.uncertain || order.visitId in waiting
                OrderStatus.RESERVED -> order.conflict && order.visitId in waiting
                OrderStatus.CANCELLED -> false
            }
        }
        .map { order ->
            linkedMapOf<String, Any?>(
                "operationId" to order.operationId, "visitId" to order.visitId, "patientId" to order.patientId,
                "attempts" to order.attempts, "resolution" to order.resolution.wire,
                "status" to if (order.status == OrderStatus.RESERVED) "conflict" else order.status.wire,
                "resultVersion" to order.version,
            ).also { document ->
                order.hold?.let { document["blockedReason"] = it }
                order.errorCode?.let { document["errorCode"] = it }
            }
        }

    /** The orders that wait for somebody, while they do, and every conflict of a box. */
    fun alerts(records: OrderRecords): List<Pair<Instant, Map<String, Any?>>> =
        records.orders.filter { it.alertedAt != null && !it.alertClosed }.map {
            val at = requireNotNull(it.alertedAt)
            at to linkedMapOf("type" to "pending_box", "patientId" to it.patientId, "at" to HistoryView.wire(at), "reason" to it.resolution.wire)
        } + records.conflicts.map {
            it.at to linkedMapOf(
                "type" to "box_conflict", "at" to HistoryView.wire(it.at), "box" to name(it.box), "visitId" to it.visitId,
                "conflictingVisitId" to it.holderId, "reason" to "box_in_use",
            )
        }

    /** The contract limits the name of the box in an alert more than in the event that brought it. */
    private fun name(box: String): String = UNSAFE.replace(box, "_").take(LONGEST_NAME)

    fun transitions(runId: String, records: OrderRecords): List<LinkedHashMap<String, out Any?>> = records.transitions.map {
        linkedMapOf(
            "runId" to runId, "visitId" to it.visitId, "operationId" to it.operationId, "sequence" to it.sequence,
            "at" to HistoryView.wire(it.at), "subject" to "operation", "fromState" to it.from, "toState" to it.to,
            "reason" to it.reason, "correlationId" to it.correlationId,
        )
    }

    fun activity(records: OrderRecords): List<HistoryEntry> = records.activity.map {
        val document = linkedMapOf<String, Any?>(
            "at" to HistoryView.wire(it.at), "kind" to it.kind.wire, "patientId" to it.patientId, "visitId" to it.visitId,
            "operationId" to it.operationId,
        )
        it.attempt?.let { attempt -> document["attempt"] = attempt }
        it.box?.let { box -> document["box"] = box }
        it.reason?.let { reason -> document["reason"] = reason }
        it.eventId?.let { event -> document["eventId"] = event }
        HistoryEntry(it.place, it.at, document)
    }
}
