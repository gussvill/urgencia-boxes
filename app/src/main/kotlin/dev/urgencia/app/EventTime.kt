package dev.urgencia.app

import java.time.OffsetDateTime
import java.time.format.DateTimeParseException

object EventTime {
    private val canonical = Regex("""\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:\.\d{1,9})?(?:Z|[+-]\d{2}:\d{2})""")

    fun parse(value: String): OffsetDateTime? {
        if (!canonical.matches(value)) return null
        return try {
            OffsetDateTime.parse(value)
        } catch (_: DateTimeParseException) {
            null
        }
    }
}
