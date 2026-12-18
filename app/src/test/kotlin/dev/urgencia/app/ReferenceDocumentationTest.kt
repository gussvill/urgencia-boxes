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
    fun scn031_documentationKeepsEachSuppliedFileNextToItsDigest(name: String) {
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
        // Acceptance 1: "Documentar cortes, discrepancias, D1 y D2". A heading that only carries the word is not a
        // record: running text outside headings and tables must state the discrepancy.
        val sentence = bodySentences().firstOrNull { Regex("(?i)discrepanc").containsMatchIn(it) }
        assertTrue(sentence != null, "no running text records the discrepancies (a heading alone is not enough)")
    }

    private fun readmeSentences(): List<String> =
        paragraphs(listOf(root.resolve("README.md"))).flatMap { it.split(Regex("(?<=[.!?])\\s+")) }

    @Test
    fun readmeExplainsTheThreeEventsAfterTheAnnouncedEnd() {
        assertTrue(readmeSentences().any {
            it.contains("termina a las 18:37") && it.contains("tres eventos posteriores a las 18:00")
        }, "the README must tie the three events after 18:00 to the 18:37 end time")
    }

    @Test
    fun readmeExplainsTheRejectedSecondArrivalDuringAnOpenVisit() {
        assertTrue(readmeSentences().any {
            it.contains("rechaz", ignoreCase = true) && it.contains("segunda llegada") && it.contains("visita abierta")
        }, "the README must explain why the second arrival was rejected")
    }

    @Test
    fun readmeIdentifiesTheHistoricalBoxOverlapsAndTheirPeriods() {
        val sentences = readmeSentences()
        assertTrue(sentences.any {
            it.contains("asignaciones históricas") && it.contains("se superponen") && it.contains("mismo box")
        }, "the README must identify the historical overlap in the same box")
        assertTrue(sentences.any {
            Regex("""(?<!\d)15 superposiciones de box hasta mediodía""").containsMatchIn(it) &&
                Regex("""(?<!\d)41 en el periodo completo""").containsMatchIn(it)
        }, "the README must bind 15 overlaps to noon and 41 to the complete period")
    }

    @Test
    fun readmeExplainsThatDuplicatesAreCountedApartAndTiesFiveToNoonAndNineToTheCompleteDay() {
        val sentences = readmeSentences()
        val explanation = requireNotNull(
            sentences.firstOrNull { Regex("(?i)duplicados").containsMatchIn(it) && Regex("(?i)\\baparte\\b").containsMatchIn(it) },
        ) { "no README running text says that the duplicates are counted apart" }
        assertTrue(Regex("(?i)aceptados").containsMatchIn(explanation), "the duplicates must be separated from the accepted records: $explanation")
        assertTrue(Regex("(?i)rechazados").containsMatchIn(explanation), "the duplicates must be separated from the rejected records: $explanation")
        assertTrue(
            Regex("(?<![\\w:.-])5(?![\\w])[^\\d]*?mediod[ií]a").containsMatchIn(explanation),
            "the 5 duplicates must be tied to noon: $explanation",
        )
        assertTrue(
            Regex("(?<![\\w:.-])9(?![\\w])[^\\d]*?jornada completa").containsMatchIn(explanation),
            "the 9 duplicates must be tied to the complete day: $explanation",
        )
        // The explanation is not a fourth source discrepancy: it never reads as one and the sentence announcing the
        // three discrepancies does not absorb the duplicate counts.
        assertFalse(Regex("(?i)discrepanc").containsMatchIn(explanation), "the duplicate explanation must not read as a discrepancy: $explanation")
        val announcement = requireNotNull(sentences.firstOrNull { Regex("(?i)discrepancias").containsMatchIn(it) && it.contains("tres") }) {
            "no README sentence announces the three source discrepancies"
        }
        assertFalse(Regex("(?i)duplicad").containsMatchIn(announcement), "the three discrepancies must not include the duplicates: $announcement")
    }

    @Test
    fun readmeStatesThatRuleR1PreventsReapplyingAnEventId() {
        assertTrue(readmeSentences().any {
            it.contains("regla R1") && it.contains("repite un `event_id` no debe aplicarse por segunda vez")
        }, "the README must document the effect of a repeated event_id under R1")
    }

    @Test
    fun readmeKeepsTheDuplicateCountExplanationInAParagraphApartFromTheThreeSourceDiscrepancies() {
        // Sentence checks still pass when the two paragraphs are joined, so the distinction is asserted per paragraph.
        val prose = paragraphs(listOf(root.resolve("README.md")))
        val explanation = requireNotNull(
            prose.firstOrNull { paragraph ->
                paragraph.split(Regex("(?<=[.!?])\\s+")).any {
                    Regex("(?i)duplicados").containsMatchIn(it) && Regex("(?i)\\baparte\\b").containsMatchIn(it)
                }
            },
        ) { "no README prose paragraph explains that the duplicates are counted apart" }
        val discrepancies = requireNotNull(
            prose.firstOrNull { Regex("(?i)discrepancias").containsMatchIn(it) && Regex("(?i)\\btres\\b").containsMatchIn(it) },
        ) { "no README prose paragraph announces the three source discrepancies" }
        assertFalse(
            Regex("(?i)discrepanc").containsMatchIn(explanation),
            "the duplicate-count explanation must not share a paragraph with the source discrepancies: $explanation",
        )
        assertFalse(
            Regex("(?i)duplicados\\b.*\\baparte\\b").containsMatchIn(discrepancies),
            "the paragraph of the three source discrepancies must not absorb the duplicate-count explanation: $discrepancies",
        )
    }

    @Test
    fun readmeMetadataParagraphStatesTheInMemoryUtf16ScopeAndDisclaimsSerialization() {
        val paragraph = requireNotNull(paragraphs(listOf(root.resolve("README.md"))).firstOrNull { it.contains("UTF-16") }) {
            "no README paragraph (outside tables and headings) states the UTF-16 scope of the metadata"
        }
        val sentences = paragraph.split(Regex("(?<=[.!?])\\s+"))
        assertTrue(Regex("(?i)metadatos").containsMatchIn(paragraph), "the paragraph must be about the metadata strings: $paragraph")
        assertTrue(Regex("(?i)unidades UTF-16 en memoria").containsMatchIn(paragraph), "the scope must be UTF-16 units in memory: $paragraph")
        val lone = "\\ud800"
        val pair = "\\ud835\\udd18"
        val loneSentence = requireNotNull(sentences.firstOrNull { it.contains(lone) }) { "the isolated surrogate $lone is not written as a JSON escape: $paragraph" }
        assertTrue(Regex("(?i)aislado").containsMatchIn(loneSentence), "$lone must be named as the isolated surrogate: $loneSentence")
        // No other escape between the token and its claim, so the two claims cannot be swapped between the examples.
        assertTrue(
            Regex(Regex.escape(lone) + "[^\\\\]*?unidad original").containsMatchIn(loneSentence),
            "$lone must keep its original unit: $loneSentence",
        )
        val pairSentence = requireNotNull(sentences.firstOrNull { it.contains(pair) }) { "the valid pair $pair is not written as JSON escapes: $paragraph" }
        assertTrue(Regex("(?i)par v[aá]lido").containsMatchIn(pairSentence), "$pair must be named as the valid pair: $pairSentence")
        assertTrue(
            Regex(Regex.escape(pair) + "[^\\\\]*?punto de c[oó]digo completo").containsMatchIn(pairSentence),
            "$pair must keep the full code point: $pairSentence",
        )
        val disclaimer = requireNotNull(
            sentences.firstOrNull { Regex("(?i)serializ").containsMatchIn(it) },
        ) { "the paragraph does not mention serialization: $paragraph" }
        assertTrue(Regex("(?i)no hay garant[ií]a").containsMatchIn(disclaimer), "serialization must be disclaimed: $disclaimer")
        assertFalse(Regex("(?i)\\bse garantiza|\\bgarantizamos|\\bgarantizan?\\b").containsMatchIn(paragraph), "the paragraph must not give a positive guarantee: $paragraph")
    }

    /** Blocks of consecutive non-blank lines that are neither headings nor table rows, one string per block. */
    private fun paragraphs(files: List<Path> = documentFiles()): List<String> =
        files.flatMap { file ->
            Files.readString(file).split(Regex("\\r?\\n\\s*\\r?\\n"))
                .map { block -> block.lines().map { it.trim() }.filter { it.isNotEmpty() } }
                .filter { lines -> lines.isNotEmpty() && lines.none { it.startsWith("|") || it.startsWith("#") } }
                .map { lines -> lines.joinToString(" ") }
        }

    private fun bodySentences(): List<String> = paragraphs().flatMap { it.split(Regex("(?<=[.!?])\\s+")) }

    private fun tableRows(): List<List<String>> =
        documentFiles().flatMap { Files.readAllLines(it) }
            .map { it.trim() }
            .filter { it.startsWith("|") && !it.contains("---") }
            .map { row -> row.trim('|').split("|").map { it.trim() } }

    private fun rowStartingWith(cut: String): String =
        requireNotNull(tableRows().firstOrNull { it.first().startsWith(cut) }) { "no documentation table row for the cut $cut" }
            .joinToString(" | ")

    @Test
    fun theParagraphCreditingTheAcceptanceExamplesNamesTheirRealScope() {
        // ejemplos_aceptacion.json carries the isolated 11:05 case, the noon queue, duplicates and rejections, and the
        // 11 alerts of the whole day. The final totals and the final queue size are independent calculations.
        val paragraph = requireNotNull(paragraphs().firstOrNull { it.contains("ejemplos_aceptacion.json") }) {
            "no paragraph (outside tables) credits ejemplos_aceptacion.json with its reference cases"
        }
        val crediting = requireNotNull(paragraph.split(Regex("(?<=[.!?])\\s+")).firstOrNull { it.contains("ejemplos_aceptacion.json") })
        assertTrue(Regex("(?<![\\w:.-])11:05(?![\\w])").containsMatchIn(crediting), "crediting sentence lacks 11:05: $crediting")
        assertTrue(Regex("(?<![\\w:.-])12:00(?![\\w])").containsMatchIn(crediting), "crediting sentence lacks 12:00: $crediting")
        assertTrue(Regex("(?<![\\w:.-])11 alertas").containsMatchIn(crediting), "crediting sentence lacks 11 alertas: $crediting")
        listOf("311", "298", "102", "46", "18:37").forEach {
            assertFalse(crediting.contains(it), "the examples must not be credited with the independent figure $it: $crediting")
        }
        val independent = requireNotNull(paragraph.split(Regex("(?<=[.!?])\\s+")).firstOrNull { Regex("(?i)independient").containsMatchIn(it) }) {
            "the paragraph does not mark the final figures as independent: $paragraph"
        }
        assertTrue(independent.contains("46") && independent.contains("18:37"), "independent sentence lacks the final queue: $independent")
        assertFalse(independent.contains("ejemplos_aceptacion.json"), independent)
    }

    @Test
    fun noDocumentationLineLimitsTheAcceptanceExamplesToTheElevenOhFiveCase() {
        val offenders = documentFiles().flatMap { Files.readAllLines(it) }
            .filter { Regex("(?i)ejemplos[^.|]*\\bsolo\\b[^.|]*11:05").containsMatchIn(it) }
        assertEquals(emptyList<String>(), offenders)
    }

    @Test
    fun theElevenOhFiveRowStatesFourVisitsEightEventsAndTheCallOrder() {
        val row = rowStartingWith("11:05")
        assertTrue(Regex("(?i)ocho eventos").containsMatchIn(row), row)
        assertTrue(Regex("(?i)cuatro visitas").containsMatchIn(row), row)
        val positions = listOf("PAC-103", "PAC-104", "PAC-101", "PAC-102").map { row.indexOf(it) }
        assertTrue(positions.all { it >= 0 }, row)
        assertEquals(positions.sorted(), positions, "call order must be PAC-103, PAC-104, PAC-101, PAC-102: $row")
        assertTrue(row.contains("C4") && row.contains("C3"), row)
        assertTrue(Regex("(?<!\\d)245 minutos").containsMatchIn(row), row)
        assertTrue(Regex("(?<!\\d)240").containsMatchIn(row), row)
    }

    @Test
    fun theNoonRowCarriesTheLabelledFigures() {
        val row = rowStartingWith("12:00")
        listOf("161 registros", "152 aceptados", "5 duplicados", "4 rechazados", "25 personas en espera").forEach {
            assertTrue(Regex("(?<![\\w:.-])" + Regex.escape(it)).containsMatchIn(row), "noon row lacks '$it': $row")
        }
    }

    @Test
    fun theCompleteDayRowCarriesTheLabelledFigures() {
        val row = rowStartingWith("18:37")
        listOf(
            "311 registros", "102 pacientes distintos", "298 aceptados", "9 duplicados", "4 rechazados",
            "46 personas en espera", "11 alertas de saturación",
        ).forEach {
            assertTrue(Regex("(?<![\\w:.-])" + Regex.escape(it)).containsMatchIn(row), "complete day row lacks '$it': $row")
        }
    }

    @Test
    fun theObservedOverlapsAreStatedTogetherInOneSentence() {
        val sentence = bodySentences().firstOrNull { Regex("(?<!\\d)15 superposiciones").containsMatchIn(it) }
        assertTrue(sentence != null, "no sentence states '15 superposiciones'")
        assertTrue(Regex("(?<![\\w:.-])41(?![\\w])").containsMatchIn(sentence!!), "the 15 and the 41 overlaps must share a sentence: $sentence")
        assertTrue(Regex("(?i)mediod[ií]a").containsMatchIn(sentence), sentence)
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
        val skipped = System.getProperty("ignoredCheckoutDirectories").split(",").toSet()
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
