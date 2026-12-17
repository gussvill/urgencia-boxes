package dev.urgencia.app

import java.lang.reflect.Proxy
import java.sql.ResultSet
import java.time.Instant
import java.time.ZoneOffset
import java.util.Optional
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.dao.EmptyResultDataAccessException
import org.springframework.jdbc.core.RowMapper
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.support.TransactionOperations

/**
 * What the PostgreSQL store sends and how it reads the rows it gets back, over a stand-in for the JDBC client that
 * records each statement with its parameters and answers the rows a test gives it. It runs with `test`, so the
 * statements and the mapping are covered without a database. The behavior of the SQL itself (the locks, the unique
 * indexes, the cascade, the migrations) is what `postgresTest` shows against a real PostgreSQL.
 */
class JdbcEventStoreTest {
    private class Sent(val sql: String, val params: List<Any?>)

    /** The statements of one test and the rows that the stand-in answers to the queries whose text has a fragment. */
    private class Script {
        val sent = ArrayList<Sent>()
        private val answers = ArrayList<Pair<String, List<Map<Any, Any?>>>>()

        fun answer(fragment: String, vararg rows: Map<Any, Any?>) {
            answers.add(fragment to rows.toList())
        }

        fun rowsOf(sql: String): List<Map<Any, Any?>> = answers.firstOrNull { sql.contains(it.first) }?.second.orEmpty()
    }

    private inline fun <reified T> proxy(crossinline handler: (String, Array<Any?>) -> Any?): T =
        Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, args ->
            handler(method.name, args ?: emptyArray())
        } as T

    private fun resultSet(row: Map<Any, Any?>): ResultSet {
        var last: Any? = null
        return proxy { name, args ->
            when (name) {
                "wasNull" -> last == null
                else -> {
                    last = row[args[0]]
                    when (name) {
                        "getInt" -> (last as? Number)?.toInt() ?: 0
                        "getLong" -> (last as? Number)?.toLong() ?: 0L
                        "getBoolean" -> last as? Boolean ?: false
                        "getString", "getObject" -> last
                        else -> throw UnsupportedOperationException(name)
                    }
                }
            }
        }
    }

    private fun mapped(rows: List<Map<Any, Any?>>, how: Any?): JdbcClient.MappedQuerySpec<*> {
        val read = { row: Map<Any, Any?>, index: Int ->
            if (how is RowMapper<*>) how.mapRow(resultSet(row), index) else row[1]
        }
        return proxy { name, _ ->
            when (name) {
                "optional" -> Optional.ofNullable(rows.firstOrNull()?.let { read(it, 0) })
                "single" -> rows.firstOrNull()?.let { read(it, 0) } ?: throw EmptyResultDataAccessException(1)
                "list" -> rows.mapIndexed { index, row -> read(row, index) }
                else -> throw UnsupportedOperationException(name)
            }
        }
    }

    private fun client(script: Script): JdbcClient = proxy { _, args ->
        val sql = args[0] as String
        var params: List<Any?> = emptyList()
        lateinit var spec: JdbcClient.StatementSpec
        spec = proxy { name, arguments ->
            when (name) {
                "params" -> {
                    params = (arguments[0] as List<*>).toList()
                    spec
                }
                "update" -> {
                    script.sent.add(Sent(sql, params))
                    1
                }
                "query" -> {
                    script.sent.add(Sent(sql, params))
                    mapped(script.rowsOf(sql), arguments[0])
                }
                else -> throw UnsupportedOperationException(name)
            }
        }
        spec
    }

    private val now = Instant.parse("2026-12-17T12:00:00.123456Z")
    private val origin = RunClock.ORIGIN.atOffset(ZoneOffset.UTC)
    private val later = now.atOffset(ZoneOffset.UTC)

    private fun store(script: Script) = JdbcEventStore(client(script), TransactionOperations.withoutTransaction())

    private val stateRow: Map<Any, Any?> = mapOf(
        "run_id" to "run-1", "revision" to 4, "clock" to origin, "confirmed_at" to later, "receipts" to 5L, "sequence" to 3L,
    )

    private fun eventRow(vararg changes: Pair<String, Any?>): Map<Any, Any?> = mapOf<Any, Any?>(
        "receipt" to 7L, "event_id" to "EV-1", "original" to true, "patient_id" to "PAC-1", "kind" to "inicio_atencion",
        "occurred_at" to later, "category" to null, "box" to "BOX-1", "outcome" to "accepted", "reason" to null,
        "visit_id" to "V1", "sequence" to 6L, "from_state" to "waiting", "to_state" to "in_care", "holder" to true,
    ) + changes

    @Test
    fun theSessionIsLockedAndItsRunIsTheOneWithTheHighestOrdinal() {
        val script = Script()
        script.answer("FROM web_session", mapOf(1 to 1))
        script.answer("FROM run WHERE session_digest", mapOf(1 to "run-2", 2 to 2))
        val store = store(script)

        assertTrue(store.lockSession("session-1"))
        assertEquals(RunRef("run-2", 2), store.activeRun("session-1"))

        assertTrue(script.sent[0].sql.endsWith("FOR UPDATE"))
        assertTrue(script.sent[1].sql.contains("ORDER BY ordinal DESC LIMIT 1"))
        assertEquals(listOf(listOf<Any?>("session-1"), listOf<Any?>("session-1")), script.sent.map { it.params })
        assertEquals(42, store.transaction { 42 })
    }

    @Test
    fun aSessionOrARunThatIsNotThereAnswersNothing() {
        val store = store(Script())

        assertEquals(false, store.lockSession("gone"))
        assertNull(store.activeRun("gone"))
        assertNull(store.action("gone", "key-1"))
        assertNull(store.original("run-1", "EV-1"))
        assertNull(store.lastAccepted("run-1", "PAC-1"))
        assertNull(store.occupant("run-1", "BOX-1"))
        assertEquals(emptyList<StoredEvent>(), store.events("run-1", 9))
    }

    @Test
    fun aRunThatIsNotThereIsAnsweredAtItsOriginDatedWithTheCallAndSendsNoWrite() {
        val script = Script()
        val store = store(script)

        assertEquals(RunState("run-1", 0, RunClock.ORIGIN, now, 0, 0), store.run("run-1", now))

        assertEquals(1, script.sent.size)
        assertTrue(script.sent.single().sql.startsWith("SELECT"))
        assertEquals(false, script.sent.single().sql.contains("FOR UPDATE"))
    }

    @Test
    fun readingARunWithStateAnswersItsRevisionFromTheRun() {
        val script = Script()
        script.answer("FROM run r LEFT JOIN run_state s", stateRow)

        assertEquals(RunState("run-1", 4, RunClock.ORIGIN, now, 5, 3), store(script).run("run-1", now.plusSeconds(60)))
        assertTrue(script.sent.single().sql.contains("r.revision"))
    }

    @Test
    fun aRunWithoutStateIsAnsweredFromItsRowAtTheOriginConfirmedWhenItWasCreated() {
        val script = Script()
        val created = Instant.parse("2026-12-17T11:30:00.5Z")
        script.answer(
            "FROM run r LEFT JOIN run_state s",
            stateRow + mapOf("revision" to 0, "clock" to origin, "confirmed_at" to created.atOffset(ZoneOffset.UTC), "receipts" to 0L, "sequence" to 0L),
        )

        assertEquals(RunState("run-1", 0, RunClock.ORIGIN, created, 0, 0), store(script).run("run-1", now.plusSeconds(60)))

        val read = script.sent.single()
        assertTrue(read.sql.contains("COALESCE(s.confirmed_at, r.created_at)"))
        assertTrue(read.sql.contains("COALESCE(s.clock, CAST(? AS timestamptz))"))
        assertEquals(false, read.sql.contains("FOR UPDATE"))
        assertEquals(listOf<Any?>(origin, "run-1"), read.params)
    }

    @Test
    fun lockingARunCreatesItsStateAtTheOriginAndLocksOnlyThatState() {
        val script = Script()
        script.answer("FROM run_state s JOIN run r", stateRow)

        val locked = store(script).lock("run-1", now)

        assertEquals(RunState("run-1", 4, RunClock.ORIGIN, now, 5, 3), locked)
        val (insert, select) = script.sent
        assertTrue(insert.sql.startsWith("INSERT INTO run_state") && insert.sql.endsWith("ON CONFLICT DO NOTHING"))
        // The state is confirmed at the creation of the run, which the database holds, so no instant is sent for it.
        assertTrue(insert.sql.contains("created_at") && insert.sql.contains("FROM run WHERE run_id = ?"))
        assertEquals(listOf<Any?>(origin, "run-1"), insert.params)
        assertTrue(select.sql.endsWith("FOR UPDATE OF s"))
        assertEquals(listOf<Any?>("run-1"), select.params)
        assertThrows(EmptyResultDataAccessException::class.java) { store(Script()).lock("run-1", now) }
    }

    @Test
    fun savingMovesTheRevisionOfTheRunAndTheStateOfItsEvents() {
        val script = Script()

        store(script).save(RunState("run-1", 5, now, now, 6, 4))

        val (revision, state) = script.sent
        assertEquals("UPDATE run SET revision = ? WHERE run_id = ?", revision.sql)
        assertEquals(listOf<Any?>(5, "run-1"), revision.params)
        assertTrue(state.sql.startsWith("UPDATE run_state SET clock"))
        assertEquals(listOf<Any?>(later, later, 6L, 4L, "run-1"), state.params)
    }

    @Test
    fun aKeyIsReadAndRecordedAmongTheActionsOfTheSession() {
        val script = Script()
        script.answer("FROM session_action a LEFT JOIN event_reply r", mapOf(1 to "d".repeat(64), 2 to 200, 3 to """{"outcome":"accepted"}"""))
        val store = store(script)

        assertEquals(StoredReply("d".repeat(64), 200, """{"outcome":"accepted"}"""), store.action("session-1", "key-1"))
        store.record("session-1", "key-1", RunRef("run-2", 2), 5, StoredReply("d".repeat(64), 200, """{"outcome":"accepted"}"""))

        assertEquals(listOf<Any?>("session-1", "key-1"), script.sent[0].params)
        val (action, reply) = script.sent.drop(1)
        assertTrue(action.sql.startsWith("INSERT INTO session_action"))
        assertEquals(listOf<Any?>("session-1", "key-1", "d".repeat(64), 2, 5), action.params)
        assertTrue(reply.sql.startsWith("INSERT INTO event_reply"))
        assertEquals(listOf<Any?>("session-1", "key-1", 200, """{"outcome":"accepted"}"""), reply.params)
    }

    @Test
    fun anActionOfAnotherKindHasNoReplyAndMatchesNoRequest() {
        val script = Script()
        script.answer("FROM session_action a LEFT JOIN event_reply r", mapOf(1 to "e".repeat(64), 2 to null, 3 to null))

        assertEquals(StoredReply("e".repeat(64), 0, ""), store(script).action("session-1", "key-1"))
    }

    @Test
    fun anEventIsStoredWithItsFieldsAndReadBackAsItWas() {
        val script = Script()
        val row = eventRow()
        script.answer("FROM received_event WHERE run_id = ? AND event_id", row)
        script.answer("AND patient_id", row)
        script.answer("AND receipt <=", row, eventRow("receipt" to 8L, "kind" to "triage", "category" to 2, "box" to null, "outcome" to "rejected", "reason" to "invalid_transition", "visit_id" to null, "sequence" to null, "from_state" to null, "to_state" to null, "holder" to null, "original" to false))
        val store = store(script)

        val expected = StoredEvent(7, "EV-1", true, "PAC-1", EventKind.CARE_START, now, null, "BOX-1", Outcome.ACCEPTED, null, "V1", 6, "waiting", "in_care", true)
        assertEquals(expected, store.original("run-1", "EV-1"))
        assertEquals(expected, store.lastAccepted("run-1", "PAC-1"))
        val rejected = expected.copy(
            receipt = 8, original = false, kind = EventKind.TRIAGE, category = 2, box = null, outcome = Outcome.REJECTED,
            reason = "invalid_transition", visitId = null, sequence = null, fromState = null, toState = null, holder = null,
        )
        assertEquals(listOf(expected, rejected), store.events("run-1", 8))

        store.add("run-1", expected)
        val insert = script.sent.last()
        assertTrue(insert.sql.startsWith("INSERT INTO received_event"))
        assertEquals(
            listOf<Any?>("run-1", 7L, "EV-1", true, "PAC-1", "inicio_atencion", later, null, "BOX-1", "accepted", null, "V1", 6L, "waiting", "in_care", true),
            insert.params,
        )
    }

    @Test
    fun theBoxIsInUseByTheVisitThatHoldsItAndOnlyThatVisitIsReleased() {
        val script = Script()
        script.answer("SELECT visit_id FROM received_event", mapOf(1 to "V1"))
        val store = store(script)

        assertEquals("V1", store.occupant("run-1", "BOX-1"))
        store.release("run-1", "V1", 9)

        val (select, update) = script.sent
        assertTrue(select.sql.contains("released_by IS NULL"))
        assertEquals(listOf<Any?>("run-1", "BOX-1"), select.params)
        assertTrue(update.sql.startsWith("UPDATE received_event SET released_by"))
        assertEquals(listOf<Any?>(9L, "run-1", "V1"), update.params)
    }
}
