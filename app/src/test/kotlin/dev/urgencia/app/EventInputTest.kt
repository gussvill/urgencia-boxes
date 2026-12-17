package dev.urgencia.app

import java.time.Instant
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

/** The event schema of the public contract, checked on the JSON a client sends (E2). */
class EventInputTest {
    private fun event(json: String): IncomingEvent? = EventInput.fields(json)?.let(EventInput::event)

    private val arrival = """{"event_id":"EV-1","paciente_id":"PAC-1","tipo":"llegada","fecha_hora":"2026-12-16T10:00:00-03:00"}"""

    private fun triage(category: String) =
        """{"event_id":"EV-2","paciente_id":"PAC-1","tipo":"triage","fecha_hora":"2026-12-16T10:05:00-03:00","categoria":$category}"""

    private fun start(box: String) =
        """{"event_id":"EV-3","paciente_id":"PAC-1","tipo":"inicio_atencion","fecha_hora":"2026-12-16T10:10:00-03:00","box":$box}"""

    @Test
    fun anArrivalWithTheFourCommonFieldsIsRead() {
        val read = event(arrival)

        assertEquals(IncomingEvent("EV-1", "PAC-1", EventKind.ARRIVAL, Instant.parse("2026-12-16T13:00:00Z"), null, null), read)
    }

    @Test
    fun everyKindOfEventIsRead() {
        val discharge = arrival.replace("llegada", "alta").replace("EV-1", "EV-4")
        val hospitalization = arrival.replace("llegada", "hospitalizacion")

        assertEquals(EventKind.DISCHARGE, event(discharge)?.kind)
        assertEquals(EventKind.HOSPITALIZATION, event(hospitalization)?.kind)
        assertEquals(3, event(triage("3"))?.category)
        assertEquals("BOX-1", event(start("\"BOX-1\""))?.box)
    }

    @Test
    fun theCategoryMustBeAnIntegerFromOneToFive() {
        for (category in listOf("1", "5")) assertNotNull(event(triage(category)))
        for (category in listOf("0", "6", "-1", "3.0", "3.5", "\"3\"", "null", "true", "[3]")) {
            assertNull(event(triage(category)), category)
        }
        assertNull(event(triage("3").replace(",\"categoria\":3", "")))
    }

    @Test
    fun aCareStartNeedsABoxOfOneToTwoHundredFiftySixCharacters() {
        assertNotNull(event(start("\"" + "b".repeat(256) + "\"")))
        assertNotNull(event(start("\"Box ñ 1\"")))
        for (box in listOf("\"\"", "\"" + "b".repeat(257) + "\"", "null", "7", "\"a\\nb\"", "\"a\\u0000b\"", "\"\\ud800\"")) {
            assertNull(event(start(box)), box)
        }
        assertNull(event(start("\"BOX-1\"").replace(",\"box\":\"BOX-1\"", "")))
    }

    @Test
    fun aFieldOfAnotherKindOfEventIsRefused() {
        assertNull(event(arrival.replace("}", ",\"categoria\":3}")))
        assertNull(event(arrival.replace("}", ",\"box\":\"BOX-1\"}")))
        assertNull(event(triage("3").replace("}", ",\"box\":\"BOX-1\"}")))
        assertNull(event(start("\"BOX-1\"").replace("}", ",\"categoria\":3}")))
        assertNull(event(arrival.replace("}", ",\"extra\":1}")))
    }

    @Test
    fun aMissingOrWronglyTypedCommonFieldIsRefused() {
        for (field in listOf("event_id", "paciente_id", "tipo", "fecha_hora")) {
            assertNull(event(arrival.replace(Regex("\"$field\":\"[^\"]*\",?"), "").replace(",}", "}")), field)
            assertNull(event(arrival.replace(Regex("\"$field\":\"[^\"]*\""), "\"$field\":7")), field)
        }
        assertNull(event(arrival.replace("llegada", "salida")))
    }

    @Test
    fun identifiersUseTheContractCharactersAndLength() {
        assertNotNull(event(arrival.replace("EV-1", "A_b-9".repeat(25) + "abc")))
        assertNull(event(arrival.replace("EV-1", "A".repeat(129))))
        for (id in listOf("", "EV 1", "EV.1", "EV/1", "é")) {
            assertNull(event(arrival.replace("\"EV-1\"", "\"$id\"")), id)
            assertNull(event(arrival.replace("\"PAC-1\"", "\"$id\"")), id)
        }
    }

    @Test
    fun theTimeNeedsAnExplicitOffsetAndKeepsMicroseconds() {
        assertEquals(Instant.parse("2026-12-16T10:00:00Z"), event(arrival.replace("-03:00", "Z"))?.at)
        assertEquals(Instant.parse("2026-12-16T08:00:00Z"), event(arrival.replace("-03:00", "+02:00"))?.at)
        assertEquals(
            Instant.parse("2026-12-16T13:00:00.123456Z"),
            event(arrival.replace("00-03:00", "00.1234567-03:00"))?.at,
        )
        for (time in listOf("2026-12-16T10:00", "2026-12-16 10:00:00-03:00", "2026-13-16T10:00:00Z", "yesterday")) {
            assertNull(event(arrival.replace("2026-12-16T10:00:00-03:00", time)), time)
        }
    }

    @Test
    fun theTimeMustFallInTheYearsOneToNineThousandNineHundredNinetyNineOfTheHistory() {
        val time = "2026-12-16T10:00:00-03:00"
        for (inside in listOf("0001-01-01T00:00:00Z", "0001-01-01T00:00:00+00:00", "9999-12-31T00:00:00Z", "9999-12-30T23:59:59-03:00")) {
            assertNotNull(event(arrival.replace(time, inside)), inside)
        }
        // Each of these falls in year 0 or in year 10000 once it is written back in the time of the history.
        for (outside in listOf("0000-12-31T23:59:59Z", "0000-01-01T00:00:00+18:00", "9999-12-31T23:59:59-18:00")) {
            assertNull(event(arrival.replace(time, outside)), outside)
        }
    }

    @Test
    fun aBodyThatIsNotExactlyOneObjectWithoutRepeatedKeysIsMalformed() {
        for (body in listOf("", "[]", "null", "7", "\"text\"", "{", "{} {}", "{}x", """{"a":1,"a":2}""", "{'a':1}")) {
            assertNull(EventInput.fields(body), body)
        }
        assertEquals(emptyMap<String, Any?>(), EventInput.fields("{}"))
    }
}
