package dev.urgencia.app

import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

/**
 * URG-001, acceptance 1: the five supplied files are kept as a reference manifest (name and SHA-256) in the
 * project documentation, and the documentation states the two cuts, the complete day, D1, B7 and D2. The
 * documentation is the repository README.md plus any Markdown file under docs/ (the QA folder docs/qa is
 * excluded so that test notes never satisfy the check). The five files themselves must never be in the checkout.
 * The digests and counts come from the brief of URG-001 (private verifier), not from any file of this repository.
 */
class ReferenceDocumentationTest {
    private val root: Path = Path.of(System.getProperty("publicContracts")).parent

    private val manifest = listOf(
        "LEEME.txt" to "da6dea7778281f07e4613d8fce83428342c5041f9af866835f8b62a4042bdcd5",
        "ejemplos_aceptacion.json" to "96b75c75c430c0f2079fed652e9558d5907a473ff77969c4dfb68ac4bd23657f",
        "eventos.jsonl" to "d761bac06bd5575e1243024000c818ae117b76e87e60a0543196bd2ac35a85e7",
        "sistema_camas_simulado.md" to "c54aad37d42c45385d31ad129bd87c30e96567921f064f3393eadd5e9d9b808b",
        "tiempos_objetivo.json" to "2b904cf322d890bfc8d729b11b1651f5b28957016ac33748d19a390c0864c487",
    )

    private fun documentFiles(): List<Path> {
        val files = mutableListOf(root.resolve("README.md"))
        val docs = root.resolve("docs")
        if (Files.isDirectory(docs)) {
            Files.walk(docs).use { stream ->
                stream.filter { Files.isRegularFile(it) && it.toString().endsWith(".md") && !it.startsWith(docs.resolve("qa")) }
                    .forEach { files.add(it) }
            }
        }
        return files.filter { Files.isRegularFile(it) }
    }

    private fun documentation(): String = documentFiles().joinToString("\n") { Files.readString(it) }

    @ParameterizedTest(name = "manifest row {0}")
    @ValueSource(strings = ["LEEME.txt", "ejemplos_aceptacion.json", "eventos.jsonl", "sistema_camas_simulado.md", "tiempos_objetivo.json"])
    fun documentationKeepsEachSuppliedFileNextToItsDigest(name: String) {
        val digest = manifest.toMap().getValue(name)
        val rows = documentFiles().flatMap { Files.readAllLines(it) }.filter { it.contains(name) }
        assertTrue(rows.any { it.contains(digest) }, "no documentation line carries both '$name' and its SHA-256")
    }

    @Test
    fun manifestHasExactlyTheFiveSuppliedFiles() {
        assertEquals(5, manifest.map { it.first }.toSet().size)
        assertEquals(5, manifest.map { it.second }.toSet().size)
        assertTrue(manifest.all { it.second.matches(Regex("[0-9a-f]{64}")) })
    }

    @ParameterizedTest(name = "documented figure {0}")
    @ValueSource(
        strings = [
            // Noon cut (12:00 inclusive): 161 records, 152 accepted, 5 duplicate, 4 rejected, 25 waiting.
            "161", "152", "25",
            // Complete day (last real entry 18:37): 311 records, 298 accepted, 9 duplicate, 102 patients, 46 waiting.
            "311", "298", "102", "46", "18:37", "12:00",
            // D1: exactly 7200 s of outage 01:00-03:00, restart at 01:30, another arrival at 02:00.
            "7200", "01:30", "02:00",
        ],
    )
    fun documentationStatesTheCutsAndTheCompleteDay(figure: String) {
        val pattern = Regex("(?<![\\w:.-])" + Regex.escape(figure) + "(?![\\w])")
        assertTrue(pattern.containsMatchIn(documentation()), "documentation does not state '$figure'")
    }

    @ParameterizedTest(name = "documented reference figure {0}")
    @ValueSource(
        strings = [
            // 11:05 reference: eight input events for four visits, ascending priority PAC-103, PAC-104, PAC-101, PAC-102.
            "11:05", "PAC-101", "PAC-102", "PAC-103", "PAC-104",
            // PAC-104 moves from C4 to C3 at 245 minutes, strictly over the 240 minute threshold.
            "245", "240",
            // Historical assignment overlaps kept as observations: 15 by noon and 41 over the full period.
            "15", "41",
        ],
    )
    fun documentationStatesTheElevenOhFiveReferenceAndTheObservedOverlaps(figure: String) {
        val pattern = Regex("(?<![\\w:.-])" + Regex.escape(figure) + "(?![\\w])")
        assertTrue(pattern.containsMatchIn(documentation()), "documentation does not state '$figure'")
    }

    @ParameterizedTest(name = "documented scenario {0}")
    @ValueSource(strings = ["D1", "B7", "D2"])
    fun documentationNamesTheDiscrepancyAndScenarioIdentifiers(id: String) {
        assertTrue(Regex("(?<![\\w-])$id(?![\\w])").containsMatchIn(documentation()), "documentation does not name $id")
    }

    @Test
    fun documentationSeparatesIndependentResultsFromChallengeExamples() {
        // The word "independientes" alone already appears in the base README (three independent services), so one
        // documentation line must tie the independently calculated results to the challenge examples.
        val line = documentFiles().flatMap { Files.readAllLines(it) }
            .firstOrNull { Regex("(?i)independient").containsMatchIn(it) && Regex("(?i)ejemplos").containsMatchIn(it) }
        assertTrue(line != null, "no line separates independently calculated results from the challenge examples")
    }

    @Test
    fun documentationRecordsTheDiscrepanciesFoundInTheSuppliedFiles() {
        // Acceptance 1: "Documentar cortes, discrepancias, D1 y D2". The base README never mentions a discrepancy.
        val line = documentFiles().flatMap { Files.readAllLines(it) }
            .firstOrNull { Regex("(?i)discrepanc").containsMatchIn(it) }
        assertTrue(line != null, "documentation does not record the discrepancies")
    }

    @Test
    fun documentationFixesTheLocalTimeInterpretationOfTheJsonl() {
        val text = documentation()
        assertTrue(text.contains("America/Santiago"), "documentation does not name America/Santiago")
        assertTrue(Regex("(?i)yyyy-MM-ddTHH:mm(?!:)").containsMatchIn(text), "documentation does not name the zoneless format")
    }

    @Test
    fun documentationHasNoLocalPaths() {
        val text = documentation()
        listOf("/home/", "/Users/", "C:\\Users", "/tmp/").forEach { assertFalse(text.contains(it), "local path fragment $it") }
    }

    @Test
    fun theFiveSuppliedFilesAreNotInTheCheckout() {
        val skipped = setOf(".git", "node_modules", "build", ".gradle", "coverage", "runs")
        val names = manifest.map { it.first }.toSet()
        val digests = manifest.map { it.second }.toSet()
        val offenders = mutableListOf<String>()
        Files.walk(root).use { stream ->
            stream.filter { path -> path != root && root.relativize(path).none { it.toString() in skipped } }
                .filter { Files.isRegularFile(it) }
                .forEach { path ->
                    val relative = root.relativize(path).toString()
                    if (path.fileName.toString() in names) {
                        offenders.add("$relative (name)")
                    }
                    if (Files.size(path) <= 8L * 1024 * 1024) {
                        val sha = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(path))
                            .joinToString("") { "%02x".format(it) }
                        if (sha in digests) {
                            offenders.add("$relative (digest)")
                        }
                    }
                }
        }
        assertEquals(emptyList<String>(), offenders)
    }
}
