package dev.urgencia.app

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.jdbc.core.simple.JdbcClient
import tools.jackson.databind.json.JsonMapper

/**
 * The scenarios of [ReplayScenariosTest] over PostgreSQL (SCN-014, SCN-007): the import, its two stored cuts, the
 * restart that reads them back, the replay that refuses new writes and the rollback of a file that fails halfway.
 */
@Tag("postgres")
class PostgresReplayTest : ReplayScenariosTest() {
    private lateinit var jdbc: JdbcClient

    /** The rows each table of a run keeps for the runs of the session other than the first. Whole statements, two values each. */
    private enum class OfTheImports(val statement: String) {
        STATE("SELECT count(*) FROM run_state t JOIN run r ON r.run_id = t.run_id WHERE r.session_digest = ? AND r.run_id <> ?"),
        EVENTS("SELECT count(*) FROM received_event t JOIN run r ON r.run_id = t.run_id WHERE r.session_digest = ? AND r.run_id <> ?"),
        PROFILE("SELECT count(*) FROM run_profile t JOIN run r ON r.run_id = t.run_id WHERE r.session_digest = ? AND r.run_id <> ?"),
        ALERTS("SELECT count(*) FROM queue_alert t JOIN run r ON r.run_id = t.run_id WHERE r.session_digest = ? AND r.run_id <> ?"),
        ESCALATIONS("SELECT count(*) FROM queue_escalation t JOIN run r ON r.run_id = t.run_id WHERE r.session_digest = ? AND r.run_id <> ?"),
        CORRECTIONS("SELECT count(*) FROM queue_correction t JOIN run r ON r.run_id = t.run_id WHERE r.session_digest = ? AND r.run_id <> ?"),
        SNAPSHOTS("SELECT count(*) FROM replay_snapshot t JOIN run r ON r.run_id = t.run_id WHERE r.session_digest = ? AND r.run_id <> ?"),
    }

    /** The rows of the session itself. Whole statements, one value each. */
    private enum class OfTheSession(val statement: String) {
        RUNS("SELECT count(*) FROM run WHERE session_digest = ?"),
        ACTIONS("SELECT count(*) FROM session_action WHERE session_digest = ?"),
    }

    override fun storage(): QueueScenariosTest.Storage {
        val storage = PostgresQueueTest.PostgresStorage(clock)
        jdbc = JdbcClient.create(PostgresEventProcessorTest.Database.dataSource())
        return storage
    }

    private fun rowsOfTheImports(rows: OfTheImports): Int =
        jdbc.sql(rows.statement).param(session).param(run).query(Long::class.javaObjectType).single().toInt()

    private fun rowsOfTheSession(rows: OfTheSession): Int =
        jdbc.sql(rows.statement).param(session).query(Long::class.javaObjectType).single().toInt()

    @Test
    fun aFileThatFailsAfterSixteenRowsLeavesNoRowInAnyTable() {
        val late = """{"event_id":"visit-late","paciente_id":"PAC-LATE","tipo":"llegada","fecha_hora":"2026-12-17T14:00"}"""

        val reply = import(syntheticDay() + "$late\n".toByteArray())

        assertEquals(422, reply.status)
        assertEquals("""{"code":"clock_advance_exceeded"}""", reply.body)
        assertEquals(OfTheImports.entries.map { it to 0 }, OfTheImports.entries.map { it to rowsOfTheImports(it) })
        assertEquals(1, rowsOfTheSession(OfTheSession.RUNS))
        assertEquals(0, rowsOfTheSession(OfTheSession.ACTIONS))
    }

    @Test
    fun anImportedDayKeepsOneRowPerTableThatItNeeds() {
        assertEquals(202, import(syntheticDay()).status)

        assertEquals(2, rowsOfTheSession(OfTheSession.RUNS))
        assertEquals(1, rowsOfTheSession(OfTheSession.ACTIONS))
        assertEquals(1, rowsOfTheImports(OfTheImports.STATE))
        assertEquals(1, rowsOfTheImports(OfTheImports.PROFILE))
        assertEquals(16, rowsOfTheImports(OfTheImports.EVENTS))
        assertEquals(2, rowsOfTheImports(OfTheImports.SNAPSHOTS))
    }

    @Test
    fun theRecordOfTheImportKeepsTheDigestOfTheRequestAndTheRunItOpened() {
        val bytes = syntheticDay()
        val imported = (JsonMapper().readValue(import(bytes, "import-key").body, Map::class.java))["runId"] as String

        val stored = jdbc.sql(
            "SELECT length(a.request_digest), a.run_ordinal, a.revision = r.revision, r.run_id FROM session_action a JOIN run r ON r.session_digest = a.session_digest AND r.ordinal = a.run_ordinal WHERE a.session_digest = ? AND a.action_key = ?",
        ).param(session).param("import-key").query { rows, _ ->
            listOf(rows.getInt(1), rows.getInt(2), rows.getBoolean(3), rows.getString(4))
        }.single()

        assertEquals(listOf(64, 2, true, imported), stored)
    }
}
