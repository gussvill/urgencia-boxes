package dev.urgencia.app

import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.sql.DriverManager
import java.time.Duration
import java.util.UUID
import java.util.function.Supplier
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.context.ApplicationContextInitializer
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.context.support.GenericApplicationContext

/**
 * The application started over a real PostgreSQL, twice in a row (SCN-003, SCN-004, SCN-033): the migrations run
 * from an empty schema, the events travel over HTTP, and after the second start the same requests, the same replies
 * and the same history are found. The run is read from a header, in place of the session layer.
 */
@Tag("postgres")
class PostgresApplicationTest {
    private val run = "run-" + UUID.randomUUID().toString().take(8)
    private val http = HttpClient.newHttpClient()

    private fun launch(): ConfigurableApplicationContext = SpringApplicationBuilder(Application::class.java)
        .initializers(
            ApplicationContextInitializer<ConfigurableApplicationContext> {
                (it as GenericApplicationContext).registerBean(RunScope::class.java, Supplier { RunScope { request -> request.getHeader("X-Test-Run") } })
            },
        )
        .properties(
            "spring.datasource.url=${PostgresEventProcessorTest.Database.url}",
            "spring.datasource.username=${PostgresEventProcessorTest.Database.USER}",
            "spring.datasource.password=${PostgresEventProcessorTest.Database.appPassword}",
        )
        // A startup argument beats application.properties, which fixes the port; default properties do not.
        .run("--server.port=0")

    private fun event(id: String, patient: String, type: String, time: String, extra: String = "") =
        """{"event_id":"$id","paciente_id":"$patient","tipo":"$type","fecha_hora":"2026-12-16T$time:00-03:00"$extra}"""

    private fun post(port: Int, key: String, body: String): HttpResponse<String> = http.send(
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/api/v1/events")).timeout(Duration.ofSeconds(20))
            .header("X-Test-Run", run).header("Idempotency-Key", key).header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body)).build(),
        HttpResponse.BodyHandlers.ofString(),
    )

    private fun history(port: Int): String = http.send(
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/api/v1/history")).timeout(Duration.ofSeconds(20))
            .header("X-Test-Run", run).GET().build(),
        HttpResponse.BodyHandlers.ofString(),
    ).also { assertEquals(200, it.statusCode()) }.body()

    private fun port(context: ConfigurableApplicationContext): Int = requireNotNull(context.environment.getProperty("local.server.port")).toInt()

    @Test
    fun theHistoryRepliesAndKeysOfARunSurviveARestartOfTheApplication() {
        PostgresEventProcessorTest.Database.reset()
        val arrival = event("EV-1", "PAC-1", "llegada", "10:00")
        val early = event("EV-2", "PAC-1", "alta", "10:05")
        val first = launch()
        val before: String
        val replies: List<String>
        try {
            val port = port(first)
            replies = listOf(
                post(port, "key-1", arrival),
                post(port, "key-2", event("EV-3", "PAC-1", "triage", "10:10", ""","categoria":2""")),
                post(port, "key-3", early),
                post(port, "key-4", arrival),
                post(port, "key-5", event("EV-4", "PAC-1", "inicio_atencion", "10:20", ""","box":"BOX-1"""")),
                post(port, "key-6", event("EV-5", "PAC-1", "alta", "10:50")),
            ).map { assertEquals(200, it.statusCode()); it.body() }
            assertEquals(
                listOf("accepted", "accepted", "rejected", "duplicate", "accepted", "accepted"),
                replies.map { Regex("\"outcome\":\"(\\w+)\"").find(it)!!.groupValues[1] },
            )
            before = history(port)
        } finally {
            first.close()
        }

        val second = launch()
        try {
            val port = port(second)
            assertEquals(before, history(port))
            assertEquals(replies[0], post(port, "key-1", arrival).body())
            assertEquals(replies[2], post(port, "key-3", early).body())
            assertEquals("""{"outcome":"duplicate","reason":null}""", post(port, "key-7", early).body())
            assertTrue(post(port, "key-1", early).body().contains("idempotency_conflict"))
            val after = history(port)
            assertTrue(Regex("\"revision\"\\s*:\\s*7").containsMatchIn(after))
            assertEquals(4, Regex("\"correlationId\"").findAll(after).count())
            assertEquals(3, Regex("\"kind\"\\s*:\\s*\"(duplicate|rejected)\"").findAll(after).count())
        } finally {
            second.close()
        }
        val tables = DriverManager.getConnection(
            PostgresEventProcessorTest.Database.url, PostgresEventProcessorTest.Database.USER, PostgresEventProcessorTest.Database.appPassword,
        ).use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery("SELECT count(*) FROM received_event WHERE run_id = '$run'").use { it.next(); it.getInt(1) }
            }
        }
        assertEquals(7, tables)
    }
}
