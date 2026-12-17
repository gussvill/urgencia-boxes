package dev.urgencia.app

import java.time.Instant

/** Where each visit is, as the accepted events left it. */
internal class Board(events: List<StoredEvent>) {
    private class Stay(val state: String, val box: String?)

    private val stays = LinkedHashMap<String, Stay>()

    init {
        events.forEach(::apply)
    }

    fun apply(event: StoredEvent) {
        val visit = event.visitId ?: return
        if (event.outcome == Outcome.ACCEPTED) stays[visit] = Stay(event.kind.to, event.box)
    }

    /** Whether the visit has its triage and nobody has started to care for it. */
    fun waits(visitId: String): Boolean = stays[visitId]?.state == EventKind.TRIAGE.to

    /** The box where the visit is in care now. */
    fun boxOf(visitId: String): String? = stays[visitId]?.box

    fun left(visitId: String): Boolean = stays[visitId]?.state in setOf(EventKind.DISCHARGE.to, EventKind.HOSPITALIZATION.to)

    /** The other visits in care in [box] now. */
    fun others(box: String, visitId: String): List<String> = stays.filter { it.key != visitId && it.value.box == box }.keys.toList()
}

/** Stores the changes of the orders of a run together with the trace each one leaves in its history. */
internal class OrderLedger(
    val runId: String,
    private val store: OrderStore,
    private val at: Instant,
    private val place: Place,
    private val next: () -> Long,
) {
    /** Stores the order and, when its state is another one, the transition. */
    fun move(before: Order, after: Order, reason: String, correlationId: String): Order {
        if (after != before) store.save(runId, after)
        if (after.state != before.state) {
            store.add(runId, OrderTransition(next(), at, after.operationId, after.visitId, before.state, after.state, reason, correlationId))
        }
        return after
    }

    fun note(kind: ActivityKind, order: Order, attempt: Int? = null, box: String? = null, reason: String? = null, eventId: String? = null) =
        store.add(runId, OrderActivity(kind, at, place, order.operationId, order.visitId, order.patientId, attempt, box, reason, eventId))

    /** Opens the alert of an order that ended without a box. Each order has one. */
    fun alert(order: Order): Order {
        if (order.alertedAt != null) return order
        note(ActivityKind.ALERT_OPENED, order, reason = order.resolution.wire)
        return order.copy(alertedAt = at).also { store.save(runId, it) }
    }

    fun close(order: Order, reason: String, eventId: String? = null): Order {
        if (order.alertedAt == null || order.alertClosed) return order
        note(ActivityKind.ALERT_CLOSED, order, reason = reason, eventId = eventId)
        return order.copy(alertClosed = true).also { store.save(runId, it) }
    }

    /** [visitId] is in care in the box reserved by [order]. The reservation keeps its holder and somebody has to look. */
    fun conflict(order: Order, visitId: String, correlationId: String): Order {
        store.add(runId, BoxConflict(at, requireNotNull(order.box), visitId, order.visitId))
        return move(order, order.copy(conflict = true), "box_conflict", correlationId)
    }
}

/**
 * Makes the orders follow what happens to their visits. A care start ends the wait for a box wherever it happens, a
 * box that is not going to be used is given back, and a start in the box of another visit is told and not corrected.
 */
internal class OrderTracker(
    private val engine: QueueSession,
    private val run: RunState,
    events: List<StoredEvent>,
    private val store: OrderStore,
) : QueueSession by engine {
    private val board = Board(events)
    private var clock = run.clock

    override fun before(at: Instant, receipt: Long, phase: Int) {
        if (at > clock) clock = at
        engine.before(at, receipt, phase)
    }

    override fun applied(event: StoredEvent) {
        engine.applied(event)
        val visit = event.visitId ?: return
        val left = board.boxOf(visit)
        board.apply(event)
        val ledger = OrderLedger(run.runId, store, clock, Place(event.receipt, Place.EVENT), engine::next)
        if (event.kind == EventKind.CARE_START) started(ledger, visit, requireNotNull(event.box), event.eventId)
        if (event.kind.closesVisit) closed(ledger, visit, left, event.eventId)
    }

    private fun started(ledger: OrderLedger, visitId: String, box: String, eventId: String) {
        val orders = store.orders(run.runId)
        orders.lastOrNull { it.visitId == visitId }?.let { own ->
            val elsewhere = own.holds && own.box != box
            if (!elsewhere && !own.open && own.status != OrderStatus.PENDING) return@let
            ledger.note(ActivityKind.MANUAL_START, own, box = box, eventId = eventId)
            val closed = ledger.close(own, EventKind.CARE_START.wire, eventId)
            if (elsewhere) store.save(run.runId, closed.copy(release = Release.WANTED))
        }
        orders.filter { it.visitId != visitId && it.holds && it.box == box }.forEach { ledger.conflict(it, visitId, eventId) }
    }

    private fun closed(ledger: OrderLedger, visitId: String, box: String?, eventId: String) {
        for (order in store.orders(run.runId)) {
            if (!order.holds) continue
            if (order.visitId == visitId) {
                store.save(run.runId, order.copy(release = Release.WANTED))
            } else if (order.conflict && order.box == box && board.others(requireNotNull(box), order.visitId).isEmpty()) {
                ledger.move(order, order.copy(conflict = false), "box_freed", eventId)
            }
        }
    }
}
