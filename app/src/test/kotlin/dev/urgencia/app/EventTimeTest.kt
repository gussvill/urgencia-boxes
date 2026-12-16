package dev.urgencia.app

import java.time.OffsetDateTime
import java.time.ZoneOffset
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class EventTimeTest {
    @Test
    fun preservesTheSuppliedOffset() {
        val expected = OffsetDateTime.of(2026, 12, 16, 11, 5, 0, 0, ZoneOffset.ofHours(-3))
        assertEquals(expected, EventTime.parse("2026-12-16T11:05:00-03:00"))
    }

    @Test
    fun preservesFractionalSecondsInUtc() {
        val expected = OffsetDateTime.of(2026, 12, 16, 14, 5, 1, 125_000_000, ZoneOffset.UTC)
        assertEquals(expected, EventTime.parse("2026-12-16T14:05:01.125Z"))
    }

    @Test
    fun rejectsMalformedOffset() {
        assertNull(EventTime.parse("2026-12-16T11:05:00-0300"))
    }

    @Test
    fun rejectsImpossibleCalendarDate() {
        assertNull(EventTime.parse("2026-02-29T11:05:00-03:00"))
    }
}
