package dev.urgencia.app

import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.sql.DriverManager
import java.time.Duration
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.context.ConfigurableApplicationContext
import tools.jackson.databind.json.JsonMapper

/**
 * The application started over a real PostgreSQL, twice in a row (SCN-003, SCN-004, SCN-033): the migrations run
 * from an empty schema, the events travel over HTTP, and after the second start the same requests, the same replies
 * and the same history are found. The browser opens a real session, with its origin, cookie and token, and keeps it
 * across the restart: the run of every request is the active run of that session.
 */
@Tag("postgres")
class PostgresApplicationTest {
    /** What a browser holds after opening a session. */
    private data class Session(val cookie: String, val csrf: String, val run: String)

    private val http = HttpClient.newHttpClient()
    private val json = JsonMapper()

    private fun launch(): ConfigurableApplicationContext = SpringApplicationBuilder(Application::class.java)
        .properties(
            "spring.datasource.url=${PostgresEventProcessorTest.Database.url}",
            "spring.datasource.username=${PostgresEventProcessorTest.Database.USER}",
            "spring.datasource.password=${PostgresEventProcessorTest.Database.appPassword}",
        )
        // A startup argument beats application.properties, which fixes the port; default properties do not.
        .run("--server.port=0")

    private fun event(id: String, patient: String, type: String, time: String, extra: String = "") =
        """{"event_id":"$id","paciente_id":"$patient","tipo":"$type","fecha_hora":"2026-12-16T$time:00-03:00"$extra}"""

    /** Opens a session as the browser does: a token from the bootstrap, then the session with the origin. */
    private fun open(port: Int): Session {
        val bootstrap = http.send(
            HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/api/v1/bootstrap")).timeout(Duration.ofSeconds(20)).GET().build(),
            HttpResponse.BodyHandlers.ofString(),
        )
        val response = http.send(
            HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/api/v1/sessions")).timeout(Duration.ofSeconds(20))
                .header("Origin", ORIGIN).header("X-CSRF-Token", json.readTree(bootstrap.body()).get("csrfToken").asString())
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString("{}")).build(),
            HttpResponse.BodyHandlers.ofString(),
        )
        assertEquals(201, response.statusCode())
        val body = json.readTree(response.body())
        return Session(
            response.headers().firstValue("Set-Cookie").orElseThrow().substringBefore(';'),
            body.get("csrfToken").asString(),
            body.get("runId").asString(),
        )
    }

    private fun post(port: Int, session: Session, key: String, body: String): HttpResponse<String> = http.send(
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/api/v1/events")).timeout(Duration.ofSeconds(20))
            .header("Cookie", session.cookie).header("X-CSRF-Token", session.csrf).header("Origin", ORIGIN)
            .header("Idempotency-Key", key).header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body)).build(),
        HttpResponse.BodyHandlers.ofString(),
    )

    private fun history(port: Int, session: Session): String = http.send(
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/api/v1/history")).timeout(Duration.ofSeconds(20))
            .header("Cookie", session.cookie).GET().build(),
        HttpResponse.BodyHandlers.ofString(),
    ).also { assertEquals(200, it.statusCode()) }.body()

    private fun scenario(port: Int, session: Session, key: String): HttpResponse<String> = http.send(
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/api/v1/scenarios")).timeout(Duration.ofSeconds(20))
            .header("Cookie", session.cookie).header("X-CSRF-Token", session.csrf).header("Origin", ORIGIN)
            .header("Idempotency-Key", key).header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString("""{"scenario":"empty"}""")).build(),
        HttpResponse.BodyHandlers.ofString(),
    )

    private fun get(port: Int, session: Session, path: String): String = http.send(
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/api/v1/$path")).timeout(Duration.ofSeconds(20))
            .header("Cookie", session.cookie).GET().build(),
        HttpResponse.BodyHandlers.ofString(),
    ).also { assertEquals(200, it.statusCode()) }.body()

    private fun <T> running(work: (Int) -> T): T {
        PostgresEventProcessorTest.Database.reset()
        return launch().use { work(port(it)) }
    }

    private fun port(context: ConfigurableApplicationContext): Int = requireNotNull(context.environment.getProperty("local.server.port")).toInt()

    @Test
    fun theHistoryRepliesAndKeysOfASessionSurviveARestartOfTheApplication() {
        PostgresEventProcessorTest.Database.reset()
        val arrival = event("EV-1", "PAC-1", "llegada", "10:00")
        val early = event("EV-2", "PAC-1", "alta", "10:05")
        val first = launch()
        val before: String
        val replies: List<String>
        val session: Session
        try {
            val port = port(first)
            session = open(port)
            replies = listOf(
                post(port, session, "key-1", arrival),
                post(port, session, "key-2", event("EV-3", "PAC-1", "triage", "10:10", ""","categoria":2""")),
                post(port, session, "key-3", early),
                post(port, session, "key-4", arrival),
                post(port, session, "key-5", event("EV-4", "PAC-1", "inicio_atencion", "10:20", ""","box":"BOX-1"""")),
                post(port, session, "key-6", event("EV-5", "PAC-1", "alta", "10:50")),
            ).map { assertEquals(200, it.statusCode()); it.body() }
            assertEquals(
                listOf("accepted", "accepted", "rejected", "duplicate", "accepted", "accepted"),
                replies.map { Regex("\"outcome\":\"(\\w+)\"").find(it)!!.groupValues[1] },
            )
            before = history(port, session)
        } finally {
            first.close()
        }

        val second = launch()
        try {
            val port = port(second)
            assertEquals(before, history(port, session))
            assertEquals(replies[0], post(port, session, "key-1", arrival).body())
            assertEquals(replies[2], post(port, session, "key-3", early).body())
            assertEquals("""{"outcome":"duplicate","reason":null}""", post(port, session, "key-7", early).body())
            assertTrue(post(port, session, "key-1", early).body().contains("idempotency_conflict"))
            val after = history(port, session)
            assertTrue(Regex("\"revision\"\\s*:\\s*7").containsMatchIn(after))
            assertEquals(4, Regex("\"correlationId\"").findAll(after).count())
            assertEquals(3, Regex("\"kind\"\\s*:\\s*\"(duplicate|rejected)\"").findAll(after).count())
        } finally {
            second.close()
        }
        val tables = DriverManager.getConnection(
            PostgresEventProcessorTest.Database.url, PostgresEventProcessorTest.Database.USER, PostgresEventProcessorTest.Database.appPassword,
        ).use { connection ->
            connection.prepareStatement("SELECT count(*) FROM received_event WHERE run_id = ?").use { statement ->
                statement.setString(1, session.run)
                statement.executeQuery().use { it.next(); it.getInt(1) }
            }
        }
        assertEquals(7, tables)
    }

    @Test
    fun aKeyIsSharedByTheEventsAndTheScenariosOfASession() = running { port ->
        val session = open(port)
        val arrival = event("EV-1", "PAC-1", "llegada", "10:00")

        val started = scenario(port, session, "key-a")
        assertEquals(201, started.statusCode())
        val clash = post(port, session, "key-a", arrival)
        assertEquals(409, clash.statusCode())
        assertEquals("""{"code":"idempotency_conflict"}""", clash.body())

        val accepted = post(port, session, "key-b", arrival)
        assertEquals(200, accepted.statusCode())
        val reused = scenario(port, session, "key-b")
        assertEquals(409, reused.statusCode())
        assertEquals("""{"code":"idempotency_conflict"}""", reused.body())

        // Each action still answers its own retry, and the refused ones changed nothing.
        assertEquals(started.body(), scenario(port, session, "key-a").body())
        assertEquals(accepted.body(), post(port, session, "key-b", arrival).body())
        assertEquals(1, json.readTree(get(port, session, "history")).get("revision").asInt())
    }

    @Test
    fun theRevisionOfTheRunIsTheSameInTheBootstrapTheEvidenceAndTheHistory() = running { port ->
        val session = open(port)
        val arrival = event("EV-1", "PAC-1", "llegada", "10:00")
        assertEquals(200, post(port, session, "key-1", arrival).statusCode())
        assertEquals(200, post(port, session, "key-2", arrival).statusCode())

        val revisions = listOf(
            get(port, session, "history"),
            get(port, session, "bootstrap"),
            get(port, session, "runs/${session.run}/evidence"),
        ).map { json.readTree(it).get("revision").asInt() }

        assertEquals(listOf(2, 2, 2), revisions)
    }

    @Test
    fun theMigrationsApplyInOrderToAnEmptyDatabaseAndTheEventsHangFromTheRunsOfTheSessions() = running {
        fun column(query: String, vararg values: String): List<String> = DriverManager.getConnection(
            PostgresEventProcessorTest.Database.url, PostgresEventProcessorTest.Database.USER, PostgresEventProcessorTest.Database.appPassword,
        ).use { connection ->
            connection.prepareStatement(query).use { statement ->
                values.forEachIndexed { index, value -> statement.setString(index + 1, value) }
                statement.executeQuery().use { rows -> generateSequence { if (rows.next()) rows.getString(1) else null }.toList() }
            }
        }
        fun parents(table: String) = column(
            "SELECT confrelid::regclass::text FROM pg_constraint WHERE conrelid = to_regclass(?) AND contype = 'f' ORDER BY 1",
            table,
        )

        // The application migrated an empty schema when it started: the sessions come first and the events hang from them.
        assertEquals(
            listOf("1:protect urgency schema", "2:sessions and runs", "3:process events"),
            column("SELECT version || ':' || description FROM flyway_schema_history WHERE success ORDER BY installed_rank"),
        )
        assertEquals(listOf("run"), parents("run_state"))
        assertEquals(listOf("session_action"), parents("event_reply"))
        assertEquals(listOf("run_state"), parents("received_event"))
    }

    private companion object {
        const val ORIGIN = "http://127.0.0.1:8080"
    }
}
