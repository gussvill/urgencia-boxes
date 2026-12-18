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

    private fun scenario(port: Int, session: Session, key: String, name: String = "empty"): HttpResponse<String> = http.send(
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/api/v1/scenarios")).timeout(Duration.ofSeconds(20))
            .header("Cookie", session.cookie).header("X-CSRF-Token", session.csrf).header("Origin", ORIGIN)
            .header("Idempotency-Key", key).header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString("""{"scenario":"$name"}""")).build(),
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
    fun aScenarioOfTheQueueIsLoadedInTheTransactionThatOpensItsRunAndItsRevisionIsTheOneEveryReadReports() = running { port ->
        val session = open(port)

        val started = scenario(port, session, "key-queue", "queue")
        assertEquals(201, started.statusCode())
        val run = json.readTree(started.body()).get("runId").asString()
        val revision = json.readTree(started.body()).get("revision").asInt()

        // Eight events and the advance of the clock to 11:05: nine revisions, the same in every place that reports one.
        assertEquals(9, revision)
        val reads = listOf("history", "queue", "alerts", "bootstrap", "runs/$run/evidence").map { json.readTree(get(port, session, it)) }
        assertEquals(List(5) { revision }, reads.map { it.get("revision").asInt() })
        assertEquals(List(5) { run }, listOf(reads[0], reads[1], reads[2], reads[3], reads[4]).map { it.get("runId").asString() })
        val queue = json.readValue(get(port, session, "queue"), Map::class.java)
        assertEquals(
            listOf("PAC-103", "PAC-104", "PAC-101", "PAC-102"),
            (queue["items"] as? List<*>)?.map { (it as Map<*, *>)["patientId"] },
            queue.keys.toString(),
        )
        assertEquals(started.body(), scenario(port, session, "key-queue", "queue").body())
        assertEquals(8, count(Tally.EVENTS, run))
        assertEquals(1, count(Tally.ESCALATIONS, run))
        assertEquals(3, count(Tally.ALERTS, run))
        assertEquals(2, count(Tally.RUNS_OF_ITS_SESSION, run))
        assertEquals(422, scenario(port, session, "key-unknown", "unknown").statusCode())
        assertEquals(2, count(Tally.RUNS_OF_ITS_SESSION, run))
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
        // The versions after the fourth belong to later tasks and are not read here.
        assertEquals(
            listOf("1:protect urgency schema", "2:sessions and runs", "3:process events", "4:queue and alerts"),
            column(
                "SELECT version || ':' || description FROM flyway_schema_history " +
                    "WHERE success AND CAST(version AS integer) <= 4 ORDER BY installed_rank",
            ),
        )
        assertEquals(listOf("run"), parents("run_state"))
        assertEquals(listOf("session_action"), parents("event_reply"))
        assertEquals(listOf("run_state"), parents("received_event"))
        // What the queue and the replay keep hangs from the state of the run too, so it goes with the run.
        for (table in listOf("run_profile", "queue_alert", "queue_escalation", "queue_correction", "replay_snapshot")) {
            assertEquals(listOf("run_state"), parents(table), table)
        }
    }

    private fun import(port: Int, session: Session, key: String, body: ByteArray): HttpResponse<String> = http.send(
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/api/v1/imports")).timeout(Duration.ofSeconds(20))
            .header("Cookie", session.cookie).header("X-CSRF-Token", session.csrf).header("Origin", ORIGIN)
            .header("Idempotency-Key", key).header("Content-Type", "application/x-ndjson")
            .POST(HttpRequest.BodyPublishers.ofByteArray(body)).build(),
        HttpResponse.BodyHandlers.ofString(),
    )

    private fun fetch(port: Int, session: Session, path: String): HttpResponse<String> = http.send(
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/api/v1/$path")).timeout(Duration.ofSeconds(20))
            .header("Cookie", session.cookie).GET().build(),
        HttpResponse.BodyHandlers.ofString(),
    )

    /** The rows the tests count for a run. Each one is a whole statement with the id of the run as its only value. */
    private enum class Tally(val statement: String) {
        EVENTS("SELECT count(*) FROM received_event WHERE run_id = ?"),
        ESCALATIONS("SELECT count(*) FROM queue_escalation WHERE run_id = ?"),
        ALERTS("SELECT count(*) FROM queue_alert WHERE run_id = ?"),
        RUNS_OF_ITS_SESSION("SELECT count(*) FROM run WHERE session_digest = (SELECT session_digest FROM run WHERE run_id = ?)"),
        RUNS_OF_OTHER_SESSIONS("SELECT count(*) FROM run WHERE session_digest <> (SELECT session_digest FROM run WHERE run_id = ?)"),
    }

    private fun count(rows: Tally, runId: String): Int = DriverManager.getConnection(
        PostgresEventProcessorTest.Database.url, PostgresEventProcessorTest.Database.USER, PostgresEventProcessorTest.Database.appPassword,
    ).use { connection ->
        connection.prepareStatement(rows.statement).use { statement ->
            statement.setString(1, runId)
            statement.executeQuery().use { it.next(); it.getInt(1) }
        }
    }

    @Test
    fun anImportOfASessionIsIdempotentAndEveryRunOfTheSessionKeepsItsEvidenceAcrossARestart() {
        PostgresEventProcessorTest.Database.reset()
        val file = ReplayScenariosTest.syntheticDay()
        val first = launch()
        val session: Session
        val other: Session
        val imported: String
        val evidence: String
        try {
            val port = port(first)
            session = open(port)
            other = open(port)
            assertEquals(200, post(port, session, "key-event", event("EV-1", "PAC-1", "llegada", "10:00")).statusCode())

            val answer = import(port, session, "import-key", file)
            assertEquals(202, answer.statusCode())
            imported = json.readTree(answer.body()).get("runId").asString()
            // The same file under the same key is the same answer and opens no other run.
            assertEquals(answer.body(), import(port, session, "import-key", file).body())
            // Another file, or a key that an event used, is a conflict that opens nothing.
            assertEquals("""{"code":"idempotency_conflict"}""", import(port, session, "import-key", ReplayScenariosTest.busyDay()).body())
            assertEquals(409, import(port, session, "key-event", file).statusCode())
            // The same key in another session is another action.
            assertEquals(202, import(port, other, "import-key", file).statusCode())
            assertEquals(2, count(Tally.RUNS_OF_OTHER_SESSIONS, imported))
            assertEquals(2, count(Tally.RUNS_OF_ITS_SESSION, imported))

            evidence = get(port, session, "runs/$imported/evidence")
            assertEquals("replay", json.readTree(evidence).get("mode").asString())
            // A previous run of the session is readable, and the run of another session is not.
            assertEquals("live", json.readTree(get(port, session, "runs/${session.run}/evidence")).get("mode").asString())
            assertEquals(404, fetch(port, other, "runs/$imported/evidence").statusCode())
            assertEquals(404, fetch(port, other, "runs/${session.run}/evidence").statusCode())
        } finally {
            first.close()
        }

        val second = launch()
        try {
            val port = port(second)
            assertEquals(evidence, get(port, session, "runs/$imported/evidence"))
            assertEquals(202, import(port, session, "import-key", file).statusCode())
            assertEquals(imported, json.readTree(import(port, session, "import-key", file).body()).get("runId").asString())
            assertEquals(2, count(Tally.RUNS_OF_ITS_SESSION, imported))
            assertEquals("replay", json.readTree(get(port, session, "queue")).get("mode").asString())
            assertEquals(409, post(port, session, "key-after", event("EV-2", "PAC-2", "llegada", "10:01")).statusCode())
        } finally {
            second.close()
        }
    }

    private companion object {
        const val ORIGIN = "http://127.0.0.1:8080"
    }
}
