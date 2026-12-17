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
 * The private contract of Camas (`beds.openapi.yaml`) declares every status its four routes answer. The simulator
 * answers these, as its own HTTP tests show, and a client generated from the contract must not meet one it does not know.
 */
class BedsPrivateContractTest {
    private val contracts = Path.of(System.getProperty("publicContracts"))

    private val answered = mapOf(
        ("/internal/v1/simulation" to "post") to setOf("200", "400", "403", "409", "415", "422", "503"),
        ("/internal/v1/reservations" to "post") to setOf("200", "400", "403", "409", "415", "422", "503"),
        ("/internal/v1/reservations/{operationId}" to "get") to setOf("200", "403", "404", "422", "503"),
        ("/internal/v1/reservations/{operationId}/release" to "post") to setOf("204", "400", "403", "404", "409", "415", "422", "503"),
    )

    private fun responses(path: String, verb: String): Map<*, *> {
        val yaml = Yaml(SafeConstructor(LoaderOptions().apply { isAllowDuplicateKeys = false }))
        val spec = contracts.resolve("beds.openapi.yaml").inputStream().use { yaml.load<Map<String, Any>>(it) }
        val operation = ((spec["paths"] as Map<*, *>)[path] as Map<*, *>)[verb] as Map<*, *>
        return operation["responses"] as Map<*, *>
    }

    @Test
    fun everyStatusThePrivateRoutesAnswerIsDeclared() {
        for ((route, statuses) in answered) {
            val declared = responses(route.first, route.second).keys.map { it.toString() }.toSet()
            assertTrue(declared.containsAll(statuses), "${route.second} ${route.first} does not declare ${statuses - declared}")
        }
    }

    @Test
    fun theRefusalsOfTheClientFollowTheSharedErrorSchemas() {
        val shared = mapOf("415" to "Http415", "422" to "Http422")
        for ((route, statuses) in answered) {
            val declared = responses(route.first, route.second)
            for ((status, schema) in shared.filterKeys { it in statuses }) {
                val reference = (declared[status] as Map<*, *>)["\$ref"]
                assertEquals("#/components/responses/$schema", reference, "${route.second} ${route.first} $status")
            }
        }
    }
}
