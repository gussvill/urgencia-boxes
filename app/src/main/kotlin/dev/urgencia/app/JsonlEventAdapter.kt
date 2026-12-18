package dev.urgencia.app

import java.time.ZoneOffset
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
 * and rewrites only `fecha_hora`, from zoneless Santiago wall time to seconds plus explicit offset. A time that
 * already carries the offset of Santiago at that instant is written the same way; any other offset is refused.
 */
object JsonlEventAdapter {
    private const val TIME_FIELD = "fecha_hora"

    private val mapper = JsonMapper.builder()
        .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
        .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
        .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
        .build()
    private val objectType = object : TypeReference<Map<String, Any?>>() {}

    /**
     * Parses the line once. Returns null when the line is not valid single-object JSON (malformed, truncated,
     * duplicate keys, trailing content, limits of the JSON reader) or when `fecha_hora` fails validation: neither a
     * zoneless wall time of Santiago nor a canonical time with the offset Santiago has at that instant.
     *
     * The wire time keeps the Santiago offset, except for historical wall times whose local offset has seconds
     * (very old dates): the wire grammar has no such offsets, so the same instant is written in UTC. The wall time
     * as received is always kept in [ImportedEvent.wallTime].
     */
    fun decode(line: String): ImportedEvent? {
        if ('\n' in line || '\r' in line) return null
        val fields: Map<String, Any?> = try {
            mapper.readValue(line, objectType)
        } catch (_: JacksonException) {
            return null
        } ?: return null
        val wallTime = fields[TIME_FIELD] as? String ?: return null
        val instant = EventTime.parseImport(wallTime) ?: return null
        val wireTime = if (instant.offset.totalSeconds % 60 == 0) instant else instant.withOffsetSameInstant(ZoneOffset.UTC)
        val normalised = LinkedHashMap(fields)
        normalised[TIME_FIELD] = DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(wireTime)
        return ImportedEvent(wallTime, normalised)
    }

    fun normalizeLine(line: String): Map<String, Any?>? = decode(line)?.event

    fun originalWallTime(line: String): String? = decode(line)?.wallTime
}
