package dev.urgencia.app

import java.math.BigDecimal
import java.security.MessageDigest
import java.time.OffsetDateTime
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.fail
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource

/**
 * Contract: JsonlEventAdapter turns exactly one JSONL line (zoneless `fecha_hora`, America/Santiago) into the
 * event object of the API schema (`fecha_hora` with seconds and explicit offset, format date-time) and returns
 * null for any line the adapter cannot normalise. All other properties pass through unchanged. The wall time
 * the line carried stays available for provenance, independently of the normalised value.
 */
class JsonlEventAdapterTest {
    private fun <T : Any> need(value: T?, what: String = "value"): T = value ?: error("unexpected null: $what")

    private fun fixtureBytes(name: String): ByteArray =
        requireNotNull(javaClass.getResourceAsStream("/fixtures/$name")) { "missing fixture $name" }
            .use { it.readBytes() }

    private fun fixture(name: String): List<String> =
        fixtureBytes(name).toString(Charsets.UTF_8).lines().filter { it.isNotEmpty() }

    @Test
    fun normalisesArrivalAndKeepsTheOtherProperties() {
        val event = AdapterBridge.normalizeLine(
            """{"event_id":"SYN-E001","paciente_id":"SYN-P001","tipo":"llegada","fecha_hora":"2026-12-16T11:05"}""",
        )
        assertEquals(
            mapOf(
                "event_id" to "SYN-E001",
                "paciente_id" to "SYN-P001",
                "tipo" to "llegada",
                "fecha_hora" to "2026-12-16T11:05:00-03:00",
            ),
            event,
        )
    }

    @Test
    fun keepsTriageCategoryAsAnInteger() {
        val event = need(
            AdapterBridge.normalizeLine(
                """{"event_id":"SYN-E002","paciente_id":"SYN-P001","tipo":"triage","fecha_hora":"2026-06-15T10:00","categoria":3}""",
            ),
        )
        assertEquals("2026-06-15T10:00:00-04:00", event["fecha_hora"])
        assertEquals(3, (event["categoria"] as Number).toInt())
    }

    @Test
    fun keepsTheBoxOfAnAttentionStart() {
        val event = need(
            AdapterBridge.normalizeLine(
                """{"event_id":"SYN-E004","paciente_id":"SYN-P001","tipo":"inicio_atencion","fecha_hora":"2026-12-16T12:00","box":"SYN-BOX-1"}""",
            ),
        )
        assertEquals("SYN-BOX-1", event["box"])
        assertEquals("2026-12-16T12:00:00-03:00", event["fecha_hora"])
    }

    @Test
    fun keepsUnknownAndUnicodeFieldsUnchanged() {
        val event = need(
            AdapterBridge.normalizeLine(
                """{"event_id":"SYN-E010","paciente_id":"SYN-P\u00e1","tipo":"llegada","fecha_hora":"2026-12-16T09:30","nota":"ñandú","extra":null}""",
            ),
        )
        assertEquals("SYN-Pá", event["paciente_id"])
        assertEquals("ñandú", event["nota"])
        assertTrue(event.containsKey("extra"))
        assertNull(event["extra"])
        assertEquals("2026-12-16T09:30:00-03:00", event["fecha_hora"])
    }

    @Test
    fun keepsBooleansDecimalsAndNestedValuesUnchanged() {
        val event = need(
            AdapterBridge.normalizeLine(
                """{"event_id":"SYN-E011","paciente_id":"SYN-P001","tipo":"llegada","fecha_hora":"2026-12-16T09:31","ok":true,"ratio":1.5,"detalle":{"a":[1,true,null,"x"]}}""",
            ),
        )
        assertEquals(true, event["ok"])
        assertEquals(1.5, (event["ratio"] as Number).toDouble(), 0.0)
        val items = (event["detalle"] as Map<*, *>)["a"] as List<*>
        assertEquals(4, items.size)
        assertEquals(1, (items[0] as Number).toInt())
        assertEquals(true, items[1])
        assertNull(items[2])
        assertEquals("x", items[3])
        assertEquals("2026-12-16T09:31:00-03:00", event["fecha_hora"])
    }

    @Test
    fun theNormalisedLineHasExactlyTheInputKeys() {
        val event = need(
            AdapterBridge.normalizeLine(
                """{"event_id":"SYN-E012","paciente_id":"SYN-P001","tipo":"triage","fecha_hora":"2026-12-16T09:32","categoria":2}""",
            ),
        )
        assertEquals(setOf("event_id", "paciente_id", "tipo", "fecha_hora", "categoria"), event.keys)
    }

    @Test
    fun normalisedTimeIsAcceptedByTheExplicitOffsetParser() {
        val event = need(
            AdapterBridge.normalizeLine(
                """{"event_id":"SYN-E001","paciente_id":"SYN-P001","tipo":"alta","fecha_hora":"2026-12-16T18:37"}""",
            ),
        )
        assertEquals(
            OffsetDateTime.parse("2026-12-16T18:37:00-03:00"),
            EventTime.parse(event["fecha_hora"] as String),
        )
    }

    @Test
    fun historicalWallTimeWithAnOffsetOfSecondsIsNormalisedToTheUtcWireGrammar() {
        // Santiago mean time in 1900 was UTC-04:42:45, an offset with seconds that the wire grammar does not allow.
        // The same instant is written in UTC (17:30 + 04:42:45 = 22:12:45Z); the wall time stays as received.
        val line = """{"event_id":"SYN-H1900","paciente_id":"SYN-P001","tipo":"llegada","fecha_hora":"1900-01-12T17:30"}"""
        val decoded = need(JsonlEventAdapter.decode(line), "1900 line")
        assertEquals("1900-01-12T17:30", decoded.wallTime)
        assertEquals("1900-01-12T22:12:45Z", decoded.event["fecha_hora"])
        val parsed = requireNotNull(EventTime.parse(decoded.event["fecha_hora"] as String)) { "DTO time not parseable" }
        assertEquals(-2207958435L, parsed.toEpochSecond())
        assertEquals(setOf("event_id", "paciente_id", "tipo", "fecha_hora"), decoded.event.keys)
    }

    @Test
    fun theOffsetGrammarStaysStrictForOffsetsWithSeconds() {
        assertNull(EventTime.parse("1900-01-12T17:30:00-04:42:45"))
        assertEquals(
            OffsetDateTime.parse("1900-01-12T22:12:45Z"),
            EventTime.parse("1900-01-12T22:12:45Z"),
        )
    }

    // An import line may also carry the offset of Santiago at its instant. It is the same event as its wall time.

    private fun arrivalAt(time: String) = """{"event_id":"SYN-O1","paciente_id":"SYN-P001","tipo":"llegada","fecha_hora":"$time"}"""

    @ParameterizedTest(name = "{0} is {1}")
    @CsvSource(
        "2026-12-16T00:00:00-03:00, 2026-12-16T00:00",
        "2026-12-16T11:05:00.000-03:00, 2026-12-16T11:05",
        "2026-06-15T10:00:00-04:00, 2026-06-15T10:00",
        "2026-04-04T22:59:00-03:00, 2026-04-04T22:59",
        "2026-09-06T01:00:00-03:00, 2026-09-06T01:00",
    )
    fun theOffsetOfSantiagoAtThatInstantIsAcceptedAsTheSameEventAsItsWallTime(withOffset: String, wallTime: String) {
        val zoneless = need(AdapterBridge.normalizeLine(arrivalAt(wallTime)), wallTime)
        val decoded = need(AdapterBridge.decode(arrivalAt(withOffset)), withOffset)
        assertEquals(zoneless, decoded.second)
        assertEquals(withOffset, decoded.first, "the provenance keeps the text as received")
    }

    @Test
    fun theOffsetTellsApartTheTwoInstantsOfAWallTimeThatTheClockRepeats() {
        assertNull(AdapterBridge.normalizeLine(arrivalAt("2026-04-04T23:30")), "without a zone it is two instants")
        val summer = need(AdapterBridge.normalizeLine(arrivalAt("2026-04-04T23:30:00-03:00")))
        val winter = need(AdapterBridge.normalizeLine(arrivalAt("2026-04-04T23:30:00-04:00")))
        assertEquals("2026-04-04T23:30:00-03:00", summer["fecha_hora"])
        assertEquals("2026-04-04T23:30:00-04:00", winter["fecha_hora"])
    }

    @ParameterizedTest(name = "refuses [{0}]")
    @ValueSource(
        strings = [
            "2026-12-16T00:00:00-04:00",
            "2026-06-15T10:00:00-03:00",
            "2026-12-16T03:00:00Z",
            "2026-12-16T03:00:00+00:00",
            "2026-12-16T00:00:00+03:00",
            "2026-09-06T00:30:00-04:00",
            "2026-09-06T00:30:00-03:00",
            "2026-12-16T00:00-03:00",
            "2026-12-16T00:00:00-03",
            "2026-12-16 00:00:00-03:00",
        ],
    )
    fun anotherOffsetOrAnotherShapeOfTheTimeIsRefused(time: String) {
        assertNull(AdapterBridge.normalizeLine(arrivalAt(time)))
        assertNull(EventTime.parseImport(time))
    }

    /** The zoneless form reads as it did: every wall time of a year, clock changes included, gives what parseLocal gives. */
    @Test
    fun theZonelessFormIsReadAsBefore() {
        var wall = java.time.LocalDateTime.parse("2026-01-01T00:00")
        val end = java.time.LocalDateTime.parse("2027-01-01T00:00")
        var refused = 0
        while (wall < end) {
            val text = wall.toString()
            val local = AdapterBridge.parseLocal(text)
            assertEquals(local, EventTime.parseImport(text), text)
            if (local == null) refused++
            wall = wall.plusMinutes(15)
        }
        assertEquals(8, refused, "the four repeated and the four missing quarters of an hour of 2026")
    }

    private val hostileHead = """{"event_id":"SYN-H","paciente_id":"SYN-P","tipo":"llegada","fecha_hora":"2026-12-16T11:05","""

    private fun withMeta(value: String): String = hostileHead + "\"m\":" + value + "}"

    private fun withTime(raw: String): String = """{"event_id":"SYN-H","paciente_id":"SYN-P","tipo":"llegada","fecha_hora":$raw}"""

    /** Runs the decoder and reports which synthetic case made it throw, so no failure is hidden or merged. */
    private fun decodeOrReport(name: String, line: String): ImportedEvent? =
        try {
            JsonlEventAdapter.decode(line)
        } catch (failure: Throwable) {
            fail<ImportedEvent>("decode threw ${failure.javaClass.name} for case '$name'", failure)
        }

    @Test
    fun hostileMetadataWithAValidTimeIsRejectedWithoutThrowing() {
        val valid = withMeta("1")
        val cases = linkedMapOf(
            "exponent beyond BigDecimal range" to withMeta("1e99999999999"),
            "negative exponent beyond BigDecimal range" to withMeta("1e-99999999999"),
            "1500 digit integer" to withMeta("1" + "0".repeat(1499)),
            "1500 digit decimal" to withMeta("0." + "1".repeat(1500)),
            "2000 nested arrays" to withMeta("[".repeat(2000) + "0" + "]".repeat(2000)),
            "2000 nested objects" to withMeta("{\"a\":".repeat(2000) + "0" + "}".repeat(2000)),
            "truncated exponent" to withMeta("1e+"),
            "truncated exponent at the end of the line" to hostileHead + "\"m\":1e+",
            "malformed array" to withMeta("[1,]"),
            "trailing closing brace" to valid + "}",
            "trailing hostile number" to "$valid 1e99999999999",
            "trailing open bracket" to "$valid[",
        )
        for ((name, line) in cases) {
            assertNull(decodeOrReport(name, line), name)
        }
    }

    @Test
    fun wrongTypesForTheTimeAreRejectedWithoutThrowing() {
        val cases = linkedMapOf(
            "number" to "1765893900",
            "decimal" to "1.5",
            "huge exponent" to "1e99999999999",
            "boolean" to "true",
            "null" to "null",
            "array" to "[\"2026-12-16T11:05\"]",
            "object" to "{\"v\":\"2026-12-16T11:05\"}",
            "lone surrogate" to "\"\\ud800\"",
            "time followed by a lone surrogate" to "\"2026-12-16T11:05\\ud800\"",
        )
        for ((name, raw) in cases) {
            assertNull(decodeOrReport(name, withTime(raw)), name)
        }
    }

    @Test
    fun anEscapedLoneSurrogateInMetadataKeepsTheOriginalCodeUnit() {
        val result = need(decodeOrReport("lone surrogate metadata", withMeta("\"\\ud800\"")), "lone surrogate metadata")
        assertEquals(0xd800, (result.event["m"] as String).single().code)
        assertEquals("2026-12-16T11:05", result.wallTime)
        val time = result.event["fecha_hora"] as String
        assertEquals("2026-12-16T11:05:00-03:00", time)
        assertNotNull(EventTime.parse(time))
    }

    @Test
    fun anEscapedSurrogatePairInMetadataKeepsTheWholeCodePoint() {
        val result = need(decodeOrReport("paired surrogate metadata", withMeta("\"\\ud835\\udd18\"")), "paired surrogate metadata")
        assertEquals(String(Character.toChars(0x1d518)), result.event["m"])
        assertEquals("2026-12-16T11:05", result.wallTime)
        assertEquals("2026-12-16T11:05:00-03:00", result.event["fecha_hora"])
    }

    @Test
    fun aValidDecimalKeepsItsExactPrecision() {
        val result = need(decodeOrReport("1.25e-2", withMeta("1.25e-2")), "1.25e-2")
        assertEquals(BigDecimal("0.0125"), result.event["m"])
        assertEquals("2026-12-16T11:05:00-03:00", result.event["fecha_hora"])
    }

    @Test
    fun provenanceKeepsTheInputWallTimeWhileTheDtoCarriesTheOffset() {
        val line = """{"event_id":"SYN-E001","paciente_id":"SYN-P001","tipo":"llegada","fecha_hora":"2026-06-15T10:00"}"""
        assertEquals("2026-06-15T10:00", AdapterBridge.originalWallTime(line))
        assertEquals("2026-06-15T10:00:00-04:00", need(AdapterBridge.normalizeLine(line))["fecha_hora"])
    }

    @Test
    fun provenanceIsAbsentForARejectedLine() {
        assertNull(AdapterBridge.originalWallTime("""{"event_id":"SYN-R","fecha_hora":"2026-12-16T11:05:00"}"""))
    }

    @ParameterizedTest(name = "rejects line [{0}]")
    @ValueSource(
        strings = [
            "",
            "   ",
            "{",
            "[]",
            "null",
            "\"text\"",
            """{"event_id":"SYN-R","paciente_id":"SYN-P","tipo":"llegada"}""",
            """{"event_id":"SYN-R","paciente_id":"SYN-P","tipo":"llegada","fecha_hora":null}""",
            """{"event_id":"SYN-R","paciente_id":"SYN-P","tipo":"llegada","fecha_hora":1765893900}""",
            """{"event_id":"SYN-R","paciente_id":"SYN-P","tipo":"llegada","fecha_hora":"2026-12-16T11:05:00"}""",
            """{"event_id":"SYN-R","paciente_id":"SYN-P","tipo":"llegada","fecha_hora":"2026-12-16T11:05-03:00"}""",
            """{"event_id":"SYN-R","paciente_id":"SYN-P","tipo":"llegada","fecha_hora":"2026-12-16T11:05Z"}""",
            """{"event_id":"SYN-R","paciente_id":"SYN-P","tipo":"llegada","fecha_hora":"2026-02-30T11:05"}""",
            """{"event_id":"SYN-R","paciente_id":"SYN-P","tipo":"llegada","fecha_hora":"2026-04-04T23:30"}""",
            """{"event_id":"SYN-R","paciente_id":"SYN-P","tipo":"llegada","fecha_hora":"2026-09-06T00:30"}""",
            """{"event_id":"SYN-R","paciente_id":"SYN-P","tipo":"llegada","fecha_hora":"2026-12-16T11:05"} {"x":1}""",
            """{"event_id":"SYN-R","paciente_id":"SYN-P","tipo":"llegada","fecha_hora":"2026-12-16T11:05"}{"x":1}""",
            """{"event_id":"SYN-R","paciente_id":"SYN-P","tipo":"llegada","fecha_hora":"2026-12-16T11:05"},""",
            "{\"event_id\":\"SYN-R\",\"paciente_id\":\"SYN-P\",\"tipo\":\"llegada\",\"fecha_hora\":\"2026-12-16T11:05\"}\n{\"event_id\":\"SYN-S\"}",
            """[{"event_id":"SYN-R","paciente_id":"SYN-P","tipo":"llegada","fecha_hora":"2026-12-16T11:05"}]""",
            """{"event_id":"SYN-R","event_id":"SYN-S","paciente_id":"SYN-P","tipo":"llegada","fecha_hora":"2026-12-16T11:05"}""",
            """{"event_id":"SYN-R","paciente_id":"SYN-P","tipo":"llegada","fecha_hora":"2026-12-16T11:05","fecha_hora":"2026-12-16T11:06"}""",
        ],
    )
    fun rejectsUnusableLines(line: String) {
        assertNull(AdapterBridge.normalizeLine(line))
    }

    @Test
    fun syntheticDayNormalisesEveryLineInOrder() {
        val lines = fixture("synthetic-day.jsonl")
        assertEquals(6, lines.size)
        val events = lines.map { need(AdapterBridge.normalizeLine(it), it) }
        assertEquals(listOf("SYN-E001", "SYN-E002", "SYN-E003", "SYN-E004", "SYN-E005", "SYN-E006"), events.map { it["event_id"] })
        val instants = events.map { need(EventTime.parse(it["fecha_hora"] as String), it.toString()) }
        assertEquals(instants.sorted(), instants)
        assertEquals("2026-12-16T12:00:00-03:00", events[4]["fecha_hora"])
        assertEquals("2026-12-16T18:37:00-03:00", events[5]["fecha_hora"])
    }

    @Test
    fun syntheticRejectsAreAllRejected() {
        val lines = fixture("synthetic-rejects.jsonl")
        assertEquals(7, lines.size)
        lines.forEach { assertNull(AdapterBridge.normalizeLine(it), it) }
    }

    @Test
    fun syntheticDataIsSeparateFromTheOfficialDay() {
        val official = "d761bac06bd5575e1243024000c818ae117b76e87e60a0543196bd2ac35a85e7"
        for (name in listOf("synthetic-day.jsonl", "synthetic-rejects.jsonl")) {
            val bytes = fixtureBytes(name)
            val digest = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
            assertNotEquals(official, digest, name)
            assertTrue(fixture(name).size < 311, name)
            assertTrue(fixture(name).all { it.contains("SYN-") }, name)
        }
    }
}
