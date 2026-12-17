package dev.urgencia.app

import java.time.Duration
import java.time.Instant

/**
 * The queue of one run while a write is applied. It follows the visits that wait for care, crosses their thresholds
 * in order and records what it finds: the alert of a visit over its target, the single rise of a visit over twice
 * its target and the saturation of C3.
 *
 * A live shift crosses every threshold between two instants at the instant it falls, so a clock that jumps hours
 * still dates each alert where it belongs. A replay has no clock of its own: it looks at the instants of the
 * admitted events only, and records whatever is due at the first one that follows.
 */
internal class QueueEngine(
    private val runId: String,
    private val store: QueueStore,
    private val live: Boolean,
    private var clock: Instant,
    last: Long,
    events: List<StoredEvent>,
    records: QueueRecords,
) : QueueSession {
    /** A visit as the queue follows it. */
    private class Tracked(val visitId: String, val patientId: String) {
        var triageAt: Instant? = null
        var category = 0
        var started = false
        var overdue = false
        var risen = false
        var corrected = false

        val waiting: Boolean get() = triageAt != null && !started
    }

    override var last: Long = last
        private set

    // Visits in the order they arrived, which is their ordinal.
    private val visits = LinkedHashMap<String, Tracked>()
    private var lastSaturation: Instant? = null
    private var receipt = 0L
    private var phase = Place.BEFORE
    private var advancing = false

    init {
        for (event in events) {
            val id = event.visitId ?: continue
            if (event.outcome != Outcome.ACCEPTED) continue
            when (event.kind) {
                EventKind.ARRIVAL -> visits[id] = Tracked(id, event.patientId)
                EventKind.TRIAGE -> visits[id]?.let {
                    it.triageAt = event.at
                    it.category = requireNotNull(event.category)
                }
                EventKind.CARE_START -> visits[id]?.started = true
                else -> {}
            }
        }
        for (alert in records.alerts) {
            if (alert.kind == AlertKind.SATURATION) lastSaturation = alert.at else visits[alert.visitId]?.overdue = true
        }
        records.escalations.forEach { visits[it.visitId]?.risen = true }
        records.corrections.forEach { visits[it.visitId]?.corrected = true }
    }

    override fun next(): Long = ++last

    override fun before(at: Instant, receipt: Long, phase: Int) {
        this.receipt = receipt
        this.phase = phase
        advancing = phase == Place.CLOCK
        if (live) {
            while (true) {
                val next = nextInstant(at) ?: break
                clock = next
                detect(next)
                saturate(next)
            }
        }
        if (at > clock) clock = at
        detect(clock)
    }

    override fun applied(event: StoredEvent) {
        phase = Place.EVENT
        val id = event.visitId ?: return
        when (event.kind) {
            EventKind.ARRIVAL -> visits[id] = Tracked(id, event.patientId)
            EventKind.TRIAGE -> visits[id]?.let {
                it.triageAt = event.at
                it.category = requireNotNull(event.category)
            }
            EventKind.CARE_START -> visits[id]?.let { start(it, event) }
            else -> {}
        }
    }

    override fun after() {
        phase = if (advancing) Place.CLOCK else Place.AFTER
        detect(clock)
        saturate(clock)
    }

    /** A start that turns out to be dated before a limit that was already crossed corrects the wait, once. */
    private fun start(visit: Tracked, event: StoredEvent) {
        val triage = visit.triageAt ?: return
        visit.started = true
        val waited = QueueRules.waited(triage, event.at)
        val inside = (visit.overdue && waited <= QueueRules.target(visit.category)) ||
            (visit.risen && waited <= QueueRules.limit(visit.category))
        if (inside && !visit.corrected) {
            visit.corrected = true
            store.add(runId, CorrectionRecord(visit.visitId, visit.patientId, event.eventId, clock, Place(receipt, Place.EVENT)))
        }
    }

    /** The first threshold or saturation repeat strictly between the clock and [limit]. */
    private fun nextInstant(limit: Instant): Instant? {
        val due = ArrayList<Instant>()
        for (visit in visits.values) {
            val triage = visit.triageAt
            if (triage == null || visit.started) continue
            if (!visit.overdue) due += QueueRules.overdueAt(triage, visit.category)
            if (!visit.risen && QueueRules.rises(visit.category)) due += QueueRules.riseAt(triage, visit.category)
        }
        lastSaturation?.let { due += it.plusSeconds(QueueRules.SATURATION_INTERVAL_SECONDS) }
        return due.filter { it > clock && it < limit }.minOrNull()
    }

    /** Records every threshold of a waiting visit that is due at [at], in order of arrival. */
    private fun detect(at: Instant) {
        for (visit in visits.values) {
            val triage = visit.triageAt
            if (triage == null || visit.started) continue
            if (!visit.overdue && QueueRules.overdueAt(triage, visit.category) <= at) {
                visit.overdue = true
                store.add(runId, AlertRecord(AlertKind.OVERDUE, at, visit.visitId, visit.patientId, Place(receipt, phase)))
            }
            if (!visit.risen && QueueRules.rises(visit.category) && QueueRules.riseAt(triage, visit.category) <= at) {
                visit.risen = true
                store.add(
                    runId,
                    EscalationRecord(
                        visit.visitId, visit.patientId, visit.category, visit.category - 1, at,
                        QueueRules.waited(triage, at), next(), Place(receipt, phase),
                    ),
                )
            }
        }
    }

    /** Alerts when five or more C3 wait, at most once every hour. */
    private fun saturate(at: Instant) {
        val previous = lastSaturation
        val enough = visits.values.count { it.waiting && QueueRules.effective(it.category, it.risen) == 3 } >= QueueRules.SATURATION_COUNT
        if (enough && (previous == null || Duration.between(previous, at).seconds >= QueueRules.SATURATION_INTERVAL_SECONDS)) {
            lastSaturation = at
            store.add(runId, AlertRecord(AlertKind.SATURATION, at, null, null, Place(receipt, phase)))
        }
    }
}
