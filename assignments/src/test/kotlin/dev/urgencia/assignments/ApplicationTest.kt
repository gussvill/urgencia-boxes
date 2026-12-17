package dev.urgencia.assignments

import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.test.context.SpringBootTest

// This HTTP smoke test is self-contained. The Compose suite verifies the real database and migrations.
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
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
}
