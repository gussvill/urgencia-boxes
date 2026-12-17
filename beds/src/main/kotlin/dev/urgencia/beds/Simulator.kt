package dev.urgencia.beds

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

enum class Release { RELEASED, UNKNOWN_KEY, NOT_HOLDER }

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
 * Everything a turn owns: its mode, how many draws it consumed, the attempts per key and the holdings.
 * It is stored as text, one record per line, so that any store can keep it.
 */
class RunState(var mode: SimulationMode, var draws: Long = 0) {
    val attempts = LinkedHashMap<String, Int>()
    val holdings = LinkedHashMap<String, Holding>()

    fun format(): String = buildString {
        append("v1\n")
        append("mode ").append(mode.wire).append('\n')
        append("draws ").append(draws).append('\n')
        attempts.forEach { (key, count) -> append("attempt ").append(key).append(' ').append(count).append('\n') }
        holdings.forEach { (key, held) ->
            append("hold ").append(key).append(' ').append(held.patient).append(' ').append(held.visit ?: ABSENT)
                .append(' ').append(held.box).append(' ').append(if (held.released) '1' else '0').append('\n')
        }
    }

    companion object {
        private const val ABSENT = "~"

        fun parse(text: String): RunState {
            val lines = text.split('\n').filter { it.isNotEmpty() }
            check(lines.firstOrNull() == "v1") { "Unsupported stored state" }
            var mode: SimulationMode? = null
            var draws: Long? = null
            val attempts = LinkedHashMap<String, Int>()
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
                        check(fields.size == 3 && fields[1] !in attempts) { "Invalid attempt record" }
                        attempts[fields[1]] = checkNotNull(fields[2].toIntOrNull()?.takeIf { it > 0 }) { "Invalid attempts" }
                    }
                    "hold" -> {
                        check(fields.size == 6 && fields[1] !in holdings) { "Invalid holding record" }
                        check(fields[5] == "0" || fields[5] == "1") { "Invalid holding flag" }
                        holdings[fields[1]] = Holding(fields[2], fields[3].takeIf { it != ABSENT }, fields[4], fields[5] == "1")
                    }
                    else -> error("Unknown record")
                }
            }
            val state = RunState(checkNotNull(mode) { "Missing mode" }, checkNotNull(draws) { "Missing draws" })
            state.attempts.putAll(attempts)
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

    /**
     * Frees the box of [key] only for its holder: the visit and the box must be the ones bound to the key. A key
     * that was already released answers again without touching whoever holds the box now.
     */
    fun release(run: String, key: String, visit: String, box: String): Release = update(run) { state ->
        val held = state.holdings[key]
        when {
            held == null -> Release.UNKNOWN_KEY
            held.visit == null || held.visit != visit || held.box != box -> Release.NOT_HOLDER
            else -> {
                state.holdings[key] = held.copy(released = true)
                Release.RELEASED
            }
        }
    }

    private fun admit(state: RunState, run: String, patient: String, key: String, visit: String?): Admission {
        conflict(state, patient, key, visit)?.let { return Admission.Done(Assignment.Conflict(it)) }
        return when (state.mode) {
            SimulationMode.OFFLINE -> Admission.Done(Assignment.Unavailable)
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
        state.holdings[key] = Holding(patient, visit, box, false)
        return Commit(Assignment.Assigned(patient, box), true)
    }

    /** A key is bound for good to one patient and visit, and a patient holds one box at a time. */
    private fun conflict(state: RunState, patient: String, key: String, visit: String?): String? {
        val bound = state.holdings[key]
        if (bound != null) {
            return when {
                bound.patient != patient || bound.visit != visit -> "key_conflict"
                bound.released -> "key_closed"
                else -> null
            }
        }
        return if (state.holdings.values.any { !it.released && it.patient == patient }) "patient_conflict" else null
    }

    private fun freeBox(state: RunState): String? {
        val taken = state.holdings.values.filter { !it.released }.map { it.box }.toSet()
        return (1..capacity).map { "BOX-$it" }.firstOrNull { it !in taken }
    }

    private fun scaled(millis: Long): Long = if (fast) millis / 10 else millis

    private fun load(run: String): RunState = store.load(run)?.let { RunState.parse(it) } ?: RunState(defaultMode)

    private fun <T> read(run: String, block: (RunState) -> T): T = synchronized(lock) { block(load(run)) }

    private fun <T> update(run: String, block: (RunState) -> T): T = synchronized(lock) {
        val stored = store.load(run)
        val state = stored?.let { RunState.parse(it) } ?: RunState(defaultMode)
        val result = block(state)
        val text = state.format()
        if (text != stored) store.save(run, text)
        result
    }

    companion object {
        /** The seed used when none is configured: the first two calls of a fresh startup turn are not failures. */
        const val DEFAULT_SEED = 20261216L

        /** The longest wait of the package, in milliseconds. */
        const val MAX_WAIT_MILLIS = 6000L
    }
}
