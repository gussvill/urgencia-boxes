package dev.urgencia.assignments

import tools.jackson.core.JacksonException
import tools.jackson.core.StreamReadFeature
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.json.JsonMapper

/** Strict reading of the small documents of the private routes: no repeated name and nothing after the value. */
internal object JsonText {
    private val mapper = JsonMapper.builder()
        .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
        .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
        .build()

    fun write(value: Any): String = mapper.writeValueAsString(value)

    /** The value as maps, lists and simple types, or null when the text is not one JSON document. */
    fun read(text: ByteArray): Any? = try {
        mapper.readValue(text, Any::class.java)
    } catch (_: JacksonException) {
        null
    }
}

private val IDENTIFIER = Regex("[A-Za-z0-9_-]{1,128}")
private const val LONGEST_BOX = 256

internal fun identifier(value: Any?): String? = (value as? String)?.takeIf(IDENTIFIER::matches)

/** The name of a box as the bed system wrote it, if it can be stored and returned unchanged. */
internal fun box(value: Any?): String? = (value as? String)?.takeIf {
    it.isNotEmpty() && it.length <= LONGEST_BOX && it.none(Char::isISOControl) && Charsets.UTF_8.newEncoder().canEncode(it)
}
