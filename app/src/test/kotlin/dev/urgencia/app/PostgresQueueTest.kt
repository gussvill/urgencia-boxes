package dev.urgencia.app

import java.time.Instant
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.dao.DataAccessResourceFailureException
import org.springframework.dao.DuplicateKeyException
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import org.springframework.util.unit.DataSize

/**
 * The scenarios of [QueueScenariosTest] over PostgreSQL (SCN-001, SCN-002, SCN-007, SCN-016 to SCN-019, SCN-034),
 * and what only the database can show: its own refusal of a second alert for a visit or a second rise. A restart
 * replaces the services, the stores and the connections by new ones over the stored rows.
 */
@Tag("postgres")
class PostgresQueueTest : QueueScenariosTest() {
    /** The stores and the session layer over fresh connections to the migrated database, as the application builds them. */
    class PostgresStorage(private val clock: EventScenariosTest.Ticking) : Storage {
        private val source = PostgresEventProcessorTest.Database.also { it.migrate() }.dataSource()
        private val jdbc = JdbcClient.create(source)
        private val transactions = TransactionTemplate(DataSourceTransactionManager(source))
        private val sessions = JdbcSessionStore(jdbc, transactions)

        override val events: EventStore = JdbcEventStore(jdbc, transactions)
        override val records: QueueStore = JdbcQueueStore(jdbc)
        override val opening: RunOpening = SessionRunOpening(sessionLayer(ScenarioLoader.NONE))

        /** The session layer over these stores, which starts a scenario of [scenarios] as the application does. */
        fun sessionLayer(scenarios: ScenarioLoader): Sessions =
            Sessions(sessions, clock, SessionLimits(60, 60, 20, DataSize.ofKilobytes(16), DataSize.ofMegabytes(2)), scenarios)

        /** The rows a test counts. Each one is a whole statement with a single value to bind. */
        enum class Rows(val statement: String) {
            RUN("SELECT count(*) FROM run WHERE run_id = ?"),
            EVENTS_OF_RUN("SELECT count(*) FROM received_event WHERE run_id = ?"),
            ACTIONS_OF_KEY("SELECT count(*) FROM session_action WHERE action_key = ?"),
        }

        fun count(rows: Rows, value: String): Long =
            jdbc.sql(rows.statement).param(value).query(Long::class.javaObjectType).single()

        override fun enroll(session: String, runId: String) = sessions.transaction {
            sessions.addSession(StoredSession(session, clock.now, clock.now, Budget(clock.now, 0)))
            sessions.addRun(session, Run(runId, 1, 0))
        }

        override fun runsOf(session: String): List<String> =
            jdbc.sql("SELECT run_id FROM run WHERE session_digest = ? ORDER BY ordinal").param(session).query(String::class.java).list().filterNotNull()
    }

    override fun storage(): Storage = PostgresStorage(clock)

    @Test
    fun theDatabaseKeepsEachRecordWithTheInstantAndThePlaceItWasMadeAt() {
        isolatedCase()
        advanceTo("11:05")
        val stored = storage().records.records(run)

        assertEquals(
            listOf("PAC-104" to at("09:00:01"), "PAC-103" to at("10:30:01"), "PAC-101" to at("11:00:01")),
            stored.alerts.map { it.patientId to it.at },
        )
        assertEquals(listOf(9L), stored.escalations.map { it.sequence })
        assertEquals(listOf(14_401L), stored.escalations.map { it.waitSeconds })
        assertEquals(listOf(4 to 3), stored.escalations.map { it.from to it.to })
    }

    @Test
    fun theDatabaseRefusesASecondOverdueAlertAndASecondRiseAndASecondCorrectionOfAVisit() {
        sessionOf(run)
        val (events, records) = storage().let { it.events to it.records }
        events.lock(run, Instant.now())
        val place = Place(1, Place.BEFORE)
        records.add(run, AlertRecord(AlertKind.OVERDUE, at("09:00:01"), "visit-X", "PAC-X", place))
        records.add(run, EscalationRecord("visit-X", "PAC-X", 4, 3, at("11:00:01"), 14_401, 9, place))
        records.add(run, CorrectionRecord("visit-X", "PAC-X", "start-X", at("11:10"), place))

        assertThrows<DuplicateKeyException> {
            records.add(run, AlertRecord(AlertKind.OVERDUE, at("09:00:02"), "visit-X", "PAC-X", place))
        }
        assertThrows<DuplicateKeyException> {
            records.add(run, EscalationRecord("visit-X", "PAC-X", 4, 3, at("11:00:02"), 14_402, 10, place))
        }
        assertThrows<DuplicateKeyException> {
            records.add(run, CorrectionRecord("visit-X", "PAC-X", "start-Y", at("11:11"), place))
        }
        records.add(run, AlertRecord(AlertKind.SATURATION, at("10:55"), null, null, place))
        records.add(run, AlertRecord(AlertKind.SATURATION, at("11:55"), null, null, place))
        assertEquals(3, records.records(run).alerts.size)
    }

    @Test
    fun aScenarioThatFailsHalfWayThroughItsLoadLeavesNoRunNoKeyAndNoEventAndSpendsNoQuota() {
        val session = sessionOf(run)
        val database = PostgresStorage(clock)
        val seeding = EventProcessor(database.events, clock, QueueRecorder(database.records))
        var failed: String? = null
        val halfway = object : ScenarioLoader {
            override fun offers(scenario: String) = scenario == "queue"

            override fun load(runId: String, scenario: String) {
                failed = runId
                // The first person is in the run when the storage fails.
                seeding.seed(
                    runId,
                    listOf(
                        IncomingEvent("visit-1", "PAC-1", EventKind.ARRIVAL, at("10:00"), null, null),
                        IncomingEvent("triage-1", "PAC-1", EventKind.TRIAGE, at("10:05"), 3, null),
                    ),
                    at("10:05"),
                )
                throw DataAccessResourceFailureException("the connection was lost after the first person")
            }
        }
        val stored = StoredSession(session, clock.now, clock.now, Budget(clock.now, 0))

        assertThrows<DataAccessResourceFailureException> {
            database.sessionLayer(halfway).startScenario(stored, "key-halfway", "queue")
        }

        val abandoned = requireNotNull(failed) { "the load never started" }
        assertEquals(listOf(run), database.runsOf(session))
        assertEquals(1, database.events.activeRun(session)?.ordinal)
        assertEquals(0L, database.count(PostgresStorage.Rows.RUN, abandoned))
        assertEquals(0L, database.count(PostgresStorage.Rows.EVENTS_OF_RUN, abandoned))
        assertEquals(0L, database.count(PostgresStorage.Rows.ACTIONS_OF_KEY, "key-halfway"))
        // The key is free and the quota was not spent: the same request, now loaded, opens the second run.
        val started = database.sessionLayer(QueueScenarios(seeding)).startScenario(stored, "key-halfway", "queue")
        assertEquals(2, started.ordinal)
        assertEquals(9, started.revision)
        assertEquals(listOf(run, started.runId), database.runsOf(session))
        assertEquals(8L, database.count(PostgresStorage.Rows.EVENTS_OF_RUN, started.runId))
    }
}
