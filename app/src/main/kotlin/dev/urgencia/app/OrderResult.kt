package dev.urgencia.app

/** The protection of the bed system as Asignaciones reports it. A higher [revision] replaces a lower one. */
data class Circuit(val open: Boolean, val revision: Int)

/** A state of an order as Asignaciones reports it, once its fields agree with each other as the contract asks. */
data class OrderResult(
    val status: OrderStatus,
    val resolution: OrderResolution,
    val attempts: Int,
    val box: String?,
    val errorCode: String?,
    val hold: String?,
    val version: Int,
    val circuit: Circuit?,
) {
    /** Whether the order already says the same. */
    fun repeats(order: Order): Boolean = applied(order) == order

    /** Whether the order can become this without losing a reservation, a doubt, an end or an attempt. */
    fun follows(order: Order): Boolean = attempts >= order.attempts && when (order.status) {
        OrderStatus.TRANSPORT_PENDING -> true
        OrderStatus.PROCESSING -> !order.uncertain || explains()
        OrderStatus.RESERVED -> status == OrderStatus.RESERVED && box == order.box
        OrderStatus.CANCELLED -> status == OrderStatus.CANCELLED
        OrderStatus.PENDING ->
            if (order.uncertain) {
                status != OrderStatus.PROCESSING && explains()
            } else {
                resolution == order.resolution && errorCode == order.errorCode
            }
    }

    /** A doubt ends only with the holder of the box. Anything else keeps it. */
    private fun explains(): Boolean = resolution == OrderResolution.UNCERTAIN || resolution == OrderResolution.CONFIRMED

    fun applied(order: Order): Order = order.copy(
        status = status, resolution = resolution, attempts = attempts, box = box, errorCode = errorCode, hold = hold,
        version = version,
        // A resume counts for the hold it came after. A new hold needs another one.
        granted = hold == null || (hold == order.hold && order.granted),
    )

    companion object {
        private val NAMES = setOf(
            "status", "attempts", "box", "reservations", "resultVersion", "resolution", "errorCode", "blockedReason", "circuitOpen",
            "circuitRevision",
        )
        private val HOLDS = setOf("circuit_open", "manual_pause")
        private const val SENDS = 3
        private const val LONGEST_BOX = 256

        /** Null when the document is not a state of the contract. */
        fun of(fields: Map<String, Any?>): OrderResult? {
            if (!NAMES.containsAll(fields.keys) || "box" !in fields) return null
            val status = OrderStatus.entries.find { it.wire == fields["status"] } ?: return null
            val resolution = OrderResolution.entries.find { it.wire == fields["resolution"] } ?: return null
            val attempts = (fields["attempts"] as? Int)?.takeIf { it in 0..SENDS } ?: return null
            val version = (fields["resultVersion"] as? Int)?.takeIf { it >= 1 } ?: return null
            val error = fields["errorCode"]
            val hold = fields["blockedReason"]
            val box = fields["box"]
            val circuit = circuit(fields)
            val agrees = consistent(status, resolution, attempts) &&
                fields["reservations"] == (if (status == OrderStatus.RESERVED) 1 else 0) &&
                (if (status == OrderStatus.RESERVED) box is String && box.length in 1..LONGEST_BOX else box == null) &&
                (if (resolution == OrderResolution.PERMANENT_ERROR) identifier(error) else "errorCode" !in fields) &&
                ("blockedReason" !in fields || (hold in HOLDS && status == OrderStatus.PROCESSING && attempts < SENDS)) &&
                (circuit != null || ("circuitOpen" !in fields && "circuitRevision" !in fields))
            if (!agrees) return null
            return OrderResult(status, resolution, attempts, box as String?, error as String?, hold as String?, version, circuit)
        }

        private fun circuit(fields: Map<String, Any?>): Circuit? {
            val open = fields["circuitOpen"] as? Boolean ?: return null
            return Circuit(open, (fields["circuitRevision"] as? Int)?.takeIf { it >= 1 } ?: return null)
        }

        private fun consistent(status: OrderStatus, resolution: OrderResolution, attempts: Int): Boolean = when (status) {
            OrderStatus.TRANSPORT_PENDING -> false
            OrderStatus.PROCESSING ->
                resolution == OrderResolution.PROCESSING || (resolution == OrderResolution.UNCERTAIN && attempts > 0)
            OrderStatus.RESERVED -> resolution == OrderResolution.CONFIRMED && attempts > 0
            OrderStatus.CANCELLED -> resolution == OrderResolution.CANCELLED
            OrderStatus.PENDING -> attempts > 0 && resolution in setOf(
                OrderResolution.UNCERTAIN, OrderResolution.NO_CAPACITY, OrderResolution.PERMANENT_ERROR,
            )
        }

        private val IDENTIFIER = Regex("[A-Za-z0-9_-]{1,128}")

        fun identifier(value: Any?): Boolean = value is String && IDENTIFIER.matches(value)
    }
}
