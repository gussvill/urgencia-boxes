package dev.urgencia.assignments

import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.UUID
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource

// Private routes close before routing, so a wrong credential never learns which operations exist.
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "spring.autoconfigure.exclude=org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration," +
            "org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration",
    ],
)
class ServiceCredentialTest(@Value("\${local.server.port}") private val port: Int) {
    private fun get(path: String, vararg credentials: String): HttpResponse<String> {
        val request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port$path")).timeout(Duration.ofSeconds(10))
        credentials.forEach { request.header("X-Service-Token", it) }
        return HttpClient.newHttpClient().use { it.send(request.build(), HttpResponse.BodyHandlers.ofString()) }
    }

    @Test
    fun privateRoutesRejectMissingForeignAndRepeatedCredentials() {
        for (path in listOf(operation, "/internal/unknown", "/internal", "/%69nternal/unknown", "//internal/unknown")) {
            val unknown = UUID.randomUUID().toString()
            for (credentials in listOf(emptyList(), listOf(""), listOf(unknown), listOf(own, own))) {
                val response = get(path, *credentials.toTypedArray())
                assertEquals(403, response.statusCode(), path)
                assertEquals("""{"code":"forbidden"}""", response.body())
            }
        }
    }

    @Test
    fun theCredentialOfThisServiceReachesRouting() {
        val response = get("/internal/unknown", own)
        assertEquals(404, response.statusCode())
        assertEquals("""{"code":"not_found"}""", response.body())
    }

    companion object {
        private const val operation = "/internal/v1/assignments/unknown?runId=unknown"
        private val own = UUID.randomUUID().toString()

        @JvmStatic
        @DynamicPropertySource
        fun credential(registry: DynamicPropertyRegistry) {
            registry.add("service.assignments-token") { own }
        }
    }
}
