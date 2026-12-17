package dev.urgencia.app

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.transaction.support.TransactionTemplate

/**
 * The scenarios of [ReplayScenariosTest] over PostgreSQL (SCN-014, SCN-007): the import, its two stored cuts, the
 * restart that reads them back, the replay that refuses new writes and the rollback of a file that fails halfway.
 */
@Tag("postgres")
class PostgresReplayTest : ReplayScenariosTest() {
    private val tables = listOf(
        "run_state", "received_event", "event_action", "run_profile", "queue_alert", "queue_escalation", "queue_correction",
        "replay_snapshot",
    )
    private lateinit var jdbc: JdbcClient

    override fun stores(): Pair<EventStore, QueueStore> {
        PostgresEventProcessorTest.Database.migrate()
        val source = PostgresEventProcessorTest.Database.dataSource()
        jdbc = JdbcClient.create(source)
        return JdbcEventStore(jdbc, TransactionTemplate(DataSourceTransactionManager(source))) to JdbcQueueStore(jdbc)
    }

    override fun runRows(runId: String): Int = rowsOf("run_state", runId)

    private fun rowsOf(table: String, runId: String): Int =
        jdbc.sql("SELECT count(*) FROM $table WHERE run_id = ?").param(runId).query(Long::class.javaObjectType).single().toInt()

    @Test
    fun aFileThatFailsAfterSixteenRowsLeavesNoRowInAnyTable() {
        val late = """{"event_id":"visit-late","paciente_id":"PAC-LATE","tipo":"llegada","fecha_hora":"2026-12-17T14:00"}"""

        val reply = import(syntheticDay() + "$late\n".toByteArray())

        assertEquals(422, reply.status)
        assertEquals("""{"code":"clock_advance_exceeded"}""", reply.body)
        assertEquals(tables.map { it to 0 }, tables.map { it to rowsOf(it, run) })
    }

    @Test
    fun anImportedDayKeepsOneRowPerTableThatItNeeds() {
        assertEquals(202, import(syntheticDay()).status)

        assertEquals(1, rowsOf("run_state", run))
        assertEquals(1, rowsOf("run_profile", run))
        assertEquals(16, rowsOf("received_event", run))
        assertEquals(2, rowsOf("replay_snapshot", run))
    }
}
