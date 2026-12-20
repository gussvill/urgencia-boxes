package dev.urgencia.assignments

import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import tools.jackson.databind.json.JsonMapper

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

/** The protection of the run opened during an ordinary reading, which is dropped. No probe is running. */
data object CircuitOpen : Reconciliation

/**
 * Takes each order from its admission to a box, or to a pending state that a person can resolve.
 *
 * Nothing is decided on what was read before the lock of the run: each transaction takes the lock, reads the
 * operation and the protection again, decides and stores the decision with the result to deliver. The calls to the
 * other two systems happen outside every transaction. A consumed attempt is stored before its send, so a stop can
 * waste budget but never repeat it.
 */
class Assignments(
    private val store: AssignmentStore,
    private val beds: Beds,
    private val urgency: Urgency,
    private val breaker: CircuitBreaker,
    private val clock: Clock,
) {
    private val json = JsonMapper()

    /** Registers an order that Urgencia recognises with the same four identifiers. Nothing is sent here. */
    fun admit(identity: Identity): Admission {
        find(identity.key)?.let { return known(it, identity) }
        val verified = when (val answer = urgency.eligibility(identity.key)) {
            Unreachable -> return Unverified
            UnknownOperation -> return Conflict("unknown_operation")
            is Known -> answer
        }
        if (verified.identity != identity) return Conflict("identity_mismatch")
        return store.transaction {
            val circuit = store.lock(identity.runId)
            store.find(identity.key)?.let { return@transaction known(it, identity) }
            val fresh = Operation(identity, now())
            val operation = when {
                !verified.eligible && verified.blocked == null -> fresh.copy(status = Status.CANCELLED, resolution = Resolution.CANCELLED)
                !breaker.permits(circuit) -> fresh.copy(hold = Hold.CIRCUIT_OPEN)
                else -> fresh.copy(hold = verified.blocked)
            }
            store.add(operation)
            notify(circuit, operation)
            Admitted(operation)
        }
    }

    private fun known(operation: Operation, identity: Identity): Admission =
        if (operation.identity == identity) Admitted(operation) else Conflict("identity_mismatch")

    fun find(key: Key): Operation? = store.transaction { store.find(key) }

    /**
     * Does the next piece of work of an operation: delivers its results in order and then takes one step. Returns
     * whether there may be more to do at once; otherwise the operation rests until its next moment or for good.
     */
    fun step(key: Key): Boolean {
        val operation = claim(key) ?: return false
        if (!deliverAll(operation)) return rest(operation)
        return when {
            operation.status != Status.PROCESSING -> release(operation)
            // The attempt was consumed by a process that stopped: whether it was sent, or answered, is not known.
            operation.inFlight -> resolve(operation, null)
            operation.verify && operation.hold == null && permitted(operation) -> verify(operation)
            else -> proceed(operation)
        }
    }

    private fun claim(key: Key): Operation? = store.transaction {
        store.lock(key.runId)
        val found = store.find(key)
        val now = now()
        val due = found != null && found.nextAt <= now && (found.leaseUntil == null || found.leaseUntil <= now) &&
            (found.status == Status.PROCESSING || store.nextNotice(key) != null)
        if (due) found.copy(epoch = found.epoch + 1, leaseUntil = now + LEASE).also(store::save) else null
    }

    private fun deliverAll(operation: Operation): Boolean {
        while (true) {
            val notice = store.transaction { store.nextNotice(operation.key) } ?: return true
            // A refusal is final: Urgencia does not know the order any more, or already has another version of it.
            if (urgency.deliver(notice) == Command.UNAVAILABLE) return false
            store.transaction {
                store.lock(operation.identity.runId)
                store.delivered(notice.key, notice.version, now())
            }
        }
    }

    private fun proceed(operation: Operation): Boolean = when (val answer = urgency.eligibility(operation.key)) {
        Unreachable -> rest(operation)
        UnknownOperation -> stop(operation)
        is Known -> when {
            answer.identity != operation.identity -> stop(operation)
            answer.eligible -> if (operation.hold == null) send(operation) else lift(operation)
            answer.blocked == null -> stop(operation)
            operation.hold == null -> decide(operation) { circuit, current -> publish(circuit, current.copy(hold = answer.blocked)) }
            else -> rest(operation)
        }
    }

    /** A resume that came after the hold lets the order go on, if the protection of the run agrees. */
    private fun lift(operation: Operation): Boolean {
        var lifted = true
        decide(operation) { circuit, current ->
            when {
                breaker.permits(circuit) -> publish(circuit, current.copy(hold = null, verify = current.doubt))
                current.hold != Hold.CIRCUIT_OPEN -> publish(circuit, current.copy(hold = Hold.CIRCUIT_OPEN))
                else -> lifted = false
            }
        }
        return if (lifted) true else rest(operation)
    }

    private fun send(operation: Operation): Boolean {
        val sending = store.transaction {
            val circuit = store.lock(operation.identity.runId)
            val current = mine(operation) ?: return@transaction null
            if (!breaker.permits(circuit)) {
                publish(circuit, current.copy(hold = Hold.CIRCUIT_OPEN))
                return@transaction null
            }
            val ordinal = current.attempts + 1
            store.consume(current.key, ordinal, now())
            publish(circuit, current.copy(attempts = ordinal, inFlight = true), now() + LEASE)
        } ?: return true
        return resolve(sending, beds.assign(sending.identity))
    }

    /** Records how the last attempt ended. Without an [answer] the process that made it stopped. */
    private fun resolve(operation: Operation, answer: Answer?): Boolean = store.transaction {
        val circuit = store.lock(operation.identity.runId)
        val current = store.find(operation.key) ?: return@transaction false
        val mine = current.epoch == operation.epoch && current.inFlight
        val box = (answer as? Assigned)?.box?.takeIf { current.open && free(current, it) }
        if (mine) store.end(current.key, current.attempts, ending(answer), now())
        when {
            // The answer names this key, so it confirms the order even if another worker has gone on with it.
            box != null -> confirm(replace(circuit, breaker.answered(circuit)), current, box)
            !mine -> return@transaction false
            answer is NoCapacity -> settle(circuit, current, Resolution.NO_CAPACITY, null)
            answer is Rejected -> settle(circuit, current, Resolution.PERMANENT_ERROR, answer.code)
            else -> failed(circuit, current, doubtful = answer != Failed)
        }
        true
    }

    /** The bed system answered that it made no reservation now. That says nothing about an earlier doubt. */
    private fun settle(circuit: Circuit, current: Operation, resolution: Resolution, code: String?) {
        val answered = replace(circuit, breaker.answered(circuit))
        val ended = current.copy(status = Status.PENDING, inFlight = false, verify = false)
        publish(answered, if (current.doubt) ended.copy(resolution = Resolution.UNCERTAIN) else ended.copy(resolution = resolution, errorCode = code))
    }

    private fun failed(circuit: Circuit, current: Operation, doubtful: Boolean) {
        val doubt = current.doubt || doubtful
        val next = current.copy(inFlight = false, doubt = doubt, verify = doubt, leaseUntil = null, nextAt = now())
        when {
            current.attempts == Budget.SENDS -> exhausted(circuit, next)
            doubt != current.doubt -> publish(circuit, next.copy(resolution = Resolution.UNCERTAIN))
            else -> store.save(next)
        }
    }

    private fun exhausted(circuit: Circuit, current: Operation) {
        publish(
            replace(circuit, breaker.exhausted(circuit)),
            current.copy(status = Status.PENDING, resolution = Resolution.UNCERTAIN, doubt = true, verify = false),
        )
    }

    /** Unreadable state never permits a resend. Bound the wait separately from delivery backoff and the send budget. */
    private fun verify(operation: Operation): Boolean {
        val reading = beds.read(operation.key)
        return if (reading == Unreadable && operation.failedReads + 1 < MAX_FAILED_READS) {
            unlease(operation) {
                it.copy(nextAt = now() + WAITS[it.failedReads], failedReads = it.failedReads + 1)
            }
        } else {
            decide(operation) { circuit, current ->
                if (reading == Unreadable) {
                    exhausted(circuit, current)
                } else {
                    store.save(current.copy(verify = false, failedReads = 0, leaseUntil = null, nextAt = now()))
                    apply(circuit, reading, current.key)
                }
            }
        }
    }

    /** The order has no sense any more. It is cancelled, or stays pending if it may have reserved a box. */
    private fun stop(operation: Operation): Boolean = decide(operation) { circuit, current ->
        val stopped = current.copy(hold = null, verify = false)
        publish(
            circuit,
            if (current.doubt) {
                stopped.copy(status = Status.PENDING, resolution = Resolution.UNCERTAIN)
            } else {
                stopped.copy(status = Status.CANCELLED, resolution = Resolution.CANCELLED)
            },
        )
    }

    /**
     * Asks the bed system what it holds, without sending anything. With the protection open the question is its probe:
     * one for the run, after the wait, and its answer decides whether the protection closes.
     */
    fun reconcile(key: Key): Reconciliation {
        val token = UUID.randomUUID().toString()
        val refused = store.transaction {
            // A key that does not exist takes no lock, so it creates no protection for a run without orders.
            store.find(key) ?: return@transaction Missing
            val circuit = store.lock(key.runId)
            val found = store.find(key) ?: return@transaction Missing
            if (breaker.permits(circuit)) return@transaction if (found.uncertain) null else Reconciled(found, false)
            when (val claim = breaker.claim(circuit, token)) {
                is NotDue -> TooSoon(claim.seconds)
                Probing -> ProbeRunning
                is Granted -> null.also { store.save(claim.circuit) }
            }
        }
        if (refused != null) return refused
        val reading = beds.read(key)
        val concluded = store.transaction { conclude(store.lock(key.runId), token, reading, key) }
        // The probe closed the protection. Urgencia hears it before the answer, because a resume can follow the answer
        // at once and has to find the protection closed. A worker that delivers the same version again changes nothing.
        if (concluded is Reconciled && concluded.probed) deliverAll(concluded.operation)
        return concluded
    }

    private fun conclude(circuit: Circuit, token: String, reading: Reading, key: Key): Reconciliation {
        val probing = circuit.probe == token
        if (!probing) {
            // The protection opened during an ordinary reading, or this probe lost its place: only a probe reads now.
            if (!breaker.permits(circuit)) return if (circuit.probeUntil?.let { it > now() } == true) ProbeRunning else CircuitOpen
            if (reading == Unreadable) return NoReading
            apply(circuit, reading, key)
            return Reconciled(requireNotNull(store.find(key)), false)
        }
        val probed = replace(circuit, breaker.probed(circuit, reading != Unreadable))
        if (reading == Unreadable) return ProbeLost
        val before = requireNotNull(store.find(key)).version
        apply(probed, reading, key)
        val after = requireNotNull(store.find(key))
        // Urgencia learns that the protection closed with a result of this operation, even if nothing else changed.
        return Reconciled(if (after.version == before) publish(probed, after, after.leaseUntil) else after, true)
    }

    /** Frees the box of its holder. Null when the operation does not exist. */
    fun release(key: Key, visitId: String, box: String): Command? {
        val operation = find(key) ?: return null
        if (operation.status != Status.RESERVED || operation.identity.visitId != visitId || operation.box != box) return Command.REFUSED
        if (operation.releasedAt != null) return Command.DONE
        val answer = beds.release(operation.identity, box)
        if (answer == Command.DONE) {
            store.transaction {
                store.lock(key.runId)
                store.save(requireNotNull(store.find(key)).copy(releasedAt = now()))
            }
        }
        return answer
    }

    /** Changes the simulator in one run. */
    fun simulate(runId: String, mode: Mode): Command {
        val answer = beds.simulate(runId, mode)
        if (answer == Command.DONE) store.transaction { store.save(store.lock(runId).copy(mode = mode)) }
        return answer
    }

    /** Only a holder ends a doubt. A key without a reservation may still get one, so its order stays uncertain. */
    private fun apply(circuit: Circuit, reading: Reading, key: Key) {
        val all = store.operations(key.runId)
        when (reading) {
            is Listed -> all.filter { it.uncertain }.forEach { operation ->
                holder(operation, all, reading.entries)?.let { confirm(circuit, operation, it) }
            }
            is Found -> all.find { it.key == key && it.uncertain && free(it, reading.box) }?.let { confirm(circuit, it, reading.box) }
            NotFound, Unreadable -> {}
        }
    }

    /**
     * The box the list gives to this operation, if it can only be this one. The list names people and not keys, so
     * any other order of the same person that may explain the box leaves the doubt as it was.
     */
    private fun holder(operation: Operation, all: List<Operation>, entries: List<Entry>): String? {
        val box = entries.singleOrNull { it.patientId == operation.identity.patientId }?.box ?: return null
        val others = all.filter { it.key != operation.key && it.identity.patientId == operation.identity.patientId }
        val ambiguous = others.any { it.holds || it.doubt || it.inFlight || it.box == box } || entries.count { it.box == box } > 1
        return box.takeIf { !ambiguous && free(operation, it) }
    }

    private fun free(operation: Operation, box: String): Boolean =
        store.operations(operation.identity.runId).none { it.key != operation.key && it.holds && it.box == box }

    private fun confirm(circuit: Circuit, operation: Operation, box: String) {
        publish(
            circuit,
            operation.copy(
                status = Status.RESERVED, resolution = Resolution.CONFIRMED, box = box, hold = null, inFlight = false,
                doubt = false, verify = false,
            ),
        )
    }

    /** The operation as it is now, if the worker that took it still has it. */
    private fun mine(operation: Operation): Operation? =
        store.find(operation.key)?.takeIf { it.epoch == operation.epoch && it.status == Status.PROCESSING && !it.inFlight }

    private fun decide(operation: Operation, work: (Circuit, Operation) -> Unit): Boolean = store.transaction {
        val circuit = store.lock(operation.identity.runId)
        mine(operation)?.let { work(circuit, it) }
        true
    }

    private fun permitted(operation: Operation): Boolean = store.transaction { breaker.permits(store.lock(operation.identity.runId)) }

    /** Stores a change that Urgencia has to know, as a new version with its result. */
    private fun publish(circuit: Circuit, changed: Operation, leaseUntil: Instant? = null): Operation {
        val next = changed.copy(version = changed.version + 1, leaseUntil = leaseUntil, nextAt = now(), waits = 0)
        store.save(next)
        notify(circuit, next)
        return next
    }

    private fun notify(circuit: Circuit, operation: Operation) {
        val body = linkedMapOf<String, Any?>("runId" to operation.identity.runId, "visitId" to operation.identity.visitId)
        body += operation.state()
        if (circuit.revision > 0) body += mapOf("circuitOpen" to circuit.open, "circuitRevision" to circuit.revision)
        store.add(Notice(operation.key, operation.version, json.writeValueAsString(body)))
    }

    private fun replace(before: Circuit, after: Circuit): Circuit = after.also { if (it != before) store.save(it) }

    /** Leaves the operation for later, a little longer each time. */
    private fun rest(operation: Operation): Boolean = unlease(operation) {
        it.copy(nextAt = now() + WAITS[minOf(it.waits, WAITS.lastIndex)], waits = it.waits + 1)
    }

    /** Nothing more to do: the results are delivered and the operation is not processing any more. */
    private fun release(operation: Operation): Boolean = unlease(operation) { it.copy(waits = 0) }

    private fun unlease(operation: Operation, change: (Operation) -> Operation): Boolean = store.transaction {
        store.lock(operation.identity.runId)
        store.find(operation.key)?.takeIf { it.epoch == operation.epoch }?.let { store.save(change(it).copy(leaseUntil = null)) }
        false
    }

    private fun ending(answer: Answer?): Ending = when (answer) {
        is Assigned -> Ending.ASSIGNED
        NoCapacity -> Ending.NO_CAPACITY
        is Rejected -> Ending.REJECTED
        Failed -> Ending.FAILED
        Expired -> Ending.EXPIRED
        null -> Ending.INTERRUPTED
    }

    /** Nothing has confirmed or closed this order yet, so a valid answer for its key can still do it. */
    private val Operation.open: Boolean
        get() = status == Status.PROCESSING || (status == Status.PENDING && resolution == Resolution.UNCERTAIN)

    private val Operation.uncertain: Boolean get() = doubt && !inFlight

    private fun now(): Instant = clock.instant().truncatedTo(ChronoUnit.MICROS)

    private companion object {
        /** Longer than the calls between two transactions of one worker. After it another worker takes the operation. */
        val LEASE: Duration = Duration.ofSeconds(15)
        const val MAX_FAILED_READS = 3
        val WAITS: List<Duration> = listOf(250L, 500L, 1_000L, 2_000L, 5_000L).map(Duration::ofMillis)
    }
}
