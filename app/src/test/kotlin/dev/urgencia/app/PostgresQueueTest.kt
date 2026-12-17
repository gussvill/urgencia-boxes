package dev.urgencia.app

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.transaction.support.TransactionTemplate

/**
 * The scenarios of [QueueScenariosTest] over PostgreSQL (SCN-001, SCN-002, SCN-007, SCN-016 to SCN-019, SCN-034),
 * and what only the database can show: its own refusal of a second alert for a visit or a second rise. A restart
 * replaces the services, the stores and the connections by new ones over the stored rows.
 */
@Tag("postgres")
class PostgresQueueTest : QueueScenariosTest() {
    override fun stores(): Pair<EventStore, QueueStore> {
        PostgresEventProcessorTest.Database.migrate()
        val source = PostgresEventProcessorTest.Database.dataSource()
        val jdbc = JdbcClient.create(source)
        return JdbcEventStore(jdbc, TransactionTemplate(DataSourceTransactionManager(source))) to JdbcQueueStore(jdbc)
    }

    @Test
    fun theDatabaseKeepsEachRecordWithTheInstantAndThePlaceItWasMadeAt() {
        isolatedCase()
        advanceTo("11:05")
        val (_, records) = stores()

        val stored = records.records(run)

        assertEquals(
            listOf("PAC-104" to at("09:00:01"), "PAC-103" to at("10:30:01"), "PAC-101" to at("11:00:01")),
            stored.alerts.map { it.patientId to it.at },
        )
        assertEquals(listOf(9L), stored.escalations.map { it.sequence })
        assertEquals(listOf(14_401L), stored.escalations.map { it.waitSeconds })
        assertEquals(listOf(4 to 3), stored.escalations.map { it.from to it.to })
    }
}
