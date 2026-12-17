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
    private val tablesOfARun = listOf(
        "run_state", "received_event", "run_profile", "queue_alert", "queue_escalation", "queue_correction", "replay_snapshot",
    )
    private lateinit var jdbc: JdbcClient

    override fun storage(): QueueScenariosTest.Storage {
        val storage = PostgresQueueTest.PostgresStorage(clock)
        jdbc = JdbcClient.create(PostgresEventProcessorTest.Database.dataSource())
        return storage
    }

    /** The rows a table keeps for the runs of the session other than the one it started with. */
    private fun rowsOfTheImports(table: String): Int = jdbc.sql(
        "SELECT count(*) FROM $table t JOIN run r ON r.run_id = t.run_id WHERE r.session_digest = ? AND r.run_id <> ?",
    ).param(session).param(run).query(Long::class.javaObjectType).single().toInt()

    private fun rowsOfTheSession(table: String): Int =
        jdbc.sql("SELECT count(*) FROM $table WHERE session_digest = ?").param(session).query(Long::class.javaObjectType).single().toInt()

    @Test
    fun aFileThatFailsAfterSixteenRowsLeavesNoRowInAnyTable() {
        val late = """{"event_id":"visit-late","paciente_id":"PAC-LATE","tipo":"llegada","fecha_hora":"2026-12-17T14:00"}"""

        val reply = import(syntheticDay() + "$late\n".toByteArray())

        assertEquals(422, reply.status)
        assertEquals("""{"code":"clock_advance_exceeded"}""", reply.body)
        assertEquals(tablesOfARun.map { it to 0 }, tablesOfARun.map { it to rowsOfTheImports(it) })
        assertEquals(1, rowsOfTheSession("run"))
        assertEquals(0, rowsOfTheSession("session_action"))
    }

    @Test
    fun anImportedDayKeepsOneRowPerTableThatItNeeds() {
        assertEquals(202, import(syntheticDay()).status)

        assertEquals(2, rowsOfTheSession("run"))
        assertEquals(1, rowsOfTheSession("session_action"))
        assertEquals(1, rowsOfTheImports("run_state"))
        assertEquals(1, rowsOfTheImports("run_profile"))
        assertEquals(16, rowsOfTheImports("received_event"))
        assertEquals(2, rowsOfTheImports("replay_snapshot"))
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
