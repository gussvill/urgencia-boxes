package dev.urgencia.app

import java.nio.file.Path
import kotlin.io.path.inputStream
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.yaml.snakeyaml.LoaderOptions
import org.yaml.snakeyaml.Yaml
import org.yaml.snakeyaml.constructor.SafeConstructor

class InputContractTest {
    private val contracts = Path.of(System.getProperty("publicContracts"))

    private fun paths(name: String): Map<*, *> {
        val yaml = Yaml(SafeConstructor(LoaderOptions().apply { isAllowDuplicateKeys = false }))
        val spec = contracts.resolve("$name.openapi.yaml").inputStream().use {
            yaml.load<Map<String, Any>>(it)
        }
        assertEquals("3.0.3", spec["openapi"])
        return spec.getValue("paths") as Map<*, *>
    }

    private fun operation(routes: Map<*, *>, path: String, method: String): Map<*, *> {
        val endpoint = requireNotNull(routes[path] as? Map<*, *>) { "Missing path $path" }
        return requireNotNull(endpoint[method] as? Map<*, *>) { "Missing $method for $path" }
    }

    @Test
    fun publicDispatchRequiresARequestAndAConflictResponse() {
        val request = operation(paths("urgencia"), "/api/v1/dispatches", "post")
        assertEquals("startDispatch", request["operationId"])
        assertEquals(true, (request["requestBody"] as Map<*, *>)["required"])
        assertTrue((request["responses"] as Map<*, *>).keys.containsAll(listOf("202","409")))
    }

    @Test
    fun officialSimulatorKeepsItsTwoOperationsSeparateFromExtensions() {
        val official = paths("camas-oficial")
        assertEquals(setOf("/asignar", "/estado"), official.keys)
        assertTrue(operation(official, "/asignar", "post").containsKey("requestBody"))
        assertTrue(operation(official, "/estado", "get").containsKey("responses"))
        for (name in listOf("beds","assignments")) {
            val endpoints = paths(name)
            assertTrue(endpoints.isNotEmpty())
            assertTrue(endpoints.keys.all { it.toString().startsWith("/internal/") })
        }
    }
}
