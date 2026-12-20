package dev.urgencia.app

import java.security.MessageDigest
import java.time.Clock
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.HexFormat
import java.util.UUID
import org.slf4j.LoggerFactory
import tools.jackson.databind.json.JsonMapper

/**
 * The orders of a run: which visit gets the next one, what Asignaciones says about them and what a person decides.
 *
 * Everything that allows or stops a send is read after the lock of the run, in the transaction that stores the
 * decision. No call to Asignaciones happens inside a transaction: it asks back for the permission of the order, and
 * that answer needs the same lock.
 */
class OrderService(
    private val store: EventStore,
    private val queue: QueueRecorder,
    private val orders: OrderStore,
    private val assignments: AssignmentsGateway,
    private val clock: Clock,
    private val cases: CaseRecorder = CaseRecorder.NONE,
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val json = JsonMapper()

    /**
     * Orders a box for the first visit of the queue of the active run of [session]. The caller says which run and
     * revision it saw, so a tab that is behind orders nothing. The same request under the same [key] gets its first
     * answer back, whatever came later.
     */
    fun dispatch(session: String, key: String, expectedRunId: String, expectedRevision: Long): Reply {
        val digest = digest("dispatches", linkedMapOf("expectedRunId" to expectedRunId, "expectedRevision" to expectedRevision))
        return action(session, key, digest) { turn ->
            val run = turn.run
            val runId = turn.runId
            if (expectedRunId != runId || expectedRevision != run.revision.toLong()) return@action failure(409, "stale_dispatch")
            val records = queue.records(runId)
            if (records.orders.control.paused) return@action failure(409, "run_paused")
            if (records.orders.control.circuitOpen) return@action failure(409, "circuit_open")
            val events = store.events(runId, run.receipts)
            val visitId = QueueView.queue(run, events, records, RunMode.LIVE)["nextEligibleVisitId"] as String?
                ?: return@action failure(409, "no_eligible_visit")
            val patientId = events.first { it.visitId == visitId }.patientId
            val order = Order("op-" + UUID.randomUUID(), visitId, patientId)
            orders.add(runId, order)
            store.save(run.copy(revision = run.revision + 1, confirmedAt = turn.now))
            turn.kept(202, mapOf("operationId" to order.operationId))
        }
    }

    /** An order of the active run of [session]. A read stores nothing. */
    fun order(session: String, operationId: String): Reply = store.transaction {
        val active = store.activeRun(session) ?: return@transaction failure(401, "session_required")
        orders.order(active.runId, operationId)?.let { reply(200, it.document()) } ?: failure(404, "not_found")
    }

    /** One decision of a person about the active run of [session]. [action] is one of the contract. */
    fun control(session: String, key: String, action: String, operationId: String?, closureId: String?): Reply {
        val digest = digest("control", linkedMapOf("action" to action, "operationId" to operationId, "closureId" to closureId))
        return when (action) {
            "pause" -> action(session, key, digest) { turn -> settle(turn) { it.copy(paused = true) } }
            "resume" -> action(session, key, digest, work = ::resume)
            "outage" -> outage(session, key, digest)
            "restore" -> restore(session, key, digest)
            // It needs a guarantee that the key of the doubt will never get a box, and no bed system gives one.
            "reauthorize" -> action(session, key, digest) { failure(409, "closure_not_proven") }
            else -> reconcile(session, key, digest)
        }
    }

    /** Stores a change of the control, with a new revision only if something is different. */
    private fun settle(turn: Turn, change: (RunControl) -> RunControl): Reply {
        adjust(turn.run, turn.now, change)
        return turn.kept(200, mapOf("paused" to orders.control(turn.runId).paused))
    }

    private fun adjust(run: RunState, now: Instant, change: (RunControl) -> RunControl) {
        val before = orders.control(run.runId)
        val after = change(before)
        if (after == before) return
        orders.save(run.runId, after)
        store.save(run.copy(revision = run.revision + 1, confirmedAt = now))
    }

    /** Ends the pause. The held orders get the permission to go on only if the bed system is known to be available. */
    private fun resume(turn: Turn): Reply {
        val runId = turn.runId
        if (!orders.control(runId).circuitOpen) {
            orders.orders(runId).filter { it.hold != null && !it.granted }.forEach { orders.save(runId, it.copy(granted = true)) }
        }
        return settle(turn) { it.copy(paused = false) }
    }

    /**
     * The action `outage` on the run [expectedRunId] only, for the scenario that opened it: a caller whose session made
     * another run the active one in between gets `409 stale_dispatch`, read under the lock that fixes the run.
     */
    fun outageOf(session: String, key: String, expectedRunId: String): Reply =
        outage(session, key, digest("control", linkedMapOf("action" to "outage", "operationId" to null, "closureId" to null)), expectedRunId)

    /**
     * Takes the simulator of the run down until [restore]. A run already in an outage, or that the simulation took
     * offline, is already down: nothing is asked, and only the simulation brings it back.
     */
    private fun outage(session: String, key: String, digest: String, expectedRunId: String? = null): Reply =
        asking(session, key, digest, expectedRunId) { runId, control ->
            if (control.beforeOutage != null || control.mode == OFFLINE) {
                null
            } else {
                change(runId, OFFLINE) { it.copy(mode = OFFLINE, beforeOutage = it.mode) }
            }
        }

    /** Ends the simulated outage. It does not close the protection nor resume the run: both need their own proof. */
    private fun restore(session: String, key: String, digest: String): Reply = asking(session, key, digest) { runId, control ->
        control.beforeOutage?.let { mode -> change(runId, mode) { it.copy(mode = mode, beforeOutage = null) } }
    }

    private fun change(runId: String, mode: String, after: (RunControl) -> RunControl) = Question({ assignments.simulate(runId, mode) }, after)

    /** A change of the control that Asignaciones has to accept first. */
    private class Question(val ask: () -> GatewayAnswer?, val after: (RunControl) -> RunControl)

    private fun asking(
        session: String,
        key: String,
        digest: String,
        expectedRunId: String? = null,
        question: (String, RunControl) -> Question?,
    ): Reply {
        var asked: Question? = null
        var asking: RunRef? = null
        val known = attempt(session, key, digest) { turn ->
            if (expectedRunId != null && expectedRunId != turn.runId) return@attempt failure(409, "stale_dispatch")
            asking = turn.ref
            asked = question(turn.runId, orders.control(turn.runId))
            if (asked == null) settle(turn) { it } else null
        }
        if (known != null) return known
        val pending = requireNotNull(asked)
        val answer = pending.ask()
        if (answer?.status != 200) return refused(answer)
        return action(session, key, digest, asking) { turn -> settle(turn, pending.after) }
    }

    /**
     * Changes the simulator in this run. The mode that closes a key for good is always refused: nothing can do it.
     * A caller that names the run it means in [expectedRunId] gets `409 stale_dispatch` when the active run is another
     * one, read under the same lock that fixes the run the mode is for, so the mode never reaches the run of another page.
     */
    fun simulate(session: String, key: String, mode: String, operationId: String?, expectedRunId: String? = null): Reply {
        val digest = digest("simulation", linkedMapOf("mode" to mode, "operationId" to operationId))
        var asking: RunRef? = null
        val known = attempt(session, key, digest) { turn ->
            asking = turn.ref
            when {
                mode == CLOSED -> failure(409, "closure_unavailable")
                expectedRunId != null && expectedRunId != turn.runId -> failure(409, "stale_dispatch")
                else -> null
            }
        }
        if (known != null) return known
        val run = requireNotNull(asking)
        val answer = assignments.simulate(run.runId, mode)
        if (answer?.status != 200) return refused(answer)
        return action(session, key, digest, run) { turn ->
            adjust(turn.run, turn.now) { it.copy(mode = mode, beforeOutage = null) }
            turn.kept(200, mapOf("mode" to mode))
        }
    }

    /**
     * Asks what the bed system holds, for the doubt that has waited longest. With the protection open this is its
     * probe, and Asignaciones decides whether it is due. Nothing is sent again and nobody is resumed.
     */
    private fun reconcile(session: String, key: String, digest: String): Reply {
        var chosen: Order? = null
        var asking: RunRef? = null
        val known = attempt(session, key, digest) { turn ->
            val runId = turn.runId
            asking = turn.ref
            val all = orders.orders(runId).filter { it.version > 0 }
            chosen = all.filter { it.uncertain }.minByOrNull { it.checks } ?: all.lastOrNull().takeIf { orders.control(runId).circuitOpen }
            val order = chosen
            if (order == null) {
                settle(turn) { it }
            } else {
                orders.save(runId, order.copy(checks = order.checks + 1))
                null
            }
        }
        if (known != null) return known
        val run = requireNotNull(asking)
        val operationId = requireNotNull(chosen).operationId
        val answer = assignments.reconcile(run.runId, operationId)
        val code = answer?.fields?.get("code")
        return when {
            answer?.status == 200 -> action(session, key, digest, run) { turn -> reconciled(turn, operationId, answer.fields) }
            // Both belong to this action: another probe needs another key, so a repeated request never sends a second one.
            code == "probe_not_due" && answer.fields["retryAfterSeconds"] in 1..30 -> action(session, key, digest, run) { turn ->
                turn.kept(409, linkedMapOf("code" to code, "retryAfterSeconds" to answer.fields["retryAfterSeconds"]))
            }
            code == "probe_failed" -> action(session, key, digest, run) { turn ->
                turn.kept(503, linkedMapOf("code" to code, "probePerformed" to true, "operationId" to operationId))
            }
            else -> refused(answer)
        }
    }

    private fun reconciled(turn: Turn, operationId: String, fields: Map<String, Any?>): Reply {
        val probed = fields["probePerformed"] == true
        val result = OrderResult.of(fields - setOf("operationId", "probePerformed"))
            ?.takeIf { fields["operationId"] == operationId } ?: return failure(503, "assignments_unavailable")
        apply(turn.run, turn.now, operationId, result)?.let { log.warn("reconciliation_not_applied {}", it) }
        val answer = linkedMapOf<String, Any?>("paused" to orders.control(turn.runId).paused)
        if (probed) answer += linkedMapOf("operationId" to operationId, "probePerformed" to true)
        return turn.kept(200, answer)
    }

    /** Whether Asignaciones may send this order now. */
    fun eligibility(runId: String, operationId: String): Reply = store.transaction {
        if (orders.order(runId, operationId) == null) return@transaction failure(404, "not_found")
        val run = store.lock(runId, now())
        val order = requireNotNull(orders.order(runId, operationId))
        val alive = order.open && board(run).waits(order.visitId)
        val blocked = when {
            !alive -> null
            orders.control(runId).paused -> "manual_pause"
            order.granted -> null
            else -> order.hold
        }
        val answer = linkedMapOf<String, Any?>(
            "runId" to runId, "visitId" to order.visitId, "operationId" to operationId, "patientId" to order.patientId,
            "eligible" to (alive && blocked == null),
        )
        blocked?.let { answer["blockedReason"] = it }
        reply(200, answer)
    }

    /** Takes one result of Asignaciones. Its repetition and any older one change nothing. */
    fun result(operationId: String, fields: Map<String, Any?>): Reply {
        // A closure of the key would let the visit ask again, and nobody can guarantee it. The doubt stays.
        if (fields["resolution"] == CLOSED) return failure(409, "result_conflict")
        val runId = fields["runId"]
        val visitId = fields["visitId"]
        val result = OrderResult.of(fields - setOf("runId", "visitId"))
        if (result == null || !OrderResult.identifier(runId) || !OrderResult.identifier(visitId)) return failure(422, "invalid_request")
        return store.transaction {
            val known = orders.order(runId as String, operationId) ?: return@transaction failure(404, "not_found")
            if (known.visitId != visitId) return@transaction failure(409, "identity_mismatch")
            val now = now()
            apply(store.lock(runId, now), now, operationId, result)?.let { code -> failure(409, code) } ?: Reply(204, "")
        }
    }

    /** Applies what Asignaciones said, after the lock of the run. Returns the code of the refusal, or null. */
    private fun apply(run: RunState, now: Instant, operationId: String, result: OrderResult): String? {
        val runId = run.runId
        val order = requireNotNull(orders.order(runId, operationId))
        val control = orders.control(runId)
        val circuit = result.circuit
        if (circuit != null && circuit.revision == control.circuitRevision && circuit.open != control.circuitOpen) return "circuit_conflict"
        val newer = result.version > order.version
        val fits = if (newer) result.follows(order) && free(runId, order, result) else result.version < order.version || result.repeats(order)
        if (!fits) return "result_conflict"
        val changes = circuit != null && circuit.revision > control.circuitRevision
        if (changes) protect(runId, control, requireNotNull(circuit))
        val numbers = Numbers(run)
        if (newer) advance(ledger(run, numbers), board(run), requireNotNull(orders.order(runId, operationId)), result)
        if (newer || changes) {
            val updated = run.copy(revision = run.revision + 1, confirmedAt = now, sequence = numbers.last)
            store.save(updated)
            if (newer && result.status in setOf(OrderStatus.RESERVED, OrderStatus.PENDING)) cases.capture(updated, store, queue)
        }
        return null
    }

    /** A protection that opens again takes back the permissions given before it: each hold needs a later resume. */
    private fun protect(runId: String, control: RunControl, circuit: Circuit) {
        orders.save(runId, control.copy(circuitOpen = circuit.open, circuitRevision = circuit.revision))
        if (!circuit.open || control.circuitOpen) return
        orders.orders(runId).filter { it.hold != null && it.granted }.forEach { orders.save(runId, it.copy(granted = false)) }
    }

    /** A box has one live reservation here too, whatever the other service says. */
    private fun free(runId: String, order: Order, result: OrderResult): Boolean =
        result.box == null || orders.orders(runId).none { it.operationId != order.operationId && it.holds && it.box == result.box }

    private fun advance(ledger: OrderLedger, board: Board, order: Order, result: OrderResult) {
        val correlation = "${order.operationId}-v${result.version}"
        val started = if (order.version > 0) {
            order
        } else {
            ledger.move(order, order.copy(status = OrderStatus.PROCESSING, version = result.version), "acknowledged", correlation)
        }
        for (attempt in order.attempts + 1..result.attempts) ledger.note(ActivityKind.ATTEMPT, order, attempt = attempt)
        var current = ledger.move(started, result.applied(started), result.resolution.wire, correlation)
        val waits = board.waits(order.visitId)
        when {
            current.status == OrderStatus.RESERVED && current.release == Release.NONE -> {
                current = ledger.close(current, "confirmed")
                val box = requireNotNull(current.box)
                val place = board.boxOf(order.visitId)
                if (board.left(order.visitId) || (place != null && place != box)) {
                    orders.save(ledger.runId, current.copy(release = Release.WANTED))
                } else if (!current.conflict && order.status != OrderStatus.RESERVED) {
                    board.others(box, order.visitId).forEach { current = ledger.conflict(current, it, correlation) }
                }
            }
            // A plain lack of capacity is not a doubt: the visit can ask again and nobody has to look.
            current.status == OrderStatus.PENDING && waits && (current.uncertain || current.resolution == OrderResolution.PERMANENT_ERROR) ->
                ledger.alert(current)
        }
    }

    /** Tells Asignaciones what it still has to know about one order. Returns whether there is nothing left to say. */
    fun tell(runId: String, operationId: String): Boolean {
        val order = store.transaction { orders.order(runId, operationId) } ?: return true
        if (order.status == OrderStatus.TRANSPORT_PENDING) {
            val answer = assignments.request(runId, order) ?: return false
            if (answer.status in REFUSALS) return refused(runId, operationId, answer) { it.status == OrderStatus.TRANSPORT_PENDING }
            val result = answer.takeIf { it.status == 202 && it.fields["operationId"] == operationId }
                ?.let { OrderResult.of(it.fields - "operationId") } ?: return false
            val refusal = store.transaction {
                val now = now()
                apply(store.lock(runId, now), now, operationId, result)
            }
            return refusal == null
        }
        if (order.release != Release.WANTED) return true
        val released = assignments.release(runId, order) ?: return false
        if (released.status in REFUSALS) return refused(runId, operationId, released) { it.release == Release.WANTED }
        if (released.status != 204) return false
        store.transaction {
            val now = now()
            val run = store.lock(runId, now)
            val current = requireNotNull(orders.order(runId, operationId))
            val numbers = Numbers(run)
            ledger(run, numbers).move(current, current.copy(release = Release.DONE), "released", "$operationId-release")
            if (numbers.last != run.sequence) store.save(run.copy(revision = run.revision + 1, confirmedAt = now, sequence = numbers.last))
        }
        return true
    }

    /**
     * Asignaciones refused for good the step the order waits for: the same request would get the same answer. The order
     * keeps its state and leaves the delivery, so it does not hold a place in it, until something changes it.
     */
    private fun refused(runId: String, operationId: String, answer: GatewayAnswer, waiting: (Order) -> Boolean): Boolean {
        val code = (answer.fields["code"] as? String)?.takeIf { OrderResult.identifier(it) } ?: "refused"
        store.transaction {
            store.lock(runId, now())
            orders.order(runId, operationId)?.takeIf(waiting)?.let { orders.refuse(runId, operationId, code) }
        }
        log.warn("order_refused {} {}", answer.status, code)
        return true
    }

    // What the actions share

    /**
     * One action of a session on the run it applies to, after the lock of both, with what its answer is stored under.
     * Reading [run] and [now] after the locks keeps the revision it writes from being dated before the one of a request
     * that held them.
     */
    private inner class Turn(
        private val session: String,
        private val key: String,
        private val digest: String,
        val ref: RunRef,
        val run: RunState,
        val now: Instant,
    ) {
        val runId: String get() = ref.runId

        /** Stores the answer under the key of the action, with the revision of its run after it, and returns it. */
        fun kept(status: Int, document: Map<String, Any?>): Reply = reply(status, document).also {
            store.record(session, key, ref, store.run(runId, now).revision, StoredReply(digest, it.status, it.body))
        }
    }

    /** Runs one action of a person on the active run of [session], unless its [key] already has an answer. */
    private fun action(session: String, key: String, digest: String, asked: RunRef? = null, work: (Turn) -> Reply): Reply =
        requireNotNull(attempt(session, key, digest, asked, work))

    /**
     * The same for an action that may have to ask Asignaciones first. Then its work returns null, and the step that
     * stores the answer passes the run that was [asked] about: the answer belongs to that run even if the session has
     * moved to another one meanwhile. The key is looked up before the run, so a retry is answered from its record
     * whichever run is active now, and a key the session used for anything else is refused.
     */
    private fun attempt(session: String, key: String, digest: String, asked: RunRef? = null, work: (Turn) -> Reply?): Reply? =
        store.transaction {
            if (!store.lockSession(session)) return@transaction failure(401, "session_required")
            val now = now()
            val earlier = store.action(session, key)
            if (earlier != null) {
                return@transaction if (earlier.digest == digest) Reply(earlier.status, earlier.body) else failure(409, "idempotency_conflict")
            }
            val ref = asked ?: store.activeRun(session) ?: return@transaction failure(401, "session_required")
            val run = store.lock(ref.runId, now)
            // Read under the lock: a file that was being imported into the run has committed by now.
            if (queue.mode(ref.runId) == RunMode.REPLAY) return@transaction failure(409, "replay_read_only")
            work(Turn(session, key, digest, ref, run, now))
        }

    /** The numbers of the transitions that a decision adds to its run. */
    private class Numbers(run: RunState) {
        var last: Long = run.sequence
            private set

        fun next(): Long = ++last
    }

    private fun ledger(run: RunState, numbers: Numbers) =
        OrderLedger(run.runId, orders, run.clock, Place(run.receipts, Place.CLOCK), numbers::next)

    private fun board(run: RunState) = Board(store.events(run.runId, run.receipts))

    /** Only the refusals the contract gives to these actions are passed on. Any other answer says nothing. */
    private fun refused(answer: GatewayAnswer?): Reply {
        val code = answer?.fields?.get("code")
        val known = answer != null && answer.status in setOf(409, 503) && OrderResult.identifier(code) && code !in setOf("probe_not_due", "probe_failed")
        return if (known) failure(answer.status, code as String) else failure(503, "assignments_unavailable")
    }

    private companion object {
        /** A key that can never get a box. The contract has it for a bed system that can guarantee it. */
        const val CLOSED = "sealed_absent"

        /** The mode of a simulated outage. */
        const val OFFLINE = "offline"

        /** Answers about the request itself, which never changes: repeating it would get the same answer. */
        val REFUSALS = setOf(400, 409, 413, 415, 422)
    }

    private fun now(): Instant = clock.instant().truncatedTo(ChronoUnit.MICROS)

    private fun reply(status: Int, document: Map<String, Any?>) = Reply(status, json.writeValueAsString(document))

    private fun failure(status: Int, code: String) = reply(status, mapOf("code" to code))

    private fun digest(route: String, request: Map<String, Any?>): String = HexFormat.of().formatHex(
        MessageDigest.getInstance("SHA-256").digest("POST /api/v1/$route ${json.writeValueAsString(request)}".toByteArray()),
    )
}
