package dev.urgencia.assignments

import java.io.File
import java.sql.Connection
import java.sql.DriverManager
import java.time.Duration
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.sql.DataSource
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.dao.DuplicateKeyException
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.transaction.support.TransactionTemplate

/**
 * One PostgreSQL for the whole run of the tests: a throwaway container of the image the Compose stack uses, or the
 * server named by `URGENCY_TEST_POSTGRES` (`host:port`, administrator `postgres` without password) for machines
 * without Docker. Nothing is downloaded, and the container is removed when the JVM ends. Passwords are random and
 * never printed.
 */
object AssignmentsDatabase {
    private const val USER = "assignments_app"
    private val password = UUID.randomUUID().toString()
    private val configured: String? = System.getenv("URGENCY_TEST_POSTGRES")?.takeIf { it.isNotBlank() }
    private val adminPassword: String = if (configured != null) "" else UUID.randomUUID().toString()
    private val address: String = configured ?: container()
    private val url: String get() = "jdbc:postgresql://$address/urgency?currentSchema=assignments"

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
                if (!known) statement.execute("CREATE ROLE assignments_app LOGIN")
                statement.execute(change)
            }
        }
    }

    fun dataSource(): DataSource = DriverManagerDataSource(url, USER, password)

    /** The properties the service needs to use this database. */
    fun properties(): Map<String, String> =
        mapOf("spring.datasource.url" to url, "spring.datasource.username" to USER, "spring.datasource.password" to password)

    /** An empty schema with the migrations of the service, as the service leaves it when it starts. */
    fun reset() {
        admin().use { connection ->
            connection.createStatement().use {
                it.execute("DROP SCHEMA IF EXISTS assignments CASCADE")
                it.execute("CREATE SCHEMA assignments AUTHORIZATION assignments_app")
            }
        }
        Flyway.configure().dataSource(url, USER, password).schemas("assignments").defaultSchema("assignments")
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

private fun postgres(): AssignmentStore {
    val source = AssignmentsDatabase.dataSource()
    return JdbcAssignmentStore(JdbcClient.create(source), TransactionTemplate(DataSourceTransactionManager(source)))
}

/** The same orders, with every decision stored in PostgreSQL. */
@Tag("recovery")
class PostgresAssignmentsTest : AssignmentScenariosTest() {
    override fun connect(): AssignmentStore = postgres()

    @BeforeEach
    fun begin() {
        AssignmentsDatabase.reset()
        start()
    }
}

/** Stops, races and outages over PostgreSQL, and what only the database can refuse. */
@Tag("recovery")
class PostgresRecoveryTest : RecoveryScenariosTest() {
    override fun connect(): AssignmentStore = postgres()

    @BeforeEach
    fun begin() {
        AssignmentsDatabase.reset()
        start()
    }

    @Test
    fun scn023_theDatabaseRefusesASecondHolderOfTheSameBox() {
        beds.script("op-1", Assigned("BOX-1"))
        beds.script("op-2", NoCapacity)
        work(admit("op-1"))
        val second = admit("op-2").also { work(it) }
        assertThrows(DuplicateKeyException::class.java) {
            store.transaction {
                store.save(operation(second).copy(status = Status.RESERVED, resolution = Resolution.CONFIRMED, box = "BOX-1"))
            }
        }
        assertState(second, Status.PENDING, Resolution.NO_CAPACITY, 1)
    }

    @Test
    fun scn025_theDatabaseRefusesARepeatedOrAFourthAttempt() {
        val key = exhaust("op-1")
        assertThrows(DuplicateKeyException::class.java) { store.transaction { store.consume(key, 3, time.now) } }
        assertThrows(DataIntegrityViolationException::class.java) { store.transaction { store.consume(key, 4, time.now) } }
        assertEquals(3, endings(key).size)
    }
}
