package dev.urgencia.app

import java.math.BigDecimal
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

/**
 * Contract: one parse of a JSONL line yields both the input wall time (provenance) and the normalised event, keeps
 * numeric properties exact, and consumes exactly one single-line JSON object without duplicate keys at any depth.
 * Reached through [AdapterBridge] so each test fails on its own while `JsonlEventAdapter.decode` does not exist.
 */
class ImportedEventTest {
    @Test
    fun keepsProvenanceAndExactNumericPropertiesInOnePass() {
        val result = requireNotNull(
            AdapterBridge.decode("""{"fecha_hora":"2026-12-16T11:05","n":0.1234567890123456789}"""),
        )
        assertEquals("2026-12-16T11:05", result.first)
        assertEquals("2026-12-16T11:05:00-03:00", result.second["fecha_hora"])
        assertEquals(BigDecimal("0.1234567890123456789"), result.second["n"])
    }

    @Test
    fun rejectsMultilineObjectsAndDuplicateNestedKeys() {
        for (separator in listOf("\r", "\n", "\r\n")) {
            assertNull(AdapterBridge.decode("{$separator\"fecha_hora\":\"2026-12-16T11:05\"}"), "separator ${separator.length}")
        }
        assertNull(AdapterBridge.decode("""{"fecha_hora":"2026-12-16T11:05","extra":{"n":0,"n":1}}"""))
    }
}
