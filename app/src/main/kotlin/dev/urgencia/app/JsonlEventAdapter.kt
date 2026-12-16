package dev.urgencia.app

import java.time.format.DateTimeFormatter
import tools.jackson.core.JacksonException
import tools.jackson.core.StreamReadFeature
import tools.jackson.core.type.TypeReference
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.json.JsonMapper

/** One import record: the wall time exactly as received (provenance) and the normalised event object. */
class ImportedEvent(val wallTime: String, val event: Map<String, Any?>)

/**
 * Boundary adapter for the challenge JSONL. It consumes exactly one single-line JSON object without duplicate keys
 * and rewrites only `fecha_hora`, from zoneless Santiago wall time to seconds plus explicit offset.
 */
object JsonlEventAdapter {
    private const val TIME_FIELD = "fecha_hora"

    private val mapper = JsonMapper.builder()
        .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
        .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
        .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
        .build()
    private val objectType = object : TypeReference<Map<String, Any?>>() {}

    /** Parses the line once. Returns null for any line that is not a usable event; never throws. */
    fun decode(line: String): ImportedEvent? {
        if ('\n' in line || '\r' in line) return null
        val fields: Map<String, Any?> = try {
            mapper.readValue(line, objectType)
        } catch (_: JacksonException) {
            return null
        } ?: return null
        val wallTime = fields[TIME_FIELD] as? String ?: return null
        val instant = EventTime.parseLocal(wallTime) ?: return null
        val normalised = LinkedHashMap(fields)
        normalised[TIME_FIELD] = DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(instant)
        return ImportedEvent(wallTime, normalised)
    }

    fun normalizeLine(line: String): Map<String, Any?>? = decode(line)?.event

    fun originalWallTime(line: String): String? = decode(line)?.wallTime
}
