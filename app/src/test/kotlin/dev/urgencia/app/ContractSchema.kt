package dev.urgencia.app

import java.io.File
import org.yaml.snakeyaml.LoaderOptions
import org.yaml.snakeyaml.Yaml
import org.yaml.snakeyaml.constructor.SafeConstructor
import tools.jackson.databind.json.JsonMapper

/** Checks a document against a schema of the public contract, with the part of JSON Schema that the contract uses. */
object ContractSchema {
    private val json = JsonMapper()
    private val contract: Map<*, *> =
        Yaml(SafeConstructor(LoaderOptions())).load(File(System.getProperty("publicContracts"), "urgencia.openapi.yaml").readText())

    /** The first thing in [document] that schema [name] does not allow, or null when it conforms. */
    fun fault(name: String, document: Any?): String? =
        check(at("#/components/schemas/$name"), json.readValue(json.writeValueAsString(document), Any::class.java), name)

    /** The same for the body that a public route answers with [status]. */
    fun fault(method: String, path: String, status: Int, document: Any?): String? {
        val answer = at("#/paths/${path.replace("/", "~1")}/$method/responses/$status")
        val schema = ((answer["content"] as Map<*, *>)["application/json"] as Map<*, *>)["schema"] as Map<*, *>
        return check(schema, json.readValue(json.writeValueAsString(document), Any::class.java), "$method $path $status")
    }

    private fun at(pointer: String): Map<*, *> {
        val found = pointer.removePrefix("#/").split('/').fold(contract as Any?) { node, step ->
            val fields = node as Map<*, *>
            val name = step.replace("~1", "/")
            fields[name] ?: fields[name.toIntOrNull()]
        } as? Map<*, *> ?: error("the contract has no $pointer")
        return (found["\$ref"] as? String)?.let(::at) ?: found
    }

    private fun check(schema: Map<*, *>, value: Any?, where: String): String? {
        (schema["\$ref"] as? String)?.let { return check(at(it), value, where) }
        if (value == null) {
            val listed = (schema["enum"] as? List<*>)?.contains(null)
            if (schema["type"] != null && schema["nullable"] != true) return "$where: null"
            if (listed == false) return "$where: null is not listed"
        } else {
            type(schema["type"], value)?.let { return "$where: $it" }
            if (schema["enum"]?.let { value in it as List<*> } == false) return "$where: $value is not listed"
        }
        return limits(schema, value, where) ?: fields(schema, value, where) ?: items(schema, value, where) ?: combined(schema, value, where)
    }

    private fun type(expected: Any?, value: Any): String? = when (expected) {
        null -> true
        "object" -> value is Map<*, *>
        "array" -> value is List<*>
        "string" -> value is String
        "boolean" -> value is Boolean
        "integer" -> value is Int || value is Long
        else -> value is Number
    }.let { if (it) null else "$value is not $expected" }

    private fun limits(schema: Map<*, *>, value: Any?, where: String): String? {
        val bad = when (value) {
            is Number -> (schema["minimum"] as? Number)?.let { value.toLong() < it.toLong() } == true ||
                (schema["maximum"] as? Number)?.let { value.toLong() > it.toLong() } == true
            is String -> (schema["minLength"] as? Int)?.let { value.length < it } == true ||
                (schema["maxLength"] as? Int)?.let { value.length > it } == true ||
                (schema["pattern"] as? String)?.let { !Regex(it).containsMatchIn(value) } == true
            is List<*> -> (schema["maxItems"] as? Int)?.let { value.size > it } == true
            else -> false
        }
        return if (bad) "$where: $value is out of its limits" else null
    }

    private fun fields(schema: Map<*, *>, value: Any?, where: String): String? {
        if (value !is Map<*, *>) return null
        val known = schema["properties"] as? Map<*, *> ?: emptyMap<Any, Any>()
        (schema["required"] as? List<*>)?.firstOrNull { it !in value }?.let { return "$where: $it is missing" }
        if (schema["additionalProperties"] == false) (value.keys - known.keys).firstOrNull()?.let { return "$where: $it is unknown" }
        return known.entries.filter { it.key in value }.firstNotNullOfOrNull { check(it.value as Map<*, *>, value[it.key], "$where.${it.key}") }
    }

    private fun items(schema: Map<*, *>, value: Any?, where: String): String? {
        val each = schema["items"] as? Map<*, *> ?: return null
        return (value as? List<*>)?.withIndex()?.firstNotNullOfOrNull { check(each, it.value, "$where[${it.index}]") }
    }

    @Suppress("UNCHECKED_CAST")
    private fun combined(schema: Map<*, *>, value: Any?, where: String): String? {
        val faults = { name: String -> (schema[name] as? List<Map<*, *>>)?.map { check(it, value, where) } }
        faults("allOf")?.firstOrNull { it != null }?.let { return it }
        faults("anyOf")?.let { if (it.all { fault -> fault != null }) return "$where: none of anyOf, such as ${it.first()}" }
        faults("oneOf")?.let { all -> all.count { it == null }.let { if (it != 1) return "$where: $it of oneOf, $all" } }
        (schema["not"] as? Map<*, *>)?.let { if (check(it, value, where) == null) return "$where: a forbidden combination" }
        return null
    }
}
