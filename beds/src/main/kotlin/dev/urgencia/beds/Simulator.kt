package dev.urgencia.beds

import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.time.Duration

/** Waits are requested through this seam so that tests never sleep for real. */
fun interface Pause {
    fun sleep(millis: Long)

    companion object {
        val SYSTEM = Pause { Thread.sleep(it) }
    }
}

/** Behaviour of one simulated turn. The names are the ones of the private contract (`SimulationMode`). */
enum class SimulationMode(val wire: String) {
    SUCCESS("success"),
    FAIL_TWICE("fail_twice"),
    OFFLINE("offline"),
    LOST_REPLY("lost_reply"),
    NORMAL("normal"),
    NO_CAPACITY("no_capacity"),
    ;

    companion object {
        fun parse(text: String): SimulationMode? = entries.firstOrNull { it.wire == text }
    }
}

/** A box held (or formerly held) by one patient under one key. */
data class Holding(val patient: String, val visit: String?, val box: String, val released: Boolean)

sealed interface Assignment {
    data class Assigned(val patient: String, val box: String) : Assignment

    /** A recoverable failure (HTTP 503): it has no effect. */
    data object Unavailable : Assignment

    /** No free box: not an outage. */
    data object NoCapacity : Assignment

    /** The key, the patient or the visit contradict an earlier request. It has no effect. */
    data class Conflict(val reason: String) : Assignment
}

/**
 * The patient and visit a key was first seen with. The key keeps them until a reservation holds it.
 * The route of the official package has no visit to name, so a call without one is never "another visit": a key
 * without a visit takes the first one a call names, and from then on every call that names one must name that one.
 */
data class Binding(val patient: String, val visit: String?) {
    fun admits(patient: String, visit: String?): Boolean =
        this.patient == patient && (this.visit == null || visit == null || this.visit == visit)
}

/** What a release did. A downed turn changes nothing and answers [UNAVAILABLE]. */
enum class Release { RELEASED, UNKNOWN_KEY, NOT_HOLDER, UNAVAILABLE }

/** The state of a turn cannot be read, written or understood. It is an outage of the store, never a client error. */
class StoreUnavailableException(message: String, cause: Throwable? = null) : IllegalStateException(message, cause)

/** Deterministic draws: the failure position of each block of five calls and the wait of each call. */
internal object Draws {
    private const val GAMMA = -7046029254386353131L
    private const val FIRST = -4658895280553007687L
    private const val SECOND = -7723592293110705685L

    fun mix(value: Long): Long {
        var z = value + GAMMA
        z = (z xor (z ushr 30)) * FIRST
        z = (z xor (z ushr 27)) * SECOND
        return z xor (z ushr 31)
    }

    fun turnSeed(seed: Long, run: String): Long = mix(seed xor run.hashCode().toLong())

    /** Exactly one call of every aligned block of five fails, at a position drawn from the seed. */
    fun fails(turnSeed: Long, draw: Long): Boolean =
        draw % 5 == Math.floorMod(mix(turnSeed + 2 * (draw / 5)), 5L)

    fun waitMillis(turnSeed: Long, draw: Long): Long =
        Math.floorMod(mix(turnSeed + 2 * draw + 1), BedSimulator.MAX_WAIT_MILLIS + 1)
}

/**
 * Everything a turn owns: its mode, how many draws it consumed, the attempts per key, the keys that are bound to an
 * identity but hold no box yet, and the holdings. It is stored as text, one record per line, so that any store can
 * keep it. Keys, patients and visits are percent-encoded, so any text a request may carry survives the round trip.
 */
class RunState(var mode: SimulationMode, var draws: Long = 0) {
    val attempts = LinkedHashMap<String, Int>()
    val bindings = LinkedHashMap<String, Binding>()
    val holdings = LinkedHashMap<String, Holding>()

    fun format(): String = buildString {
        append("v1\n")
        append("mode ").append(mode.wire).append('\n')
        append("draws ").append(draws).append('\n')
        attempts.forEach { (key, count) -> append("attempt ").append(encode(key)).append(' ').append(count).append('\n') }
        bindings.forEach { (key, bound) ->
            append("bind ").append(encode(key)).append(' ').append(encode(bound.patient)).append(' ')
                .append(bound.visit?.let { encode(it) } ?: ABSENT).append('\n')
        }
        holdings.forEach { (key, held) ->
            append("hold ").append(encode(key)).append(' ').append(encode(held.patient)).append(' ')
                .append(held.visit?.let { encode(it) } ?: ABSENT).append(' ').append(held.box).append(' ')
                .append(if (held.released) '1' else '0').append('\n')
        }
    }

    companion object {
        /** Never produced by [encode], which turns a tilde into `%7E`. */
        private const val ABSENT = "~"

        private fun encode(text: String): String = URLEncoder.encode(text, StandardCharsets.UTF_8)

        private fun decode(text: String): String = try {
            URLDecoder.decode(text, StandardCharsets.UTF_8)
        } catch (e: IllegalArgumentException) {
            throw IllegalStateException("Invalid encoded text in the stored state", e)
        }

        private fun decodeVisit(text: String): String? = if (text == ABSENT) null else decode(text)

        fun parse(text: String): RunState {
            val lines = text.split('\n').filter { it.isNotEmpty() }
            check(lines.firstOrNull() == "v1") { "Unsupported stored state" }
            var mode: SimulationMode? = null
            var draws: Long? = null
            val attempts = LinkedHashMap<String, Int>()
            val bindings = LinkedHashMap<String, Binding>()
            val holdings = LinkedHashMap<String, Holding>()
            for (line in lines.drop(1)) {
                val fields = line.split(' ')
                when (fields[0]) {
                    "mode" -> {
                        check(fields.size == 2 && mode == null) { "Invalid mode record" }
                        mode = checkNotNull(SimulationMode.parse(fields[1])) { "Unknown mode" }
                    }
                    "draws" -> {
                        check(fields.size == 2 && draws == null) { "Invalid draws record" }
                        draws = checkNotNull(fields[1].toLongOrNull()?.takeIf { it >= 0 }) { "Invalid draws" }
                    }
                    "attempt" -> {
                        check(fields.size == 3) { "Invalid attempt record" }
                        val key = decode(fields[1])
                        check(key !in attempts) { "Repeated attempt record" }
                        attempts[key] = checkNotNull(fields[2].toIntOrNull()?.takeIf { it > 0 }) { "Invalid attempts" }
                    }
                    "bind" -> {
                        check(fields.size == 4) { "Invalid binding record" }
                        val key = decode(fields[1])
                        check(key !in bindings && key !in holdings) { "Repeated key" }
                        bindings[key] = Binding(decode(fields[2]), decodeVisit(fields[3]))
                    }
                    "hold" -> {
                        check(fields.size == 6) { "Invalid holding record" }
                        val key = decode(fields[1])
                        check(key !in bindings && key !in holdings) { "Repeated key" }
                        check(fields[5] == "0" || fields[5] == "1") { "Invalid holding flag" }
                        holdings[key] = Holding(decode(fields[2]), decodeVisit(fields[3]), fields[4], fields[5] == "1")
                    }
                    else -> error("Unknown record")
                }
            }
            val state = RunState(checkNotNull(mode) { "Missing mode" }, checkNotNull(draws) { "Missing draws" })
            state.attempts.putAll(attempts)
            state.bindings.putAll(bindings)
            state.holdings.putAll(holdings)
            return state
        }
    }
}

/**
 * The bed simulator behind `POST /asignar` and `GET /estado`, and behind the private extensions.
 *
 * Every turn (`run`) is an independent instance: its keys, patients, boxes, mode, draws and counters live in its own
 * [RunState], read from and written to the [store] on every operation, so a restart loses nothing. The wait of a call
 * is requested from the [pause] outside the lock, so concurrent calls never queue behind a simulated delay.
 */
class BedSimulator(
    private val store: RunStore,
    private val pause: Pause,
    private val seed: Long,
    private val fast: Boolean,
    private val capacity: Int,
    private val defaultMode: SimulationMode,
) {
    private val lock = Any()

    private sealed interface Admission {
        data class Done(val result: Assignment) : Admission

        data class Proceed(val mode: SimulationMode, val waitMillis: Long?, val fails: Boolean) : Admission
    }

    private class Commit(val result: Assignment, val created: Boolean)

    /**
     * Reserves a box for [patient] under [key]. The wait of the call is served first and the reservation takes
     * effect at its end, so a read made meanwhile may not see it yet. Repeating the key returns the same box.
     * In lost-reply mode the reservation stands at once and the reply is then withheld for the longest wait.
     */
    fun assign(run: String, patient: String, key: String, visit: String? = null): Assignment {
        val admission = update(run) { admit(it, run, patient, key, visit) }
        if (admission is Admission.Done) return admission.result
        val proceed = admission as Admission.Proceed
        proceed.waitMillis?.let { pause.sleep(it) }
        if (proceed.fails) return Assignment.Unavailable
        val commit = update(run) { commit(it, proceed.mode, patient, key, visit) }
        if (proceed.mode == SimulationMode.LOST_REPLY && commit.created) pause.sleep(scaled(MAX_WAIT_MILLIS))
        return commit.result
    }

    /** Active reservations in the order they were made, or null while the turn is offline. */
    fun status(run: String): List<Holding>? = read(run) { state ->
        if (state.mode == SimulationMode.OFFLINE) null else state.holdings.values.filter { !it.released }
    }

    /** The visible reservation of a key: a released one is no longer visible. */
    fun find(run: String, key: String): Holding? = read(run) { state -> state.holdings[key]?.takeIf { !it.released } }

    fun mode(run: String): SimulationMode = read(run) { it.mode }

    fun configure(run: String, mode: SimulationMode) {
        update(run) { it.mode = mode }
    }

    /** The turns saved within the last [window], with the time since their last save, measured by the store. */
    fun recent(window: Duration): Map<String, Duration> = synchronized(lock) {
        try {
            store.recent(window)
        } catch (e: RuntimeException) {
            throw StoreUnavailableException("The turns cannot be listed", e)
        }
    }

    /**
     * Frees the box of [key] only for its holder: the box must be the one of the key and, when the reservation was
     * made with a visit, so must the visit. A reservation that has none (the public route has no visit to name, and
     * no call has named one since) is released by its key and box, and the caller that names the visit is the one
     * that checked it. A key that was already released answers again without touching whoever holds the box now.
     * A downed turn changes nothing.
     */
    fun release(run: String, key: String, visit: String, box: String): Release = update(run) { state ->
        val held = state.holdings[key]
        when {
            state.mode == SimulationMode.OFFLINE -> Release.UNAVAILABLE
            held == null -> Release.UNKNOWN_KEY
            held.box != box || (held.visit != null && held.visit != visit) -> Release.NOT_HOLDER
            else -> {
                state.holdings[key] = held.copy(released = true)
                Release.RELEASED
            }
        }
    }

    private fun admit(state: RunState, run: String, patient: String, key: String, visit: String?): Admission {
        // A downed turn answers before it looks at the key, so it discloses nothing about it.
        if (state.mode == SimulationMode.OFFLINE) return Admission.Done(Assignment.Unavailable)
        conflict(state, patient, key, visit)?.let { return Admission.Done(Assignment.Conflict(it)) }
        // From its first admitted call a key belongs to one identity, whatever the call ends with.
        if (key !in state.holdings) state.bindings.putIfAbsent(key, Binding(patient, visit))
        nameVisit(state, key, visit)
        return when (state.mode) {
            SimulationMode.OFFLINE -> Admission.Done(Assignment.Unavailable) // already answered above
            SimulationMode.SUCCESS, SimulationMode.LOST_REPLY, SimulationMode.NO_CAPACITY ->
                Admission.Proceed(state.mode, null, false)
            SimulationMode.FAIL_TWICE -> {
                val attempt = if (key in state.holdings) 3 else (state.attempts[key] ?: 0) + 1
                if (attempt <= 2) state.attempts[key] = attempt
                if (attempt <= 2) Admission.Done(Assignment.Unavailable) else Admission.Proceed(state.mode, null, false)
            }
            SimulationMode.NORMAL -> {
                val draw = state.draws
                state.draws = draw + 1
                val turn = Draws.turnSeed(seed, run)
                Admission.Proceed(state.mode, scaled(Draws.waitMillis(turn, draw)), Draws.fails(turn, draw))
            }
        }
    }

    private fun commit(state: RunState, mode: SimulationMode, patient: String, key: String, visit: String?): Commit {
        conflict(state, patient, key, visit)?.let { return Commit(Assignment.Conflict(it), false) }
        state.holdings[key]?.let { return Commit(Assignment.Assigned(it.patient, it.box), false) }
        val box = if (mode == SimulationMode.NO_CAPACITY) null else freeBox(state)
        if (box == null) return Commit(Assignment.NoCapacity, false)
        state.holdings[key] = Holding(patient, state.bindings[key]?.visit ?: visit, box, false)
        state.bindings.remove(key)
        return Commit(Assignment.Assigned(patient, box), true)
    }

    /**
     * A key is bound for good to the patient and visit of its first admitted call, and a patient holds one box at a
     * time. The identity of a key outlives a call that ended in 503 or in lack of capacity, or that is still waiting.
     * A call that names no visit (the public route) is the owner of a key whatever its visit.
     */
    private fun conflict(state: RunState, patient: String, key: String, visit: String?): String? {
        val holding = state.holdings[key]
        val owner = if (holding != null) Binding(holding.patient, holding.visit) else state.bindings[key]
        if (owner != null && !owner.admits(patient, visit)) return "key_conflict"
        if (holding != null) return if (holding.released) "key_closed" else null
        return if (state.holdings.values.any { !it.released && it.patient == patient }) "patient_conflict" else null
    }

    /** The first visit that a call names for a key that had none becomes the visit of the key, for good. */
    private fun nameVisit(state: RunState, key: String, visit: String?) {
        if (visit == null) return
        state.holdings[key]?.takeIf { it.visit == null }?.let { state.holdings[key] = it.copy(visit = visit) }
        state.bindings[key]?.takeIf { it.visit == null }?.let { state.bindings[key] = it.copy(visit = visit) }
    }

    private fun freeBox(state: RunState): String? {
        val taken = state.holdings.values.filter { !it.released }.map { it.box }.toSet()
        return (1..capacity).map { "BOX-$it" }.firstOrNull { it !in taken }
    }

    private fun scaled(millis: Long): Long = if (fast) millis / 10 else millis

    private fun loadText(run: String): String? = try {
        store.load(run)
    } catch (e: RuntimeException) {
        throw StoreUnavailableException("The state of the turn cannot be read", e)
    }

    private fun parse(text: String?): RunState = if (text == null) {
        RunState(defaultMode)
    } else {
        try {
            RunState.parse(text)
        } catch (e: IllegalStateException) {
            throw StoreUnavailableException("The stored state of the turn is not valid", e)
        }
    }

    private fun persist(run: String, text: String) {
        try {
            store.save(run, text)
        } catch (e: RuntimeException) {
            throw StoreUnavailableException("The state of the turn cannot be saved", e)
        }
    }

    private fun <T> read(run: String, block: (RunState) -> T): T = synchronized(lock) { block(parse(loadText(run))) }

    private fun <T> update(run: String, block: (RunState) -> T): T = synchronized(lock) {
        val stored = loadText(run)
        val state = parse(stored)
        val result = block(state)
        val text = state.format()
        if (text != stored) persist(run, text)
        result
    }

    companion object {
        /** The seed used when none is configured: the first two calls of a fresh startup turn are not failures. */
        const val DEFAULT_SEED = 20261216L

        /** The longest wait of the package, in milliseconds. */
        const val MAX_WAIT_MILLIS = 6000L
    }
}
