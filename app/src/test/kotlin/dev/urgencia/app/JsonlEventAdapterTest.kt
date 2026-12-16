package dev.urgencia.app

import java.security.MessageDigest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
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
        assertNotNull(EventTime.parse(event["fecha_hora"] as String))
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
