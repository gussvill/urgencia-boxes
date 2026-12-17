package dev.urgencia.app

import java.io.File
import java.sql.Connection
import java.sql.DriverManager
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.sql.DataSource
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.dao.DuplicateKeyException
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.transaction.support.TransactionTemplate

/**
 * The scenarios of [EventScenariosTest] over PostgreSQL (SCN-003, SCN-004, SCN-033), plus what only the database
 * can show: its own refusal of a second holder, a second original or a second step, and writers that really race.
 * A restart replaces the processor, the store and the connections by new ones over the stored rows.
 */
@Tag("postgres")
class PostgresEventProcessorTest : EventScenariosTest() {
    /**
     * One PostgreSQL for the whole run of the tests: a throwaway container of the image the Compose stack uses, or
     * the server named by `URGENCY_TEST_POSTGRES` (`host:port`, administrator `postgres` without password) for
     * machines without Docker. The image must already be present locally: nothing is downloaded, and without it
     * the tests fail at once without leaving a container. The container is removed when the JVM ends. Passwords are
     * random and never printed.
     *
     * Warning: [reset] runs `DROP SCHEMA urgency CASCADE` on the server, and the setup sets the password of the role
     * `urgency_app`, so `URGENCY_TEST_POSTGRES` must name a server that can be thrown away.
     */
    object Database {
        const val USER = "urgency_app" // the DDL below names the role literally, as PostgreSQL cannot bind an identifier
        private val password = UUID.randomUUID().toString()
        private val configured: String? = System.getenv("URGENCY_TEST_POSTGRES")?.takeIf { it.isNotBlank() }
        private val adminPassword: String = if (configured != null) "" else UUID.randomUUID().toString()
        private val address: String = configured ?: container()

        val url: String get() = "jdbc:postgresql://$address/urgency?currentSchema=urgency"
        val appPassword: String get() = password

        init {
            DriverManager.setLoginTimeout(5)
            // PostgreSQL does not bind identifiers or the password of a role, so the statements name the role
            // literally and the server quotes the identifier and the password with format().
            admin().use { connection ->
                val exists = connection.prepareStatement("SELECT count(*) FROM pg_roles WHERE rolname = ?").use { statement ->
                    statement.setString(1, USER)
                    statement.executeQuery().use { it.next(); it.getInt(1) } > 0
                }
                val alter = connection.prepareStatement("SELECT format('ALTER ROLE %I PASSWORD %L', ?::text, ?::text)").use { statement ->
                    statement.setString(1, USER)
                    statement.setString(2, password)
                    statement.executeQuery().use { it.next(); it.getString(1) }
                }
                connection.createStatement().use {
                    if (!exists) it.execute("CREATE ROLE urgency_app LOGIN")
                    it.execute(alter)
                    it.execute("CREATE SCHEMA IF NOT EXISTS urgency AUTHORIZATION urgency_app")
                }
            }
        }

        fun dataSource(): DataSource = DriverManagerDataSource(url, USER, password)

        /** Applies the migrations of the application, as the application does when it starts. */
        fun migrate() {
            Flyway.configure().dataSource(url, USER, password).schemas("urgency").defaultSchema("urgency")
                .createSchemas(false).locations("classpath:db/migration").load().migrate()
        }

        /** Drops everything of the application, so the next start migrates an empty schema. */
        fun reset() = admin().use { connection ->
            connection.createStatement().use {
                it.execute("DROP SCHEMA IF EXISTS urgency CASCADE")
                it.execute("CREATE SCHEMA urgency AUTHORIZATION urgency_app")
            }
        }

        private fun admin(): Connection = DriverManager.getConnection("jdbc:postgresql://$address/urgency", "postgres", adminPassword)

        private fun container(): String {
            val image = File(System.getProperty("composeFile", "compose.yaml")).takeIf { it.isFile }?.readText()
                ?.let { Regex("""image:\s*(postgres:\S+)""").find(it)?.groupValues?.get(1) } ?: "postgres:18"
            val id = try {
                docker(listOf("run", "--rm", "-d", "--pull=never", "-e", "POSTGRES_PASSWORD", "-e", "POSTGRES_DB=urgency", "-p", "127.0.0.1::5432", image, "-c", "fsync=off")).trim()
            } catch (failure: IllegalStateException) {
                throw IllegalStateException("Could not start $image: have it locally (docker pull $image) or set URGENCY_TEST_POSTGRES to host:port", failure)
            }
            Runtime.getRuntime().addShutdownHook(Thread { runCatching { docker(listOf("rm", "-f", id)) } })
            val mapped = docker(listOf("port", id, "5432/tcp")).lines().first().trim()
            val address = "127.0.0.1:" + mapped.substringAfterLast(':')
            val deadline = System.nanoTime() + Duration.ofSeconds(120).toNanos()
            while (true) {
                try {
                    DriverManager.getConnection("jdbc:postgresql://$address/urgency", "postgres", adminPassword).use { return address }
                } catch (_: java.sql.SQLException) {
                    check(System.nanoTime() < deadline) { "PostgreSQL did not accept connections in time" }
                    Thread.sleep(500)
                }
            }
        }

        /** Runs docker and returns what it printed. Its errors are discarded, so they never mix with the answer. */
        private fun docker(arguments: List<String>): String {
            val builder = ProcessBuilder(listOf("docker") + arguments).redirectError(ProcessBuilder.Redirect.DISCARD)
            builder.environment()["POSTGRES_PASSWORD"] = adminPassword
            val process = builder.start()
            process.outputStream.close()
            // What docker prints here is a few lines, so waiting for it to end before reading cannot block it.
            if (!process.waitFor(120, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                throw IllegalStateException("docker ${arguments.first()} did not finish in time")
            }
            check(process.exitValue() == 0) { "docker ${arguments.first()} failed with exit ${process.exitValue()}" }
            return process.inputStream.bufferedReader().readText()
        }
    }

    override fun open(): EventProcessor {
        Database.migrate()
        val source = Database.dataSource()
        return EventProcessor(JdbcEventStore(JdbcClient.create(source), TransactionTemplate(DataSourceTransactionManager(source))), clock)
    }

    private fun sessions(): JdbcSessionStore {
        val source = Database.dataSource()
        return JdbcSessionStore(JdbcClient.create(source), TransactionTemplate(DataSourceTransactionManager(source)))
    }

    override fun enroll(session: String, runId: String) {
        val sessions = sessions()
        sessions.transaction {
            sessions.addSession(StoredSession(session, clock.now, clock.now, Budget(clock.now, 0)))
            sessions.addRun(session, Run(runId, 1, 0))
        }
    }

    override fun startRun(session: String, runId: String) {
        val sessions = sessions()
        sessions.transaction { sessions.addRun(session, Run(runId, sessions.activeRun(session).ordinal + 1, 0)) }
    }

    private fun stored(receipt: Long, id: String, visit: String, kind: EventKind, box: String?, to: String, original: Boolean = true) = StoredEvent(
        receipt, id, original, "PAC-$visit", kind, Instant.parse("2026-12-16T13:00:00Z"), null, box, Outcome.ACCEPTED, null,
        visit, receipt, "from", to, if (kind == EventKind.CARE_START) true else null,
    )

    private fun store(): JdbcEventStore {
        val source = Database.dataSource()
        return JdbcEventStore(JdbcClient.create(source), TransactionTemplate(DataSourceTransactionManager(source)))
    }

    @Test
    fun theDatabaseRefusesASecondHolderOfTheSameBox() {
        val store = store()
        store.transaction {
            store.lock(run, clock.now)
            store.add(run, stored(1, "EV-1", "V1", EventKind.CARE_START, "BOX-1", "in_care"))
        }

        assertThrows(DuplicateKeyException::class.java) {
            store.transaction { store.add(run, stored(2, "EV-2", "V2", EventKind.CARE_START, "BOX-1", "in_care")) }
        }
        store.transaction {
            store.release(run, "V1", 3)
            store.add(run, stored(4, "EV-4", "V2", EventKind.CARE_START, "BOX-1", "in_care"))
        }
        assertEquals("V2", store.transaction { store.occupant(run, "BOX-1") })
    }

    @Test
    fun theDatabaseRefusesASecondOriginalOfAnIdentifierAndASecondEntryIntoAState() {
        val store = store()
        store.transaction {
            store.lock(run, clock.now)
            store.add(run, stored(1, "EV-1", "V1", EventKind.ARRIVAL, null, "waiting_triage"))
        }

        assertThrows(DuplicateKeyException::class.java) {
            store.transaction { store.add(run, stored(2, "EV-1", "V9", EventKind.ARRIVAL, null, "waiting_triage")) }
        }
        assertThrows(DuplicateKeyException::class.java) {
            store.transaction { store.add(run, stored(2, "EV-2", "V1", EventKind.ARRIVAL, null, "waiting_triage")) }
        }
        // A repeat is a further row that does not claim the identifier.
        store.transaction { store.add(run, stored(2, "EV-1", "V9", EventKind.ARRIVAL, null, "waiting", original = false).copy(outcome = Outcome.DUPLICATE, visitId = null, sequence = null, fromState = null, toState = null)) }
        assertEquals(2, store.transaction { store.events(run, 10).size })
    }

    @Test
    fun simultaneousStartsOnOneBoxLeaveASingleHolder() {
        val patients = (1..8).map { "PAC-$it" }
        patients.forEachIndexed { index, patient ->
            send(arrival("EV-A$index", patient, "08:00"))
            send(triage("EV-T$index", patient, "08:10"))
        }
        val replies = race(patients.size) { index -> send(start("EV-S$index", patients[index], "08:20", "BOX-1"), "key-start-$index") }

        assertTrue(replies.all { outcome(it) == "accepted" to null })
        val history = history()
        assertEquals(7, rows(history, "items").count { it["kind"] == "box_overlap" })
        assertEquals(24, rows(history, "transitions").size)
        assertEquals((1..24).map { it.toLong() }, rows(history, "transitions").map { (it["sequence"] as Number).toLong() })
        restart()
        assertEquals(history, history())
    }

    @Test
    fun simultaneousRetriesOfOneRequestApplyItOnce() {
        val arrival = arrival("EV-1", "PAC-1", "10:00")

        val replies = race(8) { send(arrival, "key-same") }

        assertEquals(1, replies.map { it.body }.toSet().size)
        assertEquals("accepted" to null, outcome(replies.first()))
        val history = history()
        assertEquals(1, rows(history, "transitions").size)
        assertEquals(1, history["revision"])
    }

    @Test
    fun simultaneousSendsOfOneEventUnderOtherKeysLeaveOneAcceptedAndTheRestDuplicates() {
        val arrival = arrival("EV-1", "PAC-1", "10:00")

        val replies = race(8) { index -> send(arrival, "key-$index") }

        assertEquals(1, replies.count { outcome(it) == "accepted" to null })
        assertEquals(7, replies.count { outcome(it) == "duplicate" to null })
        assertEquals(1, rows(history(), "transitions").size)
    }

    /** The rows the tests count. Each one is a whole statement with a single value to bind. */
    private enum class Tally(val statement: String) {
        STATE_OF_RUN("SELECT count(*) FROM run_state WHERE run_id = ?"),
        EVENTS_OF_RUN("SELECT count(*) FROM received_event WHERE run_id = ?"),
        ACTIONS_OF_SESSION("SELECT count(*) FROM session_action WHERE session_digest = ?"),
        REPLIES_OF_SESSION("SELECT count(*) FROM event_reply WHERE session_digest = ?"),
    }

    private fun count(rows: Tally, value: String): Long = JdbcClient.create(Database.dataSource())
        .sql(rows.statement).param(value).query(Long::class.javaObjectType).single()

    @Test
    fun anEventActionIsRecordedAmongTheActionsOfItsSession() {
        send(arrival("EV-1", "PAC-1", "10:00"), "key-1")

        assertEquals(1L, count(Tally.ACTIONS_OF_SESSION, session))
        assertEquals(1L, count(Tally.REPLIES_OF_SESSION, session))
    }

    @Test
    fun theEventsOfASessionLeaveWithItWhenTheExpiredSessionsAreDeleted() {
        val next = "$run-next"
        send(arrival("EV-1", "PAC-1", "10:00"))
        send(triage("EV-2", "PAC-1", "10:05"))
        startRun(session, next)
        send(arrival("EV-3", "PAC-2", "10:10"))
        assertEquals(listOf(1L, 1L), listOf(run, next).map { count(Tally.STATE_OF_RUN, it) })
        assertEquals(listOf(2L, 1L), listOf(run, next).map { count(Tally.EVENTS_OF_RUN, it) })
        assertEquals(3L, count(Tally.REPLIES_OF_SESSION, session))

        sessions().removeExpired(clock.now, clock.now, clock.now)

        assertEquals(listOf(0L, 0L), listOf(run, next).map { count(Tally.STATE_OF_RUN, it) })
        assertEquals(listOf(0L, 0L), listOf(run, next).map { count(Tally.EVENTS_OF_RUN, it) })
        assertEquals(0L, count(Tally.ACTIONS_OF_SESSION, session))
        assertEquals(0L, count(Tally.REPLIES_OF_SESSION, session))
    }

    @Test
    fun readingTheRunStoresNothingUntilTheFirstEventArrives() {
        val empty = history()
        processor.cut(run, at("12:00"))

        assertEquals(0, empty["revision"])
        assertEquals(0L, count(Tally.STATE_OF_RUN, run))
        assertEquals(0L, count(Tally.EVENTS_OF_RUN, run))
        assertEquals(0L, count(Tally.ACTIONS_OF_SESSION, session))
        send(arrival("EV-1", "PAC-1", "10:00"))
        assertEquals(1, history()["revision"])
        assertEquals(1L, count(Tally.STATE_OF_RUN, run))
    }

    @Test
    fun aFailureAfterTheEffectsOfARequestLeavesNoTraceAndItsRetryAppliesItOnce() {
        val real = store()
        val failing = object : EventStore by real {
            var failures = 1

            override fun record(session: String, key: String, run: RunRef, revision: Int, reply: StoredReply) {
                if (failures-- > 0) throw IllegalStateException("simulated failure")
                real.record(session, key, run, revision, reply)
            }
        }
        val broken = EventProcessor(failing, clock)
        val arrival = arrival("EV-1", "PAC-1", "10:00")

        assertThrows(IllegalStateException::class.java) { broken.record(session, "key-1", arrival) }

        assertEquals(0L, count(Tally.STATE_OF_RUN, run))
        assertEquals(0L, count(Tally.EVENTS_OF_RUN, run))
        assertEquals(0L, count(Tally.ACTIONS_OF_SESSION, session))
        assertEquals(0L, count(Tally.REPLIES_OF_SESSION, session))
        assertEquals("accepted" to null, outcome(broken.record(session, "key-1", arrival)))
        assertEquals("accepted" to null, outcome(broken.record(session, "key-1", arrival)))
        val history = history()
        assertEquals(1, history["revision"])
        assertEquals(1, rows(history, "transitions").size)
        assertEquals(1L, count(Tally.REPLIES_OF_SESSION, session))
    }

    private fun race(workers: Int, work: (Int) -> Reply): List<Reply> {
        val pool = Executors.newFixedThreadPool(workers)
        try {
            val ready = CountDownLatch(workers)
            val go = CountDownLatch(1)
            val results = (0 until workers).map { index ->
                pool.submit<Reply> {
                    ready.countDown()
                    go.await()
                    work(index)
                }
            }
            assertTrue(ready.await(30, TimeUnit.SECONDS))
            go.countDown()
            return results.map { it.get(60, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }
    }
}
