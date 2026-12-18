package dev.urgencia.app

import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * The traceability matrix (docs/trazabilidad.md) ties each of the 15 requirements and each of the 40 scenarios to
 * the test cases that verify it and to the closures where they passed. This test reads the matrix and the test
 * sources of the checkout, with no network and no service: a scenario that the matrix gives as verified must name
 * cases that are declared in the tree and carry its identifier, and a scenario that waits for a later task must not
 * already have one, so that the matrix is reconciled again when that task arrives.
 */
class TraceabilityMatrixTest {
    private val root: Path = Path.of(System.getProperty("publicContracts")).parent
    private val matrix: List<String> = Files.readAllLines(root.resolve("docs/trazabilidad.md"))

    private val scenarios = (1..40).map { "SCN-%03d".format(it) }
    private val requirements = (1..15).map { "REQ-%03d".format(it) }
    private val states = setOf("verificado", "parcial", "pendiente de integración")
    private val laterTasks = setOf("QA-002")
    private val task = "[A-Z]{2,3}-\\d{3}"

    /** Where the test cases of the product are declared, and how each language names one. */
    private val testRoots = listOf("app/src/test", "assignments/src/test", "beds/src/test", "web/tests", "qa")
    private val skipped = setOf("node_modules", "build", "coverage", "dist", ".gradle")
    private val declarations = listOf(
        Regex("""\bfun\s+`?(scn_?\d{3}\w*)""") to setOf("kt"),
        Regex("""\bdef\s+(test_scn_\d{3}\w*)""") to setOf("py"),
        Regex("""\b(?:describe|it|test|journey)\(\s*(['"`])((?:(?!\1).)*?SCN-\d{3}(?:(?!\1).)*)\1""") to setOf("ts", "tsx", "mjs", "js"),
    )

    /**
     * The suites that write their own JUnit report (newmanTest, mutationTest) name the case of a scenario in a module
     * constant of Python, a string in parentheses that may be split over several lines and starts with SCN-NNN:.
     * The name of the case is the whole string, as the report writes it.
     */
    private val reportCase = Regex("""(?m)^[A-Z][A-Z0-9_]*\s*=\s*\(((?:\s*"[^"\\\n]*")+)\s*\)""")
    private val literal = Regex(""""([^"\\\n]*)"""")

    private fun reportCases(text: String): List<String> =
        reportCase.findAll(text)
            .map { found -> literal.findAll(found.groupValues[1]).joinToString("") { it.groupValues[1] } }
            .filter { Regex("""^SCN-\d{3}:""").containsMatchIn(it) }
            .toList()

    private val scenarioToken = Regex("""(?i)scn[-_]?(\d{3})""")

    private class Row(val cells: List<String>) {
        operator fun get(index: Int): String = cells[index]
    }

    /** The lines of a section, from its level-two heading to the next one. */
    private fun section(heading: String): List<String> {
        val start = matrix.indexOfFirst { it.trim() == "## $heading" }
        assertTrue(start >= 0, "docs/trazabilidad.md has no section '$heading'")
        val end = matrix.drop(start + 1).indexOfFirst { it.startsWith("## ") }.let { if (it < 0) matrix.size else start + 1 + it }
        return matrix.subList(start + 1, end)
    }

    private fun rows(heading: String, first: Regex): List<Row> =
        section(heading).map { it.trim() }
            .filter { it.startsWith("|") }
            .map { line -> Row(line.trim('|').split("|").map { it.trim() }) }
            .filter { first.matches(it[0]) }

    private fun scenarioRows(): Map<String, Row> {
        val rows = rows("Escenarios", Regex("SCN-\\d{3}"))
        assertEquals(rows.size, rows.map { it[0] }.toSet().size, "a scenario appears twice in the scenario table")
        rows.forEach { assertEquals(7, it.cells.size, "the row of ${it[0]} must have seven cells") }
        return rows.associateBy { it[0] }
    }

    private fun requirementRows(): Map<String, Row> {
        val rows = rows("Requisitos", Regex("REQ-\\d{3}"))
        assertEquals(rows.size, rows.map { it[0] }.toSet().size, "a requirement appears twice in the requirement table")
        rows.forEach { assertEquals(4, it.cells.size, "the row of ${it[0]} must have four cells") }
        return rows.associateBy { it[0] }
    }

    private fun ids(cell: String, pattern: String): List<String> = Regex(pattern).findAll(cell).map { it.value }.toList()

    /** The cases that the matrix lists under each scenario heading: file and exact name. */
    private fun listedCases(): Map<String, List<Pair<String, String>>> {
        val listed = linkedMapOf<String, MutableList<Pair<String, String>>>()
        var current: String? = null
        for (line in section("Casos por escenario")) {
            val heading = Regex("^### (SCN-\\d{3})\\s*$").find(line)
            if (heading != null) {
                current = heading.groupValues[1]
                assertTrue(listed.put(current, mutableListOf()) == null, "the cases of $current are listed twice")
                continue
            }
            if (!line.startsWith("- `")) continue
            val owner = requireNotNull(current) { "a case is listed before any scenario heading: $line" }
            val spans = Regex("`([^`]+)`").findAll(line).map { it.groupValues[1] }.toList()
            assertTrue(spans.size >= 2, "a case line names a file and at least one case: $line")
            spans.drop(1).forEach { listed.getValue(owner).add(spans.first() to it) }
        }
        return listed
    }

    /** Every case of the test sources whose name carries a scenario identifier, by file relative to the root. */
    private val declared: Map<String, Set<String>> by lazy {
        val found = sortedMapOf<String, MutableSet<String>>()
        for (folder in testRoots.map { root.resolve(it) }.filter { Files.isDirectory(it) }) {
            Files.walk(folder).use { stream ->
                stream.filter { Files.isRegularFile(it) && root.relativize(it).none { part -> part.toString() in skipped } }
                    .forEach { file ->
                        val extension = file.fileName.toString().substringAfterLast('.', "")
                        val patterns = declarations.filter { extension in it.second }.map { it.first }
                        if (patterns.isEmpty()) return@forEach
                        val text = Files.readString(file)
                        val names = patterns.flatMap { pattern -> pattern.findAll(text).map { it.groupValues.last() } } +
                            (if (extension == "py") reportCases(text) else emptyList())
                        if (names.isNotEmpty()) found.getOrPut(root.relativize(file).toString().replace('\\', '/')) { mutableSetOf() }.addAll(names)
                    }
            }
        }
        found
    }

    private fun scenariosOf(name: String): Set<String> =
        scenarioToken.findAll(name).map { "SCN-" + it.groupValues[1] }.toSet()

    @Test
    fun theMatrixListsEachOfTheFortyScenariosOnceAndInOrder() {
        assertEquals(scenarios, rows("Escenarios", Regex("SCN-\\d{3}")).map { it[0] })
        assertEquals(scenarios, listedCases().keys.toList(), "the section of cases needs one heading per scenario, in order")
    }

    @Test
    fun theFifteenRequirementsShareTheFortyScenariosWithoutGapsOrRepeats() {
        val requirementRows = requirementRows()
        assertEquals(requirements, requirementRows.keys.toList())
        val owned = requirementRows.values.flatMap { row -> ids(row[2], "SCN-\\d{3}").map { it to row[0] } }
        assertEquals(scenarios.sorted(), owned.map { it.first }.sorted(), "each scenario belongs to exactly one requirement")
        val rows = scenarioRows()
        owned.forEach { (scenario, requirement) ->
            val row = requireNotNull(rows[scenario]) { "$requirement lists $scenario, which has no row in the scenario table" }
            assertEquals(requirement, row[1], "$scenario names another requirement than the one that lists it")
        }
    }

    @Test
    fun theStateOfEachRequirementFollowsTheStatesOfItsScenarios() {
        val rows = scenarioRows()
        for (row in requirementRows().values) {
            val own = ids(row[2], "SCN-\\d{3}").map { scenario ->
                requireNotNull(rows[scenario]) { "${row[0]} lists $scenario, which has no row in the scenario table" }[6]
            }.toSet()
            val expected = when {
                own == setOf("verificado") -> "verificado"
                own == setOf("pendiente de integración") -> "pendiente de integración"
                else -> "parcial"
            }
            assertEquals(expected, row[3], "${row[0]} has scenarios in the states $own")
        }
    }

    @Test
    fun eachScenarioStateNamesTheClosuresAndTheTasksItStillWaitsFor() {
        val closures = rows("Evidencia de cierre por tarea", Regex(task))
        assertTrue(closures.isNotEmpty(), "the matrix lists no closure")
        closures.forEach { assertTrue(Regex("[0-9a-f]{40}").matches(it[1]), "the closure of ${it[0]} needs its full commit: ${it[1]}") }
        val closed = closures.map { it[0] }.toSet()
        assertTrue(closed.none { it in laterTasks }, "a task that is not integrated cannot have a closure yet")
        for (row in scenarioRows().values) {
            val state = row[6]
            assertTrue(state in states, "${row[0]} has the unknown state '$state'")
            val evidence = ids(row[4], task)
            val waiting = ids(row[5], task)
            assertTrue(waiting.all { it in laterTasks }, "${row[0]} waits for a task that is not pending: $waiting")
            assertTrue(evidence.all { it in closed }, "${row[0]} names a closure that the matrix does not list: $evidence")
            when (state) {
                "verificado" -> assertTrue(evidence.isNotEmpty() && waiting.isEmpty(), "${row[0]} is verified by closures and waits for nothing")
                "parcial" -> assertTrue(evidence.isNotEmpty() && waiting.isNotEmpty(), "${row[0]} is partial: it has closures and waits for a task")
                else -> assertTrue(evidence.isEmpty() && waiting.isNotEmpty(), "${row[0]} pends: no closure yet and a task to wait for")
            }
        }
    }

    @Test
    fun eachScenarioThatIsNotPendingNamesCasesOfTheTreeThatCarryItsIdentifier() {
        val listed = listedCases()
        for (row in scenarioRows().values.filter { it[6] != "pendiente de integración" }) {
            val cases = listed[row[0]].orEmpty()
            assertTrue(cases.isNotEmpty(), "${row[0]} is ${row[6]} but the matrix names no case for it")
            assertTrue(
                cases.any { (file, name) -> name in declared[file].orEmpty() && row[0] in scenariosOf(name) },
                "${row[0]} has no case of the tree with its identifier in the name",
            )
        }
    }

    @Test
    fun eachListedCaseIsDeclaredInItsFileAndCarriesItsScenario() {
        val problems = listedCases().flatMap { (scenario, cases) ->
            cases.mapNotNull { (file, name) ->
                when {
                    !Files.isRegularFile(root.resolve(file)) -> "$scenario: $file does not exist"
                    name !in declared[file].orEmpty() -> "$scenario: $file declares no case named '$name'"
                    scenario !in scenariosOf(name) -> "$scenario: '$name' does not carry $scenario"
                    else -> null
                }
            }
        }
        assertEquals(emptyList<String>(), problems)
    }

    @Test
    fun aScenarioPendingIntegrationHasNoCaseInTheTreeYet() {
        val inTree = declared.values.flatten().flatMap { scenariosOf(it) }.toSet()
        val pending = scenarioRows().values.filter { it[6] == "pendiente de integración" }.map { it[0] }
        assertEquals(emptyList<String>(), pending.filter { it in inTree }, "these scenarios have cases now: reconcile the matrix")
        assertEquals(emptyList<String>(), pending.filter { listedCases()[it].orEmpty().isNotEmpty() }, "a pending scenario lists cases")
    }
}
