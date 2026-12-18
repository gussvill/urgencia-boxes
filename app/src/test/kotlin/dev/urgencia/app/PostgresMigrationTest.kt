package dev.urgencia.app

import java.time.Instant
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import org.springframework.util.unit.DataSize
import tools.jackson.databind.json.JsonMapper

/**
 * The migration of the queue over a database that already holds a session with its run and its events: version 4
 * adds its tables to a schema at version 3 and keeps every row, and the tables it adds hang from the run so that
 * ending the session removes them too. The versions apply in order, each one over the previous one.
 */
@Tag("postgres")
class PostgresMigrationTest {
    private val database = PostgresEventProcessorTest.Database
    private val clock = EventScenariosTest.Ticking(Instant.parse("2026-12-17T12:00:00Z"))
    private val session = "d".repeat(64)
    private val firstRun = "run-first"
    private val json = JsonMapper()

    /** What a table of a run may still hold of the two runs once their session is gone. Whole statements, two values each. */
    private companion object {
        val LEFT_OF_THE_RUNS = listOf(
            "SELECT count(*) FROM run_state WHERE run_id = ? OR run_id = ?",
            "SELECT count(*) FROM received_event WHERE run_id = ? OR run_id = ?",
            "SELECT count(*) FROM run_profile WHERE run_id = ? OR run_id = ?",
            "SELECT count(*) FROM queue_alert WHERE run_id = ? OR run_id = ?",
            "SELECT count(*) FROM queue_escalation WHERE run_id = ? OR run_id = ?",
            "SELECT count(*) FROM queue_correction WHERE run_id = ? OR run_id = ?",
            "SELECT count(*) FROM replay_snapshot WHERE run_id = ? OR run_id = ?",
        )
    }

    private fun migrate(target: String?): Int = Flyway.configure().dataSource(database.url, PostgresEventProcessorTest.Database.USER, database.appPassword)
        .schemas("urgency").defaultSchema("urgency").createSchemas(false).locations("classpath:db/migration")
        .also { if (target != null) it.target(target) }.load().migrate().migrationsExecuted

    private fun jdbc(): JdbcClient = JdbcClient.create(database.dataSource())

    private fun count(sql: String, vararg params: Any): Int =
        jdbc().sql(sql).params(*params).query(Long::class.javaObjectType).single().toInt()

    @Test
    fun theQueueTablesAreAddedOverTheEventsVersionWithoutLosingARowAndHangFromTheRun() {
        database.reset()
        assertEquals(3, migrate("3"))
        val source = database.dataSource()
        val transactions = TransactionTemplate(DataSourceTransactionManager(source))
        val sessions = JdbcSessionStore(JdbcClient.create(source), transactions)
        sessions.transaction {
            sessions.addSession(StoredSession(session, clock.now, clock.now, Budget(clock.now, 0)))
            sessions.addRun(session, Run(firstRun, 1, 0))
        }
        val arrival = IncomingEvent("EV-1", "PAC-1", EventKind.ARRIVAL, Instant.parse("2026-12-16T13:00:00Z"), null, null)
        val before = EventProcessor(JdbcEventStore(JdbcClient.create(source), transactions), clock).let {
            assertEquals(200, it.record(session, "key-1", arrival).status)
            json.writeValueAsString(it.history(session))
        }
        assertEquals(0, count("SELECT count(*) FROM information_schema.tables WHERE table_schema = 'urgency' AND table_name = 'run_profile'"))

        // Version 4 is the target: whatever a later task adds is not part of what this test reads.
        assertEquals(1, migrate("4"))

        assertEquals(
            listOf("1:protect urgency schema", "2:sessions and runs", "3:process events", "4:queue and alerts"),
            jdbc().sql("SELECT version || ':' || description FROM flyway_schema_history WHERE success ORDER BY installed_rank")
                .query(String::class.java).list(),
        )
        val client = JdbcClient.create(source)
        val events = JdbcEventStore(client, transactions)
        val recorder = QueueRecorder(JdbcQueueStore(client))
        val processor = EventProcessor(events, clock, recorder)
        assertEquals(before, json.writeValueAsString(processor.history(session)))
        assertEquals(1, count("SELECT count(*) FROM received_event WHERE run_id = ?", firstRun))
        assertEquals(
            setOf("received_event", "queue_alert", "queue_correction", "queue_escalation", "replay_snapshot", "run_profile"),
            jdbc().sql("SELECT DISTINCT conrelid::regclass::text FROM pg_constraint WHERE confrelid = 'run_state'::regclass AND contype = 'f'")
                .query(String::class.java).list().toSet(),
        )

        // The queue works over the migrated schema, and the run that an import opens is removed with its session.
        val limits = SessionLimits(60, 60, 20, DataSize.ofKilobytes(16), DataSize.ofMegabytes(2))
        val replay = ReplayService(processor, events, recorder, clock, SessionRunOpening(Sessions(sessions, clock, limits)))
        val imported = replay.import(session, "import-key", ReplayScenariosTest.syntheticDay())
        assertEquals(202, imported.status)
        val replayRun = json.readValue(imported.body, Map::class.java)["runId"] as String
        assertEquals(1, count("SELECT count(*) FROM run_profile WHERE run_id = ?", replayRun))
        assertEquals(2, count("SELECT count(*) FROM replay_snapshot WHERE run_id = ?", replayRun))

        jdbc().sql("DELETE FROM web_session WHERE digest = ?").param(session).update()

        assertEquals(0, count("SELECT count(*) FROM run WHERE session_digest = ?", session))
        for (statement in LEFT_OF_THE_RUNS) assertEquals(0, count(statement, firstRun, replayRun), statement)
        assertEquals(0, count("SELECT count(*) FROM session_action WHERE session_digest = ?", session))
    }
}
