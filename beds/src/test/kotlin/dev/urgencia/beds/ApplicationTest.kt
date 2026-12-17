package dev.urgencia.beds

import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.UUID
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.fail
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.http.HttpHeaders
import org.springframework.http.ResponseEntity
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource

// This HTTP smoke test is self-contained. The Compose suite verifies the real database and migrations.
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "beds.scope=shared",
        "beds.test-run-id=ops-startup",
        "spring.autoconfigure.exclude=org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration," +
            "org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration",
    ],
)
class ApplicationTest {
    @Test
    fun healthEndpointReportsUp(@Value("\${local.server.port}") port: Int) {
        val request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/actuator/health"))
            .timeout(Duration.ofSeconds(10))
            .build()

        HttpClient.newHttpClient().use { client ->
            val response = client.send(request, HttpResponse.BodyHandlers.ofString())
            assertEquals(200, response.statusCode())
            assertTrue(Regex("\"status\"\\s*:\\s*\"UP\"").containsMatchIn(response.body()))
        }
    }

    companion object {
        private val probe = UUID.randomUUID().toString()

        @JvmStatic
        @DynamicPropertySource
        fun setProbe(registry: DynamicPropertyRegistry) {
            registry.add("service.beds-token") { probe }
        }
    }

    // Resolved reflectively so that a missing class fails each test by assertion instead of breaking compilation.
    private class Availability(private val target: Any) {
        fun status(headers: HttpHeaders) = call("status", headers)

        fun unsupportedMediaType(headers: HttpHeaders) = call("unsupportedMediaType", headers)

        private fun call(name: String, headers: HttpHeaders): ResponseEntity<*> =
            target.javaClass.getMethod(name, HttpHeaders::class.java).invoke(target, headers) as ResponseEntity<*>
    }

    private fun availability(scope: String, store: String, scenario: String, run: String, credential: String): Availability {
        val type = try {
            Class.forName("dev.urgencia.beds.BedsAvailability")
        } catch (e: ClassNotFoundException) {
            fail<Class<*>>("Missing class dev.urgencia.beds.BedsAvailability", e)
        }
        val text = String::class.java
        val constructor = type.getConstructor(text, text, text, text, text)
        return Availability(constructor.newInstance(scope, store, scenario, run, credential))
    }

    @Test
    fun sharedProbeRejectsInvalidContextAndCannotAssign(@Value("\${local.server.port}") port: Int) {
        HttpClient.newHttpClient().use { client ->
            fun call(path: String, status: Int, run: String?, credential: String?) {
                val request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/$path"))
                    .timeout(Duration.ofSeconds(10))
                if (path == "asignar") request.POST(HttpRequest.BodyPublishers.noBody())
                run?.let { request.header("X-Run-Id", it) }
                credential?.let { request.header("X-Service-Token", it) }
                val response = client.send(request.build(), HttpResponse.BodyHandlers.ofString())
                assertEquals(status, response.statusCode())
                assertEquals(if (status == 200) "[]" else "", response.body())
            }
            for (path in listOf("estado", "asignar")) {
                call(path, 403, null, null)
                call(path, 403, null, probe)
                call(path, 403, "ops-startup", null)
                call(path, 403, "other", probe)
                call(path, 403, "ops-startup", UUID.randomUUID().toString())
            }
            call("estado", 200, "ops-startup", probe)
            call("asignar", 415, "ops-startup", probe)
            call("estado", 200, "ops-startup", probe)
        }
    }

    @Test
    fun isolatedScenarioAcceptsOnlyUnprivilegedRequests() {
        val isolated = availability("isolated", "ephemeral", "success", "", "")
        val empty = HttpHeaders()
        assertEquals(200, isolated.status(empty).statusCode.value())
        assertTrue((isolated.status(empty).body as Collection<*>).isEmpty())
        assertEquals(415, isolated.unsupportedMediaType(empty).statusCode.value())
        for (name in listOf("X-Run-Id", "X-Service-Token")) {
            val headers = HttpHeaders().apply { add(name, "private") }
            assertEquals(403, isolated.status(headers).statusCode.value())
            assertEquals(403, isolated.unsupportedMediaType(headers).statusCode.value())
        }
        for (service in listOf(
            availability("", "", "", "", ""),
            availability("isolated", "", "success", "", ""),
            availability("isolated", "ephemeral", "", "", ""),
            availability("isolated", "ephemeral", "success", "", probe),
            availability("isolated", "ephemeral", "success", "ops-startup", ""),
        )) {
            assertEquals(403, service.status(empty).statusCode.value())
        }
    }

    private fun assertDenied(scope: String, store: String, scenario: String) {
        val service = availability(scope, store, scenario, "", "")
        assertEquals(403, service.status(HttpHeaders()).statusCode.value())
        assertEquals(403, service.unsupportedMediaType(HttpHeaders()).statusCode.value())
    }

    @Test
    fun isolatedModeRejectsAnotherStore() = assertDenied("isolated", "persistent", "success")

    @Test
    fun isolatedModeRejectsAnotherScenario() = assertDenied("isolated", "ephemeral", "failure")

    @Test
    fun unknownScopeIsRejected() = assertDenied("unknown", "ephemeral", "success")

    private fun assertDuplicateCannotAssign(port: Int, name: String) {
        val headers = mapOf("X-Run-Id" to "ops-startup", "X-Service-Token" to probe)
        val request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/asignar"))
            .timeout(Duration.ofSeconds(10))
            .POST(HttpRequest.BodyPublishers.noBody())
        headers.forEach { (key, value) -> request.header(key, value) }
        request.header(name, headers.getValue(name))
        HttpClient.newHttpClient().use { client ->
            val response = client.send(request.build(), HttpResponse.BodyHandlers.ofString())
            assertEquals(403, response.statusCode())
            assertEquals("", response.body())
        }
    }

    @Test
    fun duplicatedRunCannotAssign(@Value("\${local.server.port}") port: Int) =
        assertDuplicateCannotAssign(port, "X-Run-Id")

    @Test
    fun duplicatedCredentialCannotAssign(@Value("\${local.server.port}") port: Int) =
        assertDuplicateCannotAssign(port, "X-Service-Token")

    @Test
    fun noImplicitOrAmbiguousSharedContext() {
        val headers = HttpHeaders().apply {
            add("X-Run-Id", "ops-startup")
            add("X-Service-Token", probe)
        }
        assertEquals(403, availability("shared", "", "", "", probe).status(headers).statusCode.value())
        assertEquals(403, availability("shared", "", "", "ops-startup", "").status(headers).statusCode.value())
        val service = availability("shared", "", "", "ops-startup", probe)
        for (name in listOf("X-Run-Id", "X-Service-Token")) {
            val duplicated = HttpHeaders().apply { addAll(headers); add(name, headers.getFirst(name)!!) }
            assertEquals(403, service.status(duplicated).statusCode.value())
        }
    }
}
