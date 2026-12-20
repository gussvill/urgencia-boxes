package dev.urgencia.app

import java.time.Instant

enum class OrderStatus(val wire: String) {
    /** Stored here and not yet acknowledged by Asignaciones. */
    TRANSPORT_PENDING("transport_pending"),
    PROCESSING("processing"),
    RESERVED("reserved"),
    PENDING("pending"),
    CANCELLED("cancelled"),
}

enum class OrderResolution(val wire: String) {
    PROCESSING("processing"),
    CONFIRMED("confirmed"),
    UNCERTAIN("uncertain"),
    NO_CAPACITY("no_capacity"),
    PERMANENT_ERROR("permanent_error"),
    CANCELLED("cancelled"),
}

/** Whether a reserved box has to be given back, because its visit does not need it any more. */
enum class Release(val wire: String) {
    NONE("none"),
    WANTED("wanted"),
    DONE("done"),
}

/**
 * The order of a box for one visit, with the last thing Asignaciones said about it. Its identifier is the key of the
 * reservation and never changes. [version] is 0 until Asignaciones answers for the first time.
 *
 * [granted] says that a person resumed the run after the last hold.
 */
data class Order(
    val operationId: String,
    val visitId: String,
    val patientId: String,
    val status: OrderStatus = OrderStatus.TRANSPORT_PENDING,
    val resolution: OrderResolution = OrderResolution.PROCESSING,
    val attempts: Int = 0,
    val box: String? = null,
    val errorCode: String? = null,
    val hold: String? = null,
    val version: Int = 0,
    val granted: Boolean = true,
    val checks: Int = 0,
    val alertedAt: Instant? = null,
    val alertClosed: Boolean = false,
    val conflict: Boolean = false,
    val release: Release = Release.NONE,
) {
    /** The name of the state in the transitions of the history. */
    val state: String
        get() = when {
            version == 0 -> "none"
            status == OrderStatus.PENDING && resolution != OrderResolution.UNCERTAIN -> resolution.wire
            status == OrderStatus.RESERVED && release == Release.DONE -> "released"
            status == OrderStatus.RESERVED && conflict -> "conflict"
            else -> status.wire
        }

    /** Still on its way: Asignaciones may send it. */
    val open: Boolean get() = status == OrderStatus.TRANSPORT_PENDING || status == OrderStatus.PROCESSING

    /** A box is reserved for the visit and nobody asked to give it back. */
    val holds: Boolean get() = status == OrderStatus.RESERVED && release == Release.NONE

    val uncertain: Boolean get() = resolution == OrderResolution.UNCERTAIN

    /**
     * The order ended without a box and without a doubt, so its visit may ask for another one. A doubt never ends this
     * way: no bed system can guarantee that its key will not get a box later.
     */
    val settled: Boolean
        get() = status == OrderStatus.CANCELLED || (status == OrderStatus.PENDING && resolution == OrderResolution.NO_CAPACITY)

    /** The document of the order in the public API. */
    fun document(): Map<String, Any?> = linkedMapOf<String, Any?>(
        "operationId" to operationId, "status" to if (status == OrderStatus.RESERVED && conflict) "conflict" else status.wire,
        "attempts" to attempts, "box" to box,
        "reservations" to if (status == OrderStatus.RESERVED) 1 else 0, "resultVersion" to version, "resolution" to resolution.wire,
    ).also { document ->
        errorCode?.let { document["errorCode"] = it }
        hold?.let { document["blockedReason"] = it }
    }
}

/** What a person decided about the orders of a run, and the protection of the bed system as it was last reported. */
data class RunControl(
    val paused: Boolean = false,
    val mode: String = "normal",
    /** The mode to go back to when the simulated outage ends. Null without an outage. */
    val beforeOutage: String? = null,
    val circuitOpen: Boolean = false,
    val circuitRevision: Int = 0,
)

/** One change of state of an order, in the same sequence as the changes of the visits. */
data class OrderTransition(
    val sequence: Long,
    val at: Instant,
    val operationId: String,
    val visitId: String,
    val from: String,
    val to: String,
    val reason: String,
    val correlationId: String,
)

enum class ActivityKind(val wire: String) {
    ATTEMPT("reservation_attempt"),
    ALERT_OPENED("pending_box_opened"),
    ALERT_CLOSED("pending_box_closed"),
    MANUAL_START("manual_care_start"),
}

/** Something that happened to an order, for the history. An attempt is one unit of its budget. */
data class OrderActivity(
    val kind: ActivityKind,
    val at: Instant,
    val place: Place,
    val operationId: String,
    val visitId: String,
    val patientId: String,
    val attempt: Int? = null,
    val box: String? = null,
    val reason: String? = null,
    val eventId: String? = null,
)

/** [visitId] started care in a box that was reserved for [holderId]. */
data class BoxConflict(val at: Instant, val box: String, val visitId: String, val holderId: String)

/** Everything about the orders of a run, in the order it was stored. */
data class OrderRecords(
    val control: RunControl = RunControl(),
    val orders: List<Order> = emptyList(),
    val transitions: List<OrderTransition> = emptyList(),
    val activity: List<OrderActivity> = emptyList(),
    val conflicts: List<BoxConflict> = emptyList(),
) {
    /** The order that counts for a visit, which is its last one. */
    fun of(visitId: String): Order? = orders.lastOrNull { it.visitId == visitId }
}

/**
 * Storage of the orders. Calls run inside the transaction of the [EventStore] they accompany, and the ones that
 * decide or write come after its lock of the run.
 */
interface OrderStore {
    fun control(runId: String): RunControl

    fun save(runId: String, control: RunControl)

    /** The orders of the run, the oldest first. */
    fun orders(runId: String): List<Order>

    fun order(runId: String, operationId: String): Order?

    fun add(runId: String, order: Order)

    /** Saves a change of the order. A refusal of the step it waited for no longer applies. */
    fun save(runId: String, order: Order)

    /** Asignaciones refused for good the step the order waits for, with [code]: it leaves the delivery until it changes. */
    fun refuse(runId: String, operationId: String, code: String)

    fun records(runId: String): OrderRecords

    fun add(runId: String, transition: OrderTransition)

    fun add(runId: String, activity: OrderActivity)

    fun add(runId: String, conflict: BoxConflict)

    /** The orders of any run that Asignaciones still has to hear about and did not refuse, the oldest first, as run and operation. */
    fun untold(limit: Int): List<Pair<String, String>>
}

/** What Asignaciones answered: the status and the names and values of its document. */
class GatewayAnswer(val status: Int, val fields: Map<String, Any?> = emptyMap())

/** Asignaciones. Null is the lack of a whole answer, which says nothing about what the call did. */
interface AssignmentsGateway {
    fun request(runId: String, order: Order): GatewayAnswer?

    fun reconcile(runId: String, operationId: String): GatewayAnswer?

    fun release(runId: String, order: Order): GatewayAnswer?

    fun simulate(runId: String, mode: String): GatewayAnswer?
}
