package dev.urgencia.beds

import tools.jackson.core.StreamReadFeature
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.json.JsonMapper

/** Strict reading of the small JSON objects of the simulator: no duplicate names and nothing after the object. */
internal object JsonBody {
    private val mapper = JsonMapper.builder()
        .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
        .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
        .build()

    /** The names and values of a JSON object, or null when the text is anything else. */
    fun parseObject(text: String?): Map<String, Any?>? {
        if (text.isNullOrBlank()) return null
        return try {
            @Suppress("UNCHECKED_CAST")
            mapper.readValue(text, Map::class.java) as Map<String, Any?>?
        } catch (e: RuntimeException) {
            null
        }
    }

    /** A bare error body: `{"code": ...}`. */
    fun error(code: String): Map<String, String> = mapOf("code" to code)
}

/** Turns, and the identifiers of the private controls, share one alphabet and one length limit. */
internal val IDENTIFIER = Regex("^[A-Za-z0-9_-]{1,128}$")

/** The longest patient, key or box of the official interface, in characters (`maxLength` of its schema). */
internal const val MAX_TEXT = 256

/** The value of [name] when it is a well-formed identifier. */
internal fun Map<String, Any?>.identifier(name: String): String? = (this[name] as? String)?.takeIf { IDENTIFIER.matches(it) }

/**
 * The value of [name] when it is a patient, a key or a box the official interface accepts: any text of 1 to
 * [MAX_TEXT] characters (code points, as JSON Schema counts them), as long as it survives the UTF-8 encoding of the
 * stored state unchanged (no unpaired surrogate).
 */
internal fun Map<String, Any?>.text(name: String): String? = (this[name] as? String)?.takeIf { value ->
    value.isNotEmpty() && value.codePointCount(0, value.length) <= MAX_TEXT &&
        String(value.toByteArray(Charsets.UTF_8), Charsets.UTF_8) == value
}
