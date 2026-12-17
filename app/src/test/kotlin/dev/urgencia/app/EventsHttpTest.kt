package dev.urgencia.app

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
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Primary

/** The event routes over real HTTP in the application, with the in-memory store and a scope read from a header. */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "spring.autoconfigure.exclude=org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration," +
            "org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration",
    ],
)
@Import(EventsHttpTest.Wiring::class)
class EventsHttpTest {
    @TestConfiguration(proxyBeanMethods = false)
    class Wiring {
        @Bean
        @Primary
        fun store(): EventStore = EventProcessorTest.MemoryStore()

        @Bean
        @Primary
        fun scope(): RunScope = RunScope { it.getHeader("X-Test-Run") }
    }

    private val arrival = """{"event_id":"EV-1","paciente_id":"PAC-1","tipo":"llegada","fecha_hora":"2026-12-16T10:00:00-03:00"}"""

    private fun send(port: Int, request: (HttpRequest.Builder) -> HttpRequest.Builder): HttpResponse<String> =
        HttpClient.newHttpClient().use { client ->
            val builder = HttpRequest.newBuilder().timeout(Duration.ofSeconds(10))
            client.send(request(builder).build(), HttpResponse.BodyHandlers.ofString())
        }

    @Test
    fun theEventsAndTheHistoryOfARunTravelOverHttp(@Value("\${local.server.port}") port: Int) {
        val events = URI.create("http://127.0.0.1:$port/api/v1/events")
        val history = URI.create("http://127.0.0.1:$port/api/v1/history")

        val anonymous = send(port) { it.uri(events).header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(arrival)) }
        assertEquals(401, anonymous.statusCode())

        val post = { key: String, body: String ->
            send(port) {
                it.uri(events).header("X-Test-Run", "run-http").header("Idempotency-Key", key)
                    .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body))
            }
        }
        val accepted = post("key-1", arrival)
        assertEquals(200, accepted.statusCode())
        assertEquals("""{"outcome":"accepted","reason":null}""", accepted.body())
        assertTrue(accepted.headers().firstValue("Content-Type").orElse("").startsWith("application/json"))
        assertEquals(accepted.body(), post("key-1", arrival).body())
        assertEquals("""{"outcome":"duplicate","reason":null}""", post("key-2", arrival).body())
        assertEquals(422, post("key-3", arrival.replace("llegada", "alta").replace("}", ",\"box\":\"B\"}")).statusCode())
        assertEquals(415, send(port) { it.uri(events).header("X-Test-Run", "run-http").header("Idempotency-Key", "k").POST(HttpRequest.BodyPublishers.ofString(arrival)) }.statusCode())

        val read = send(port) { it.uri(history).header("X-Test-Run", "run-http").GET() }
        assertEquals(200, read.statusCode())
        assertTrue(Regex("\"runId\"\\s*:\\s*\"run-http\"").containsMatchIn(read.body()))
        assertTrue(Regex("\"correlationId\"\\s*:\\s*\"EV-1\"").containsMatchIn(read.body()))
        assertEquals(401, send(port) { it.uri(history).GET() }.statusCode())
    }
}
