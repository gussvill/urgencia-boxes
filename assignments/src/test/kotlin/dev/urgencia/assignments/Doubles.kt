package dev.urgencia.assignments

import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock
import java.util.function.LongSupplier
import kotlin.concurrent.withLock
import tools.jackson.databind.json.JsonMapper

/** Real time under the control of the test: the wall clock and the monotonic ticker move together unless asked. */
class TestTime(@Volatile var now: Instant = Instant.parse("2026-12-17T12:00:00Z")) : Clock(), LongSupplier {
    @Volatile
    private var nanos = 0L

    override fun getZone(): ZoneId = ZoneOffset.UTC

    override fun withZone(zone: ZoneId): Clock = this

    override fun instant(): Instant = now

    override fun getAsLong(): Long = nanos

    fun pass(time: Duration) {
        now += time
        nanos += time.toNanos()
    }

    /** Someone changes the date of the computer. */
    fun jump(time: Duration) {
        now += time
    }
}

/** A stop of the process in the middle of its work. It is an Error so that no code of the service can recover from it. */
class Crash : Error("the process stopped")

/** Storage in memory with the guarantees the port asks for: one writer at a time, and a failure undoes everything. */
class MemoryAssignmentStore : AssignmentStore {
    private class Attempt(val key: Key, val ordinal: Int, val ending: Ending?)

    private data class Tables(
        val circuits: Map<String, Circuit> = emptyMap(),
        val operations: Map<Key, Operation> = emptyMap(),
        val attempts: List<Attempt> = emptyList(),
        val notices: List<Notice> = emptyList(),
        val delivered: Set<Pair<Key, Int>> = emptySet(),
    )

    private val lock = ReentrantLock()
    private var tables = Tables()

    override fun <T> transaction(work: () -> T): T = lock.withLock {
        val before = tables
        try {
            work()
        } catch (failure: Throwable) {
            tables = before
            throw failure
        }
    }

    override fun lock(runId: String): Circuit = tables.circuits[runId] ?: Circuit(runId).also(::save)

    override fun save(circuit: Circuit) {
        tables = tables.copy(circuits = tables.circuits + (circuit.runId to circuit))
    }

    override fun find(key: Key): Operation? = tables.operations[key]

    override fun operations(runId: String): List<Operation> = tables.operations.values.filter { it.identity.runId == runId }

    override fun add(operation: Operation) {
        check(operation.key !in tables.operations) { "repeated operation" }
        save(operation)
    }

    override fun save(operation: Operation) {
        val others = tables.operations.values.filter { it.key != operation.key && it.identity.runId == operation.identity.runId }
        check(!operation.holds || others.none { it.holds && it.box == operation.box }) { "a second holder of the box" }
        tables = tables.copy(operations = tables.operations + (operation.key to operation))
    }

    override fun consume(key: Key, ordinal: Int, at: Instant) {
        check(tables.attempts.none { it.key == key && it.ordinal == ordinal } && ordinal in 1..Budget.SENDS) { "repeated attempt" }
        tables = tables.copy(attempts = tables.attempts + Attempt(key, ordinal, null))
    }

    override fun end(key: Key, ordinal: Int, ending: Ending, at: Instant) {
        tables = tables.copy(attempts = tables.attempts.map { if (it.key == key && it.ordinal == ordinal) Attempt(key, ordinal, ending) else it })
    }

    override fun attempts(key: Key): List<Ending?> = tables.attempts.filter { it.key == key }.sortedBy { it.ordinal }.map { it.ending }

    override fun add(notice: Notice) {
        check(tables.notices.none { it.key == notice.key && it.version == notice.version }) { "repeated version" }
        tables = tables.copy(notices = tables.notices + notice)
    }

    override fun nextNotice(key: Key): Notice? =
        tables.notices.filter { it.key == key && (key to it.version) !in tables.delivered }.minByOrNull { it.version }

    override fun delivered(key: Key, version: Int, at: Instant) {
        tables = tables.copy(delivered = tables.delivered + (key to version))
    }

    override fun due(now: Instant, limit: Int): List<Key> = tables.operations.values
        .filter { it.nextAt <= now && (it.leaseUntil ?: Instant.MIN) <= now }
        .filter { it.status == Status.PROCESSING || nextNotice(it.key) != null }
        .sortedBy { it.nextAt }.take(limit).map { it.key }
}

/**
 * The bed system under the control of the test. Each send of a key takes the next line of its script, or the box of
 * the key when there is none. It counts what really reached it, which is the physical evidence of the budget.
 */
class FakeBeds : Beds {
    val sends: MutableList<Identity> = Collections.synchronizedList(ArrayList())
    val readings: MutableList<Key> = Collections.synchronizedList(ArrayList())
    val releases: MutableList<Pair<Key, String>> = Collections.synchronizedList(ArrayList())
    val modes: MutableList<Triple<String, Mode, String?>> = Collections.synchronizedList(ArrayList())
    private val scripts = ConcurrentHashMap<String, ArrayDeque<() -> Answer>>()

    @Volatile
    var reading: (Key) -> Reading = { Listed(emptyList()) }

    @Volatile
    var command = Command.DONE

    fun script(operationId: String, vararg answers: Answer) = onSend(operationId, *answers.map { { it } }.toTypedArray())

    fun onSend(operationId: String, vararg answers: () -> Answer) {
        scripts.getOrPut(operationId) { ArrayDeque() }.addAll(answers)
    }

    override fun assign(identity: Identity): Answer {
        sends += identity
        val next = synchronized(this) { scripts[identity.operationId]?.removeFirstOrNull() }
        return next?.invoke() ?: Assigned("BOX-" + identity.operationId)
    }

    override fun read(key: Key): Reading {
        readings += key
        return reading(key)
    }

    override fun release(identity: Identity, box: String): Command = command.also { releases += identity.key to box }

    override fun simulate(runId: String, mode: Mode, operationId: String?): Command = command.also { modes += Triple(runId, mode, operationId) }
}

/**
 * Urgencia under the control of the test. It knows the registered orders, refuses a version whose content changes and
 * asks for a resume after each hold it is told about, as its contract says.
 */
class FakeUrgency : Urgency {
    class Order(val identity: Identity) {
        @Volatile
        var waiting = true

        @Volatile
        var granted = true
    }

    private val json = JsonMapper()
    private val orders = ConcurrentHashMap<Key, Order>()
    private val bodies = ConcurrentHashMap<Pair<Key, Int>, String>()
    val delivered: MutableList<Pair<Key, Map<*, *>>> = Collections.synchronizedList(ArrayList())

    @Volatile
    var reachable = true

    @Volatile
    var paused = false

    @Volatile
    var questions = 0

    fun register(identity: Identity): Identity = identity.also { orders[it.key] = Order(it) }

    fun order(key: Key): Order = requireNotNull(orders[key])

    /** The explicit order to go on, which reaches every held operation. */
    fun resume() {
        paused = false
        orders.values.forEach { it.granted = true }
    }

    fun results(key: Key): List<Map<*, *>> = delivered.filter { it.first == key }.map { it.second }

    override fun eligibility(key: Key): Eligibility {
        questions++
        if (!reachable) return Unreachable
        val order = orders[key] ?: return UnknownOperation
        return when {
            !order.waiting -> Known(order.identity, false, null)
            paused -> Known(order.identity, false, Hold.MANUAL_PAUSE)
            !order.granted -> Known(order.identity, false, Hold.CIRCUIT_OPEN)
            else -> Known(order.identity, true, null)
        }
    }

    override fun deliver(notice: Notice): Command {
        if (!reachable) return Command.UNAVAILABLE
        val order = orders[notice.key] ?: return Command.REFUSED
        val earlier = bodies.putIfAbsent(notice.key to notice.version, notice.body)
        if (earlier != null) return if (earlier == notice.body) Command.DONE else Command.REFUSED
        val body = json.readValue(notice.body, Map::class.java)
        delivered += notice.key to body
        if (body.containsKey("blockedReason")) order.granted = false
        return Command.DONE
    }
}
