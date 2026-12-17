package dev.urgencia.app

import java.nio.file.Path
import kotlin.io.path.inputStream
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.yaml.snakeyaml.LoaderOptions
import org.yaml.snakeyaml.Yaml
import org.yaml.snakeyaml.constructor.SafeConstructor

/** The answers that the public contract declares, by operation, such as "POST /api/v1/sessions". */
object PublicContract {
    private val document: Map<String, Any> =
        Path.of(System.getProperty("publicContracts")).resolve("urgencia.openapi.yaml").inputStream().use {
            val yaml = Yaml(SafeConstructor(LoaderOptions().apply { isAllowDuplicateKeys = false }))
            yaml.load<Map<String, Any>>(it)
        }

    val operations: Map<String, Map<*, *>> = (document["paths"] as Map<*, *>)
        .filterKeys { it.toString().startsWith("/api/v1/") }
        .flatMap { (path, methods) ->
            (methods as Map<*, *>).map { (method, operation) ->
                "${method.toString().uppercase()} $path" to operation as Map<*, *>
            }
        }.toMap()

    fun at(node: Any?, vararg keys: String): Any? =
        keys.fold(node) { current, key -> (current as? Map<*, *>)?.get(key) }

    fun shared(name: String): Any? = at(document, "components", "responses", name)

    fun answer(operation: String, status: Int): Any? {
        val answer = at(operations[operation], "responses", status.toString())
        val reference = at(answer, "\$ref") ?: return answer
        return shared(reference.toString().substringAfterLast('/'))
    }

    /** Whether every document that the schema accepts has a code. */
    fun requiresCode(schema: Any?): Boolean {
        val reference = at(schema, "\$ref")?.toString()?.substringAfterLast('/')
        if (reference != null) return requiresCode(at(document, "components", "schemas", reference))
        val options = at(schema, "oneOf") as? List<*>
        if (options != null) return options.all { requiresCode(it) }
        val parts = at(schema, "allOf") as? List<*>
        if (parts != null) return parts.any { requiresCode(it) }
        return "code" in (at(schema, "required") as? List<*>).orEmpty()
    }
}

class PublicErrorContractTest {
    private fun assertDeclared(status: Int, operations: Set<String>) =
        assertEquals(emptyList<String>(), operations.filter { PublicContract.answer(it, status) == null }, "$status")

    @Test
    fun everyOperationDeclaresThatStorageCanFail() = assertDeclared(503, PublicContract.operations.keys)

    @Test
    fun everyWriteDeclaresTheLimitOfItsBody() =
        assertDeclared(413, PublicContract.operations.keys.filter { it.startsWith("POST") }.toSet())

    @Test
    fun everyDeclaredErrorCarriesACode() {
        for ((name, operation) in PublicContract.operations) {
            val statuses = (operation["responses"] as Map<*, *>).keys.map { it.toString().toInt() }
            for (status in statuses.filter { it >= 400 }) {
                val answer = PublicContract.answer(name, status)
                val schema = PublicContract.at(answer, "content", "application/json", "schema")
                assertTrue(PublicContract.requiresCode(schema), "$name $status")
            }
        }
    }

    @Test
    fun quotasDeclareWhenToRetry() {
        val header = PublicContract.at(PublicContract.shared("Http429"), "headers", "Retry-After")
        assertNotNull(header)
        assertEquals("integer", PublicContract.at(header, "schema", "type"))
        assertEquals(1, PublicContract.at(header, "schema", "minimum"))
    }

    @Test
    fun theContractNamesTheCodesOfItsLimits() {
        for ((answer, texts) in mapOf(
            "Http413" to listOf("payload_too_large", "2097152", "16384"),
            "Http429" to listOf("session_quota", "write_quota", "run_quota"),
            "Http503" to listOf("storage_unavailable"),
        )) {
            val description = PublicContract.at(PublicContract.shared(answer), "description").toString()
            for (text in texts) assertTrue(text in description, "$answer does not name $text")
        }
    }
}
