package dev.urgencia.app

import java.time.OffsetDateTime

/**
 * Typed entry points to the importer for the adapter tests. The signatures are the ones the tests rely on; every call
 * goes straight to the production symbol, so no result passes through reflection.
 */
internal object AdapterBridge {
    /** `EventTime.parseLocal(String): OffsetDateTime?` */
    fun parseLocal(value: String): OffsetDateTime? = EventTime.parseLocal(value)

    /** `JsonlEventAdapter.normalizeLine(String): Map<String, Any?>?` */
    fun normalizeLine(line: String): Map<String, Any?>? = JsonlEventAdapter.normalizeLine(line)

    /** `JsonlEventAdapter.originalWallTime(String): String?` (provenance, exactly as received) */
    fun originalWallTime(line: String): String? = JsonlEventAdapter.originalWallTime(line)

    /**
     * `JsonlEventAdapter.decode(String): ImportedEvent?` where `ImportedEvent` exposes `wallTime: String`
     * (the input text of `fecha_hora`) and `event: Map<String, Any?>` (the normalised object), from one single parse.
     */
    fun decode(line: String): Pair<String, Map<String, Any?>>? =
        JsonlEventAdapter.decode(line)?.let { it.wallTime to it.event }
}
