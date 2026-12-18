package dev.urgencia.beds

import java.io.File
import java.sql.Connection
import java.sql.DriverManager
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.sql.DataSource
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.http.HttpHeaders
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource

/**
 * One PostgreSQL for the whole run of the tests: a throwaway container of the image the Compose stack uses, or the
 * server named by `URGENCY_TEST_POSTGRES` (`host:port`, administrator `postgres` without password) for machines
 * without Docker. Nothing is downloaded, and the container is removed when the JVM ends. Passwords are random and
 * never printed.
 */
object BedsDatabase {
    private const val USER = "beds_app"
    private val password = UUID.randomUUID().toString()
    private val configured: String? = System.getenv("URGENCY_TEST_POSTGRES")?.takeIf { it.isNotBlank() }
    private val adminPassword: String = if (configured != null) "" else UUID.randomUUID().toString()
    private val address: String = configured ?: container()
    private val url: String get() = "jdbc:postgresql://$address/urgency?currentSchema=beds"

    init {
        DriverManager.setLoginTimeout(5)
        admin().use { connection ->
            val known = connection.prepareStatement("SELECT 1 FROM pg_roles WHERE rolname = ?").use { query ->
                query.setString(1, USER)
                query.executeQuery().use { it.next() }
            }
            // A statement about a role takes no parameters: the server quotes the name and the password itself.
            val change = connection.prepareStatement("SELECT format('ALTER ROLE %I PASSWORD %L', ?, ?)").use { query ->
                query.setString(1, USER)
                query.setString(2, password)
                query.executeQuery().use { it.next(); it.getString(1) }
            }
            connection.createStatement().use { statement ->
                if (!known) statement.execute("CREATE ROLE beds_app LOGIN")
                statement.execute(change)
            }
        }
    }

    fun dataSource(): DataSource = DriverManagerDataSource(url, USER, password)

    /** An empty schema with the migrations of the service, as the service leaves it when it starts. */
    fun reset() {
        admin().use { connection ->
            connection.createStatement().use {
                it.execute("DROP SCHEMA IF EXISTS beds CASCADE")
                it.execute("CREATE SCHEMA beds AUTHORIZATION beds_app")
            }
        }
        Flyway.configure().dataSource(url, USER, password).schemas("beds").defaultSchema("beds")
            .createSchemas(false).locations("classpath:db/migration").load().migrate()
    }

    private fun admin(): Connection = DriverManager.getConnection("jdbc:postgresql://$address/urgency", "postgres", adminPassword)

    private fun container(): String {
        val image = File(System.getProperty("composeFile", "compose.yaml")).takeIf { it.isFile }?.readText()
            ?.let { Regex("image:\\s*(postgres:\\S+)").find(it)?.groupValues?.get(1) } ?: "postgres:18"
        val id = docker(
            "run", "--rm", "-d", "--pull=never", "-e", "POSTGRES_PASSWORD", "-e", "POSTGRES_DB=urgency", "-p", "127.0.0.1::5432",
            image, "-c", "fsync=off",
        ).trim()
        Runtime.getRuntime().addShutdownHook(Thread { runCatching { docker("rm", "-f", id) } })
        val mapped = "127.0.0.1:" + docker("port", id, "5432/tcp").lines().first().trim().substringAfterLast(':')
        val deadline = System.nanoTime() + Duration.ofSeconds(120).toNanos()
        while (true) {
            try {
                DriverManager.getConnection("jdbc:postgresql://$mapped/urgency", "postgres", adminPassword).use { return mapped }
            } catch (_: java.sql.SQLException) {
                check(System.nanoTime() < deadline) { "PostgreSQL did not accept connections in time" }
                Thread.sleep(500)
            }
        }
    }

    /** Runs docker and returns what it printed. Its errors are discarded, so they never mix with the answer. */
    private fun docker(vararg arguments: String): String {
        val builder = ProcessBuilder(listOf("docker") + arguments).redirectError(ProcessBuilder.Redirect.DISCARD)
        builder.environment()["POSTGRES_PASSWORD"] = adminPassword
        val process = builder.start()
        process.outputStream.close()
        // What docker prints here is a few lines, so waiting for it to end before reading cannot block it.
        if (!process.waitFor(120, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            error("docker ${arguments.first()} did not finish in time")
        }
        check(process.exitValue() == 0) { "docker ${arguments.first()} failed with exit ${process.exitValue()}: is the image present?" }
        return process.inputStream.bufferedReader().readText()
    }
}

/**
 * The turns of the shared profile stored in PostgreSQL, as the service migrates them. The database lists the turns
 * saved within a window and measures how long ago each was saved with its own clock, so an instance whose clock reads
 * another date keeps the places for the idle time all the same.
 */
@Tag("recovery")
class PostgresRunStoreTest {
    private val jdbc = JdbcTemplate(BedsDatabase.dataSource())
    private val store = JdbcRunStore(jdbc)
    private val credential = UUID.randomUUID().toString()
    private val body = "{\"paciente_id\":\"PAC-103\",\"clave\":\"op-21\"}"

    @BeforeEach
    fun reset() = BedsDatabase.reset()

    /** Dates the last save of [run] some [seconds] before now, or after now when they are negative. */
    private fun saved(run: String, seconds: Long) {
        val changed = jdbc.update(
            "UPDATE beds.run_state SET updated_at = now() - make_interval(secs => ?) WHERE run_id = ?",
            seconds.toDouble(),
            run,
        )
        assertEquals(1, changed)
    }

    private fun near(expected: Duration, found: Duration?) =
        assertTrue(found != null && found >= expected && found < expected + Duration.ofSeconds(30), "$found is not near $expected")

    private fun session() = "run-" + UUID.randomUUID()

    private fun instance(clock: Clock) = BedsAvailability(
        "shared", "", "", "", credential, BedSimulator(store, Pause {}, 7, true, 10, SimulationMode.SUCCESS), 1, 360, clock,
    )

    private fun headers(run: String) = HttpHeaders().apply {
        add("X-Run-Id", run)
        add("X-Service-Token", credential)
    }

    private fun served(beds: BedsAvailability, run: String): Int = beds.status(headers(run)).statusCode.value()

    @Test
    fun theTurnsSavedWithinTheWindowAreListedWithTheirAges() {
        val (fresh, old, expired, ahead) = List(4) { session() }
        for (run in listOf(fresh, old, expired, ahead)) store.save(run, "{}")
        saved(old, Duration.ofMinutes(359).toSeconds())
        saved(expired, Duration.ofMinutes(361).toSeconds())
        saved(ahead, -Duration.ofMinutes(10).toSeconds())

        val listed = store.recent(Duration.ofHours(6))
        assertEquals(setOf(fresh, old, ahead), listed.keys)
        near(Duration.ZERO, listed[fresh])
        near(Duration.ofMinutes(359), listed[old])
        assertEquals(Duration.ZERO, listed[ahead], "a save dated after now is as recent as one made now")
        assertEquals(setOf(fresh, ahead), store.recent(Duration.ofHours(1)).keys)

        // A new save starts the age again and keeps one row for the turn.
        store.save(old, "{\"saved\":2}")
        near(Duration.ZERO, store.recent(Duration.ofHours(6))[old])
        assertEquals("{\"saved\":2}", store.load(old))
        assertEquals(4L, jdbc.queryForObject("SELECT count(*) FROM beds.run_state", Long::class.java))
    }

    @Test
    fun aRestartedInstanceWithAnotherClockKeepsThePlacesForTheIdleTime() {
        val (kept, refused) = List(2) { session() }
        val now = Instant.now()
        assertEquals(200, instance(Clock.fixed(now, ZoneOffset.UTC)).assign(headers(kept), body).statusCode.value())
        saved(kept, Duration.ofMinutes(350).toSeconds())

        for (date in listOf(now - Duration.ofDays(400), now + Duration.ofDays(400))) {
            val restarted = instance(Clock.fixed(date, ZoneOffset.UTC))
            assertEquals(403, served(restarted, refused), "the turn saved 350 minutes ago keeps its place: $date")
            assertEquals(1, (restarted.status(headers(kept)).body as List<*>).size, "$date")
        }

        saved(kept, Duration.ofMinutes(370).toSeconds())
        val restarted = instance(Clock.fixed(now + Duration.ofDays(400), ZoneOffset.UTC))
        assertEquals(200, served(restarted, refused), "the turn idle for 370 minutes has freed its place")
        assertEquals(403, served(restarted, kept), "and it needs a free place again")
    }
}
