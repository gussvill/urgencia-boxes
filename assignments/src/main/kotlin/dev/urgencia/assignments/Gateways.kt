package dev.urgencia.assignments

/** What the bed system answered to one send, or why there is no answer. */
sealed interface Answer

data class Assigned(val box: String) : Answer

data object NoCapacity : Answer

/** A refusal that repeating the same request cannot change. */
data class Rejected(val code: String) : Answer

/** A failure the bed system declares to have no effect. */
data object Failed : Answer

/** No valid answer in time. The box may have been reserved. */
data object Expired : Answer

/** What a reading of the bed system says. It never reserves and never proves that a key has no reservation. */
sealed interface Reading

data class Entry(val patientId: String, val box: String)

/** The valid list of the official interface, which names patients and not keys. */
data class Listed(val entries: List<Entry>) : Reading

/** The private extension knows the key: it holds [box]. */
data class Found(val box: String) : Reading

/** The private extension has no reservation for the key now. It may still get one. */
data object NotFound : Reading

/** The private extension guarantees that the key will never get a reservation. */
data class Sealed(val closureId: String) : Reading

data object Unreadable : Reading

/** How a command to another service ended. */
enum class Command { DONE, REFUSED, UNAVAILABLE }

/** The bed system. Only [assign] can reserve. */
interface Beds {
    fun assign(identity: Identity): Answer

    fun read(key: Key): Reading

    fun release(identity: Identity, box: String): Command

    /** Changes the behaviour of the simulator in one run, or asks it to close one key for good. */
    fun simulate(runId: String, mode: Mode, operationId: String?): Command
}

/** What Urgencia says about an operation before each send. */
sealed interface Eligibility

/** [blocked] is the reason of a hold. Without it, an operation that is not [eligible] must stop for good. */
data class Known(val identity: Identity, val eligible: Boolean, val blocked: Hold?) : Eligibility

data object UnknownOperation : Eligibility

data object Unreachable : Eligibility

interface Urgency {
    fun eligibility(key: Key): Eligibility

    /** Delivers one result. Only [Command.UNAVAILABLE] is worth repeating. */
    fun deliver(notice: Notice): Command
}
