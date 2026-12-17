package dev.urgencia.app

import java.time.temporal.ChronoUnit
import tools.jackson.core.JacksonException
import tools.jackson.core.StreamReadFeature
import tools.jackson.core.type.TypeReference
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.json.JsonMapper

/** Reads the event of the public API. Nothing here echoes the input: callers only learn that it is invalid. */
object EventInput {
    private val mapper = JsonMapper.builder()
        .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
        .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
        .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
        .build()
    private val objectType = object : TypeReference<Map<String, Any?>>() {}
    private val identifier = Regex("[A-Za-z0-9_-]{1,128}")
    private val common = setOf("event_id", "paciente_id", "tipo", "fecha_hora")

    /** The JSON object of a request body, or null when it is not exactly one object without repeated keys. */
    fun fields(text: String): Map<String, Any?>? = try {
        mapper.readValue(text, objectType)
    } catch (_: JacksonException) {
        null
    }

    /** The event, or null when the object does not follow the schema of its type. */
    fun event(fields: Map<String, Any?>): IncomingEvent? {
        val kind = EventKind.of(fields["tipo"] as? String) ?: return null
        val own = when (kind) {
            EventKind.TRIAGE -> setOf("categoria")
            EventKind.CARE_START -> setOf("box")
            else -> emptySet()
        }
        if (fields.keys != common + own) return null
        val eventId = identified(fields["event_id"]) ?: return null
        val patientId = identified(fields["paciente_id"]) ?: return null
        val written = EventTime.parse(fields["fecha_hora"] as? String ?: return null) ?: return null
        val at = written.toInstant().truncatedTo(ChronoUnit.MICROS)
        // The history writes the date back, so one that it could not write with a four digit year is no event.
        if (!HistoryView.writable(at)) return null
        val category = if (kind == EventKind.TRIAGE) (fields["categoria"] as? Int)?.takeIf { it in 1..5 } ?: return null else null
        val box = if (kind == EventKind.CARE_START) boxName(fields["box"]) ?: return null else null
        return IncomingEvent(eventId, patientId, kind, at, category, box)
    }

    private fun identified(value: Any?): String? = (value as? String)?.takeIf { identifier.matches(it) }

    // Control characters and unpaired surrogates cannot be stored or shown back safely.
    private fun boxName(value: Any?): String? = (value as? String)?.takeIf {
        it.codePointCount(0, it.length) in 1..256 && it.none(Char::isISOControl) &&
            Charsets.UTF_8.newEncoder().canEncode(it)
    }
}
