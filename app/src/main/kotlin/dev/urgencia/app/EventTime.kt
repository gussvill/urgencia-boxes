package dev.urgencia.app

import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.time.format.ResolverStyle

object EventTime {
    private val canonical = Regex("""\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:\.\d{1,9})?(?:Z|[+-]\d{2}:\d{2})""")
    private val wallClockShape = Regex("""\d{4}-\d{2}-\d{2}T\d{2}:\d{2}""")
    private val wallClock = DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm").withResolverStyle(ResolverStyle.STRICT)
    private val santiago: ZoneId = ZoneId.of("America/Santiago")

    /**
     * Reads a zoneless `yyyy-MM-ddTHH:mm` wall time as America/Santiago local time. Returns null when the text has
     * another shape or an impossible date, and when the wall time does not identify exactly one instant (a clock
     * change makes it happen twice or never).
     */
    fun parseLocal(value: String): OffsetDateTime? {
        if (!wallClockShape.matches(value)) return null
        val local = try {
            LocalDateTime.parse(value, wallClock)
        } catch (_: DateTimeParseException) {
            return null
        }
        val offset = santiago.rules.getValidOffsets(local).singleOrNull() ?: return null
        return local.atOffset(offset)
    }

    fun parse(value: String): OffsetDateTime? {
        if (!canonical.matches(value)) return null
        return try {
            OffsetDateTime.parse(value)
        } catch (_: DateTimeParseException) {
            null
        }
    }
}
