package dev.urgencia.app

import java.time.Instant

/**
 * The documents of the queue, the alerts and the history of a run. They are built only from the events a run received
 * and the records the queue made next to them, so reading one never changes the run.
 */
object QueueView {
    /** A visit as the events left it. */
    private class Followed(val visitId: String, val patientId: String, val ordinal: Long, val arrivedAt: Instant) {
        var triageAt: Instant? = null
        var category = 0
        var startedAt: Instant? = null
        var box: String? = null
        var conflict = false
        var closed = false
    }

    /** A visit that waits for care, read at one instant. */
    private class Position(val visit: Followed, val waited: Long, val escalated: Boolean) {
        val original: Int get() = visit.category
        val effective: Int get() = QueueRules.effective(visit.category, escalated)
        val excess: Long get() = QueueRules.excess(visit.category, waited)
    }

    private fun follow(events: List<StoredEvent>): List<Followed> {
        val visits = LinkedHashMap<String, Followed>()
        for (event in events) {
            val id = event.visitId ?: continue
            if (event.outcome != Outcome.ACCEPTED) continue
            when (event.kind) {
                EventKind.ARRIVAL -> visits[id] = Followed(id, event.patientId, event.receipt, event.at)
                EventKind.TRIAGE -> visits[id]?.let {
                    it.triageAt = event.at
                    it.category = requireNotNull(event.category)
                }
                EventKind.CARE_START -> visits[id]?.let {
                    it.startedAt = event.at
                    it.box = event.box
                    it.conflict = event.holder == false
                }
                else -> visits[id]?.closed = true
            }
        }
        return visits.values.toList()
    }

    /** The waiting visits at [at] in the order of the queue: effective category, triage instant, arrival. */
    private fun positions(visits: List<Followed>, at: Instant): List<Position> = visits
        .filter { it.triageAt != null && it.startedAt == null }
        .map {
            val waited = QueueRules.waited(requireNotNull(it.triageAt), at)
            Position(it, waited, QueueRules.rises(it.category) && waited > QueueRules.limit(it.category))
        }
        .sortedWith(compareBy<Position>({ it.effective }, { it.visit.triageAt }, { it.visit.ordinal }))

    fun queue(state: RunState, events: List<StoredEvent>, records: QueueRecords, mode: RunMode): Map<String, Any?> {
        val visits = follow(events)
        val live = mode == RunMode.LIVE
        val waiting = positions(visits, state.clock).map { item(it, records, live) }
        val control = records.orders.control
        return linkedMapOf(
            "revision" to state.revision,
            "items" to waiting,
            "runId" to state.runId,
            "serverTime" to state.confirmedAt.toString(),
            "simulatedAt" to HistoryView.wire(state.clock),
            "paused" to control.paused,
            "simulationMode" to control.mode,
            "waitingTriage" to visits.filter { it.triageAt == null }.map {
                linkedMapOf("visitId" to it.visitId, "patientId" to it.patientId, "arrivedAt" to HistoryView.wire(it.arrivedAt))
            },
            "inCare" to visits.filter { it.startedAt != null && !it.closed }.map { inCare(it, records) },
            "pendingOperations" to OrderView.pending(records.orders, waiting.map { it["visitId"] }),
            "nextEligibleVisitId" to if (control.paused || control.circuitOpen) null else waiting.find { it["eligible"] == true }?.get("visitId"),
            "mode" to mode.wire,
            "circuitOpen" to control.circuitOpen,
        )
    }

    private fun item(position: Position, records: QueueRecords, live: Boolean): Map<String, Any?> {
        val visit = position.visit
        val triage = requireNotNull(visit.triageAt)
        val rose = records.escalations.firstOrNull { it.visitId == visit.visitId }
        val riseAt = rose?.at ?: QueueRules.riseAt(triage, visit.category)
        val order = records.orders.of(visit.visitId)
        return linkedMapOf<String, Any?>(
            "patientId" to visit.patientId,
            "originalCategory" to position.original,
            "category" to position.effective,
            "waitSeconds" to position.waited,
            "excessSeconds" to position.excess,
            "escalated" to position.escalated,
            "boxStatus" to OrderView.status(order),
            "visitId" to visit.visitId,
            "box" to order?.box,
            "triageAt" to HistoryView.wire(triage),
            "targetSeconds" to QueueRules.target(visit.category),
            "escalationReason" to if (position.escalated) QueueRules.ESCALATION_CODE else null,
            "escalatedAt" to if (position.escalated) HistoryView.wire(riseAt) else null,
            "eligible" to (live && (order == null || order.settled)),
            "reason" to if (position.escalated) QueueRules.reason(visit.category, position.waited) else null,
        ).also { item ->
            if (OrderView.status(order) != OrderView.UNASSIGNED) item["operationId"] = order?.operationId
            order?.hold?.let { item["blockedReason"] = it }
        }
    }

    private fun inCare(visit: Followed, records: QueueRecords): Map<String, Any?> {
        val triage = requireNotNull(visit.triageAt)
        val waited = QueueRules.waited(triage, requireNotNull(visit.startedAt))
        // A late start corrects the actual wait without erasing what the team saw earlier.
        val rose = records.escalations.firstOrNull { it.visitId == visit.visitId && waited > QueueRules.limit(visit.category) }
        return linkedMapOf(
            "visitId" to visit.visitId,
            "patientId" to visit.patientId,
            "startedAt" to HistoryView.wire(requireNotNull(visit.startedAt)),
            "triageAt" to HistoryView.wire(triage),
            "targetSeconds" to QueueRules.target(visit.category),
            "waitSeconds" to waited,
            "excessSeconds" to QueueRules.excess(visit.category, waited),
            "category" to QueueRules.effective(visit.category, rose != null),
            "originalCategory" to visit.category,
            "box" to visit.box,
            "conflict" to visit.conflict,
            "escalated" to (rose != null),
            "escalationReason" to if (rose != null) QueueRules.ESCALATION_CODE else null,
            "escalatedAt" to rose?.let { HistoryView.wire(it.at) },
        )
    }

    fun alerts(state: RunState, records: QueueRecords, mode: RunMode): Map<String, Any?> = linkedMapOf(
        "items" to (
            records.alerts.map {
                it.at to if (it.kind == AlertKind.OVERDUE) {
                    linkedMapOf("type" to it.kind.wire, "patientId" to it.patientId, "at" to HistoryView.wire(it.at))
                } else {
                    linkedMapOf("type" to it.kind.wire, "at" to HistoryView.wire(it.at))
                }
            } + OrderView.alerts(records.orders)
            ).sortedBy { it.first }.map { it.second },
        "runId" to state.runId,
        "revision" to state.revision,
        "serverTime" to state.confirmedAt.toString(),
        "simulatedAt" to HistoryView.wire(state.clock),
        "mode" to mode.wire,
    )

    fun history(state: RunState, events: List<StoredEvent>, records: QueueRecords): Map<String, Any?> {
        val visits = follow(events)
        val byVisit = visits.associateBy { it.visitId }
        val transitions = HistoryView.transitions(state.runId, events) + records.escalations.map {
            linkedMapOf(
                "runId" to state.runId,
                "visitId" to it.visitId,
                "sequence" to it.sequence,
                "at" to HistoryView.wire(it.at),
                "subject" to "visit",
                "fromState" to "C${it.from}",
                "toState" to "C${it.to}",
                "reason" to QueueRules.ESCALATION_CODE,
                // The visit id may already be as long as the identifiers of the contract, so the sequence names the rise.
                "correlationId" to "timer-${it.sequence}",
            )
        } + OrderView.transitions(state.runId, records.orders)
        val placed = events.flatMap { event ->
            HistoryView.items(listOf(event)).map { HistoryEntry(Place(event.receipt, Place.EVENT), event.at, it) }
        } + records.escalations.map {
            HistoryEntry(
                it.place, it.at,
                linkedMapOf(
                    "at" to HistoryView.wire(it.at), "kind" to "escalation", "patientId" to it.patientId,
                    "reason" to QueueRules.ESCALATION_CODE,
                ),
            )
        } + records.corrections.map {
            HistoryEntry(
                it.place, it.notedAt,
                linkedMapOf(
                    "at" to HistoryView.wire(it.notedAt), "kind" to "wait_correction", "patientId" to it.patientId,
                    "visitId" to it.visitId, "eventId" to it.eventId, "reason" to correction(byVisit[it.visitId]),
                ),
            )
        } + OrderView.activity(records.orders)
        val active = positions(visits, state.clock)
        return linkedMapOf(
            "runId" to state.runId,
            "revision" to state.revision,
            "serverTime" to state.confirmedAt.toString(),
            "simulatedAt" to HistoryView.wire(state.clock),
            "items" to placed.sorted().map { it.document },
            "transitions" to transitions.sortedBy { it["sequence"] as Long },
            "metrics" to linkedMapOf(
                "attempts" to records.orders.orders.sumOf { it.attempts },
                "retries" to records.orders.orders.sumOf { maxOf(0, it.attempts - 1) },
                "overdueVisits" to active.count { it.excess > 0 },
                "excessSeconds" to active.sumOf { it.excess }.let { if (it <= Int.MAX_VALUE) it.toInt() else it },
            ),
        )
    }

    /** Why the wait was corrected, with the wait the start left: the alert and the rise stay as they were detected. */
    private fun correction(visit: Followed?): String {
        val triage = visit?.triageAt ?: return CORRECTION
        val started = visit.startedAt ?: return CORRECTION
        return "$CORRECTION: wait ${QueueRules.waited(triage, started)} s"
    }

    private const val CORRECTION = "late_care_start"

    /**
     * The cut of a replay at [at]: the counts of the rows it holds, the identifiers of the rejected ones in order, the
     * queue read at that instant and the saturation alerts made until then.
     */
    fun snapshot(events: List<StoredEvent>, records: QueueRecords, at: Instant): Map<String, Any?> = linkedMapOf(
        "simulatedAt" to HistoryView.wire(at),
        "rows" to events.size,
        "accepted" to events.count { it.outcome == Outcome.ACCEPTED },
        "duplicates" to events.count { it.outcome == Outcome.DUPLICATE },
        "rejected" to events.count { it.outcome == Outcome.REJECTED },
        "rejectedIds" to events.filter { it.outcome == Outcome.REJECTED }.map { it.eventId },
        "queue" to positions(follow(events), at).map {
            linkedMapOf("patientId" to it.visit.patientId, "category" to it.effective, "escalated" to it.escalated)
        },
        "saturationAlerts" to records.alerts.filter { it.kind == AlertKind.SATURATION }.map { HistoryView.wire(it.at) },
    )
}
