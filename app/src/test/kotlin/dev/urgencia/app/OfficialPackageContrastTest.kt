package dev.urgencia.app

import java.io.File
import java.time.Instant
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import tools.jackson.databind.json.JsonMapper

/**
 * Optional contrast of the engine with the day of events of the official package. The two files are read from the
 * paths in `URGENCY_OFFICIAL_EVENTS` (the JSONL of events) and `URGENCY_OFFICIAL_EXAMPLES` (the acceptance examples);
 * without both variables the tests are skipped, so nothing of the package is kept in the repository. Each line goes
 * through the adapter and the processor in file order, as one request each, and the counts and the identifiers of the
 * cut and of the whole day are compared with the figures of the package and with a count taken from the raw lines.
 */
class OfficialPackageContrastTest {
    private val session = "a".repeat(64)
    private val run = "run-official"
    private val eventsPath = System.getenv("URGENCY_OFFICIAL_EVENTS")?.takeIf { it.isNotBlank() }
    private val examplesPath = System.getenv("URGENCY_OFFICIAL_EXAMPLES")?.takeIf { it.isNotBlank() }
    private val store = EventProcessorTest.MemoryStore().also { it.directory.add(session, run) }
    private val processor = EventProcessor(store, EventScenariosTest.Ticking(Instant.parse("2026-12-17T12:00:00Z")))

    private class Day(val lines: List<String>, val example: Map<*, *>)

    private fun day(): Day {
        assumeTrue(eventsPath != null && examplesPath != null, "URGENCY_OFFICIAL_EVENTS and URGENCY_OFFICIAL_EXAMPLES name the files of the package")
        val lines = File(requireNotNull(eventsPath)).readLines().filter { it.isNotBlank() }
        val document = JsonMapper().readValue(File(requireNotNull(examplesPath)).readText(), Map::class.java)
        return Day(lines, document["dia_completo"] as Map<*, *>)
    }

    private fun replay(lines: List<String>) {
        lines.forEachIndexed { index, line ->
            val fields = requireNotNull(JsonlEventAdapter.normalizeLine(line)) { "line ${index + 1} is not an event" }
            val event = requireNotNull(EventInput.event(fields)) { "line ${index + 1} is outside the schema" }
            assertEquals(200, processor.record(session, "line-$index", event).status, "line ${index + 1}")
        }
    }

    /** The lines of a cut taken from the file alone: up to the first one that takes the running maximum past it. */
    private fun linesUpTo(lines: List<String>, cutoff: Instant): List<String> {
        var latest = Instant.MIN
        return lines.takeWhile { line ->
            latest = maxOf(latest, requireNotNull(EventTime.parseLocal(requireNotNull(JsonlEventAdapter.originalWallTime(line)))).toInstant())
            latest <= cutoff
        }
    }

    /** The identifiers of the lines that repeat an earlier line of the same event, in file order. */
    private fun repeatsIn(lines: List<String>): List<String> {
        val seen = HashMap<String, Map<String, Any?>>()
        return lines.mapNotNull { line ->
            val event = requireNotNull(JsonlEventAdapter.normalizeLine(line))
            val id = event["event_id"] as String
            when (seen[id]) {
                null -> {
                    seen[id] = event
                    null
                }
                event -> id
                else -> null
            }
        }
    }

    private fun ids(rows: List<StoredEvent>, outcome: Outcome): List<String> = rows.filter { it.outcome == outcome }.map { it.eventId }

    @Test
    fun theNoonCutHasTheFiguresOfTheOfficialExample() {
        val day = day()
        val cutoff = requireNotNull(EventTime.parseLocal(day.example["corte"] as String)).toInstant()
        replay(day.lines)

        val cut = processor.cut(run, cutoff)

        assertEquals(161, (day.example["eventos_hasta_el_corte"] as Number).toInt())
        assertEquals(161, cut.size)
        assertEquals(5, (day.example["duplicados_ignorados"] as Number).toInt())
        assertEquals(5, ids(cut, Outcome.DUPLICATE).size)
        assertEquals(152, ids(cut, Outcome.ACCEPTED).size)
        assertEquals(day.example["rechazados"], ids(cut, Outcome.REJECTED))
        val before = linesUpTo(day.lines, cutoff)
        assertEquals(before.size, cut.size)
        assertEquals(repeatsIn(before), ids(cut, Outcome.DUPLICATE))
        // The README records 15 overlaps of a box until noon, and 41 in the whole day below.
        assertEquals(15, cut.count { it.holder == false })
    }

    @Test
    fun theWholeDayHasTheTotalsOfTheOfficialFile() {
        val day = day()
        replay(day.lines)

        val all = processor.cut(run, Instant.parse("2026-12-17T03:00:00Z"))

        assertEquals(311, day.lines.size)
        assertEquals(311, all.size)
        assertEquals(298, ids(all, Outcome.ACCEPTED).size)
        assertEquals(9, ids(all, Outcome.DUPLICATE).size)
        assertEquals(repeatsIn(day.lines), ids(all, Outcome.DUPLICATE))
        assertEquals(4, ids(all, Outcome.REJECTED).size)
        // No later rejection: the four of the example are all there is in the day.
        assertEquals(day.example["rechazados"], ids(all, Outcome.REJECTED))
        assertEquals(41, all.count { it.holder == false })
        assertEquals(day.lines.map { (JsonlEventAdapter.normalizeLine(it)!!["event_id"] as String) }, all.map { it.eventId })
    }
}
