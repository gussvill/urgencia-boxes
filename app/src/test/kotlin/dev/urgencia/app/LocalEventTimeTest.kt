package dev.urgencia.app

import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import kotlin.random.Random
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource

/**
 * Contract: the challenge JSONL carries `fecha_hora` without zone as `YYYY-MM-DDTHH:mm`, read as
 * America/Santiago local time (contracts/urgencia.openapi.yaml, operation importEvents).
 * Expected offsets come from the Chilean rules: -03:00 in summer time, -04:00 in winter time.
 * The 2026 transitions are: summer time ends on Sunday 2026-04-05 at 00:00 (-03:00), when clocks return to
 * Saturday 23:00 (-04:00), so 2026-04-04T23:00..23:59 happens twice; winter time ends on Sunday
 * 2026-09-06 at 00:00 (-04:00), when clocks jump to 01:00 (-03:00), so 2026-09-06T00:00..00:59 never happens.
 */
class LocalEventTimeTest {
    @ParameterizedTest(name = "{0} -> {1}")
    @CsvSource(
        "2026-12-16T11:05, 2026-12-16T11:05:00-03:00",
        "2026-12-16T12:00, 2026-12-16T12:00:00-03:00",
        "2026-12-16T18:37, 2026-12-16T18:37:00-03:00",
        "2026-12-16T00:00, 2026-12-16T00:00:00-03:00",
        "2026-12-16T23:59, 2026-12-16T23:59:00-03:00",
        "2026-06-15T10:00, 2026-06-15T10:00:00-04:00",
        "2028-02-29T23:59, 2028-02-29T23:59:00-03:00",
        "2026-04-04T22:59, 2026-04-04T22:59:00-03:00",
        "2026-04-05T00:00, 2026-04-05T00:00:00-04:00",
        "2026-09-05T23:59, 2026-09-05T23:59:00-04:00",
        "2026-09-06T01:00, 2026-09-06T01:00:00-03:00",
    )
    fun interpretsZonelessTimeAsSantiagoLocalTime(input: String, expected: String) {
        val parsed = AdapterBridge.parseLocal(input)
        assertEquals(OffsetDateTime.parse(expected), parsed)
        assertEquals(OffsetDateTime.parse(expected).offset, parsed!!.offset)
    }

    @Test
    fun noonCutMatchesTheOfficialSnapshotInstant() {
        assertEquals(OffsetDateTime.parse("2026-12-16T12:00:00-03:00"), AdapterBridge.parseLocal("2026-12-16T12:00"))
    }

    @Test
    fun finalCutMatchesTheOfficialSnapshotInstant() {
        assertEquals(OffsetDateTime.parse("2026-12-16T18:37:00-03:00"), AdapterBridge.parseLocal("2026-12-16T18:37"))
    }

    @Test
    fun instantsAroundNoonOrderCorrectly() {
        val noon = OffsetDateTime.parse("2026-12-16T12:00:00-03:00")
        assertEquals(0, AdapterBridge.parseLocal("2026-12-16T12:00")!!.compareTo(noon))
        assertTrue(AdapterBridge.parseLocal("2026-12-16T12:01")!!.isAfter(noon))
        assertTrue(AdapterBridge.parseLocal("2026-12-16T11:59")!!.isBefore(noon))
    }

    @ParameterizedTest(name = "rejects [{0}]")
    @ValueSource(
        strings = [
            "",
            " ",
            "2026-12-16",
            "2026-12-16T11:05:00",
            "2026-12-16T11:05:00.000",
            "2026-12-16T11:05Z",
            "2026-12-16T11:05-03:00",
            "2026-12-16T11:05+00:00",
            "2026-12-16T11:05:00-03:00",
            "2026-12-16 11:05",
            "2026-12-16t11:05",
            "2026-12-16T1:05",
            "2026-12-16T11:5",
            "2026-13-01T10:00",
            "2026-12-32T10:00",
            "2026-02-29T10:00",
            "2026-12-16T24:00",
            "2026-12-16T11:60",
            " 2026-12-16T11:05",
            "2026-12-16T11:05 ",
            "2026-12-16T11:05\n",
            "2026-12-16T11:05\r",
            "2026-12-16T11:05\n2026-12-16T11:06",
            "16/12/2026 11:05",
            "not-a-date",
            "２０２６-12-16T11:05",
        ],
    )
    fun rejectsEverythingThatIsNotAZonelessMinutePrecisionTime(input: String) {
        assertNull(AdapterBridge.parseLocal(input))
    }

    @ParameterizedTest(name = "rejects ambiguous wall time [{0}]")
    @ValueSource(strings = ["2026-04-04T23:00", "2026-04-04T23:30", "2026-04-04T23:59"])
    fun rejectsWallTimeThatHappensTwice(input: String) {
        assertNull(AdapterBridge.parseLocal(input))
    }

    @ParameterizedTest(name = "rejects nonexistent wall time [{0}]")
    @ValueSource(strings = ["2026-09-06T00:00", "2026-09-06T00:30", "2026-09-06T00:59"])
    fun rejectsWallTimeThatNeverHappens(input: String) {
        assertNull(AdapterBridge.parseLocal(input))
    }

    @Test
    fun explicitOffsetParserStillRejectsZonelessTime() {
        assertNull(EventTime.parse("2026-12-16T11:05"))
        assertNull(EventTime.parse("2026-12-16T11:05:00"))
    }

    @Test
    fun localReadingRoundTripsAcrossSummerAndWinter() {
        val seed = 20261216L
        println("LocalEventTimeTest seed=$seed")
        val random = Random(seed)
        val santiago = ZoneId.of("America/Santiago")
        val format = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm")
        // January-March (summer time) and May-August (winter time), away from the April and September transitions.
        val months = listOf(1, 2, 3, 5, 6, 7, 8)
        repeat(300) {
            val local = LocalDateTime.of(
                2026, months.random(random), random.nextInt(1, 29), random.nextInt(0, 24), random.nextInt(0, 60),
            )
            val text = local.format(format)
            val parsed = AdapterBridge.parseLocal(text) ?: error("seed=$seed input=$text was rejected")
            val summer = local.monthValue <= 3
            assertEquals(ZoneOffset.ofHours(if (summer) -3 else -4), parsed.offset, "seed=$seed input=$text")
            assertEquals(local, parsed.atZoneSameInstant(santiago).toLocalDateTime(), "seed=$seed input=$text")
            assertEquals(text, parsed.format(format), "seed=$seed input=$text")
        }
    }
}
