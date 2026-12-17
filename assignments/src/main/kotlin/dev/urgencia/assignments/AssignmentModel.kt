package dev.urgencia.assignments

import java.time.Duration
import java.time.Instant

enum class Status(val wire: String) {
    PROCESSING("processing"),
    RESERVED("reserved"),
    PENDING("pending"),
    CANCELLED("cancelled"),
}

enum class Resolution(val wire: String) {
    PROCESSING("processing"),
    CONFIRMED("confirmed"),
    UNCERTAIN("uncertain"),
    SEALED_ABSENT("sealed_absent"),
    NO_CAPACITY("no_capacity"),
    PERMANENT_ERROR("permanent_error"),
    CANCELLED("cancelled"),
}

/** Why an admitted operation may not send yet. */
enum class Hold(val wire: String) {
    CIRCUIT_OPEN("circuit_open"),
    MANUAL_PAUSE("manual_pause"),
}

/** What the simulated bed system does in a run. [SEALED_ABSENT] closes one key and is never the mode of a run. */
enum class Mode(val wire: String) {
    SUCCESS("success"),
    FAIL_TWICE("fail_twice"),
    OFFLINE("offline"),
    LOST_REPLY("lost_reply"),
    NORMAL("normal"),
    NO_CAPACITY("no_capacity"),
    SEALED_ABSENT("sealed_absent"),
}

data class Key(val runId: String, val operationId: String)

/** The four identifiers of an order. They are bound when it is admitted and never change. */
data class Identity(val runId: String, val operationId: String, val visitId: String, val patientId: String) {
    val key: Key get() = Key(runId, operationId)
}

/** The limits of the official interface: up to three sends of the same key, waiting for each one three seconds. */
object Budget {
    const val SENDS = 3
    val WAIT: Duration = Duration.ofSeconds(3)
}

/**
 * One order and what is known of it. Everything a send depends on is here and is read again under the lock of the run.
 *
 * [attempts] is the budget already consumed, which is stored before each send. [inFlight] says that the last attempt
 * has no outcome yet. [doubt] says that some attempt may have reserved a box without anybody confirming it, and
 * [verify] that the doubt must be read once before another send. [epoch] changes with every worker that takes the
 * operation, so the one that lost its lease cannot decide any more.
 */
data class Operation(
    val identity: Identity,
    val nextAt: Instant,
    val status: Status = Status.PROCESSING,
    val resolution: Resolution = Resolution.PROCESSING,
    val attempts: Int = 0,
    val box: String? = null,
    val closureId: String? = null,
    val errorCode: String? = null,
    val hold: Hold? = null,
    val version: Int = 1,
    val inFlight: Boolean = false,
    val doubt: Boolean = false,
    val verify: Boolean = false,
    val waits: Int = 0,
    val epoch: Long = 0,
    val leaseUntil: Instant? = null,
    val releasedAt: Instant? = null,
) {
    val key: Key get() = identity.key

    /** Whether this operation still holds a box of the bed system as far as this service knows. */
    val holds: Boolean get() = status == Status.RESERVED && releasedAt == null

    /** The fields both services share, in the order the contract lists them. */
    fun state(): LinkedHashMap<String, Any?> {
        val state = linkedMapOf<String, Any?>(
            "status" to status.wire,
            "attempts" to attempts,
            "box" to box,
            "reservations" to if (status == Status.RESERVED) 1 else 0,
            "resultVersion" to version,
            "resolution" to resolution.wire,
        )
        closureId?.let { state["closureId"] = it }
        errorCode?.let { state["errorCode"] = it }
        hold?.let { state["blockedReason"] = it.wire }
        return state
    }
}

/** How one send ended, as it is kept next to the budget it consumed. */
enum class Ending(val wire: String) {
    ASSIGNED("assigned"),
    NO_CAPACITY("no_capacity"),
    REJECTED("rejected"),
    FAILED("failed"),
    EXPIRED("expired"),
    INTERRUPTED("interrupted"),
}

/** A result waiting to be delivered. Its body is fixed when it is stored, so every delivery of a version is identical. */
data class Notice(val key: Key, val version: Int, val body: String)
