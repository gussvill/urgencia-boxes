package dev.urgencia.app

import java.nio.file.Path
import kotlin.io.path.inputStream
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.yaml.snakeyaml.LoaderOptions
import org.yaml.snakeyaml.Yaml
import org.yaml.snakeyaml.constructor.SafeConstructor

/**
 * D1 and B7 are contract, documentation and fixture obligations of URG-001 (the behaviour with persistent state
 * is built in URG-005). These are fixture checks, not service behaviour: they tie the versioned scenario tables to
 * the numbers the contracts state. No service runs here.
 */
class ScenarioFixturesTest {
    private val contracts = Path.of(System.getProperty("publicContracts"))

    private fun table(name: String): List<Map<String, String>> {
        val lines = requireNotNull(javaClass.getResourceAsStream("/fixtures/$name")) { "missing fixture $name" }
            .use { it.readBytes().toString(Charsets.UTF_8) }
            .lines().filter { it.isNotBlank() }
        val header = lines.first().split(",")
        return lines.drop(1).map { row -> header.zip(row.split(",")).toMap() }
    }

    private fun advanceExampleSeconds(): Int {
        val yaml = Yaml(SafeConstructor(LoaderOptions().apply { isAllowDuplicateKeys = false }))
        val spec = contracts.resolve("urgencia.openapi.yaml").inputStream().use { yaml.load<Map<String, Any>>(it) }
        val post = ((spec["paths"] as Map<*, *>)["/api/v1/clock/advance"] as Map<*, *>)["post"] as Map<*, *>
        val json = ((post["requestBody"] as Map<*, *>)["content"] as Map<*, *>)["application/json"] as Map<*, *>
        return (json["example"] as Map<*, *>)["seconds"] as Int
    }

    private fun minutes(clock: String): Int = clock.substringBefore(":").toInt() * 60 + clock.substringAfter(":").toInt()

    @Test
    fun d1FixtureAdvancesAddUpToExactlySevenThousandTwoHundredSeconds() {
        val rows = table("d1-timeline.csv")
        val advances = rows.filter { it["action"] == "advance" }.map { it.getValue("seconds").toInt() }
        assertEquals(7200, advances.sum())
        assertEquals(advanceExampleSeconds(), advances.sum())
        assertTrue(advances.all { it in 1..86400 })
    }

    @Test
    fun d1FixtureRestartAndSecondArrivalFallInsideTheOutage() {
        val rows = table("d1-timeline.csv")
        fun clockOf(action: String) = rows.single { it["action"] == action }.getValue("clock")
        assertEquals("01:00", clockOf("outage_starts"))
        assertEquals("03:00", clockOf("outage_ends"))
        assertEquals("01:30", clockOf("restart"))
        assertEquals("02:00", clockOf("arrival"))
        assertEquals(7200, (minutes(clockOf("outage_ends")) - minutes(clockOf("outage_starts"))) * 60)
    }

    @Test
    fun d1FixtureClockAdvancesExactlyBySecondsBetweenSteps() {
        val rows = table("d1-timeline.csv")
        var clock = minutes(rows.first().getValue("clock")) * 60
        for (row in rows) {
            assertEquals(clock, minutes(row.getValue("clock")) * 60, "step ${row["step"]}")
            clock += row.getValue("seconds").toInt()
        }
    }

    @Test
    fun b7FixtureCoversAllEightTriplesOfRecoverableFailureAndTimeoutExactlyOnce() {
        val rows = table("b7-triples.csv")
        assertEquals(8, rows.size)
        assertEquals(
            listOf("FFF", "FFT", "FTF", "FTT", "TFF", "TFT", "TTF", "TTT"),
            rows.map { it.getValue("triple") },
        )
        rows.forEach { row ->
            val sends = listOf("send_1", "send_2", "send_3").map { row.getValue(it) }
            assertEquals(row.getValue("triple"), sends.joinToString(""))
            assertTrue(sends.all { it == "F" || it == "T" })
        }
    }

    @Test
    fun b7FixtureEveryTripleExpectsOneKeyAtMostThreeSendsOnePendingMarkerAndOneAlert() {
        table("b7-triples.csv").forEach { row ->
            val name = row.getValue("triple")
            assertTrue(row.getValue("sends").toInt() <= 3, name)
            assertEquals("true", row["same_key"], name)
            assertEquals("1", row["pending_markers"], name)
            assertEquals("1", row["alerts"], name)
            assertEquals("false", row["fourth_send"], name)
        }
    }
}
