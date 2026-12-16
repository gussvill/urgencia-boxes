package dev.urgencia.app

import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Modifier

/**
 * Resolves the JSONL adapter at call time so that every test fails on its own while the
 * symbols do not exist yet (a direct reference would break compilation of the whole suite).
 */
internal object AdapterBridge {
    fun call(className: String, method: String, vararg args: Any?): Any? {
        val type = Class.forName("dev.urgencia.app.$className")
        val target = type.methods.firstOrNull { it.name == method && it.parameterCount == args.size }
            ?: throw NoSuchMethodException("$className.$method/${args.size}")
        val receiver = if (Modifier.isStatic(target.modifiers)) null else type.getField("INSTANCE").get(null)
        try {
            return target.invoke(receiver, *args)
        } catch (failure: InvocationTargetException) {
            throw failure.targetException
        }
    }

    /** `EventTime.parseLocal(String): OffsetDateTime?` */
    fun parseLocal(value: String): java.time.OffsetDateTime? =
        call("EventTime", "parseLocal", value) as java.time.OffsetDateTime?

    /** `JsonlEventAdapter.normalizeLine(String): Map<String, Any?>?` */
    @Suppress("UNCHECKED_CAST")
    fun normalizeLine(line: String): Map<String, Any?>? =
        call("JsonlEventAdapter", "normalizeLine", line) as Map<String, Any?>?

    /** `JsonlEventAdapter.originalWallTime(String): String?` (provenance, exactly as received) */
    fun originalWallTime(line: String): String? =
        call("JsonlEventAdapter", "originalWallTime", line) as String?

    /**
     * `JsonlEventAdapter.decode(String): ImportedEvent?` where `ImportedEvent` exposes `wallTime: String`
     * (the input text of `fecha_hora`) and `event: Map<String, Any?>` (the normalised object), from one single parse.
     */
    @Suppress("UNCHECKED_CAST")
    fun decode(line: String): Pair<String, Map<String, Any?>>? {
        val result = call("JsonlEventAdapter", "decode", line) ?: return null
        val wallTime = result.javaClass.getMethod("getWallTime").invoke(result) as String
        val event = result.javaClass.getMethod("getEvent").invoke(result) as Map<String, Any?>
        return wallTime to event
    }
}
