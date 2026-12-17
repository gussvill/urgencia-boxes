package dev.urgencia.app

import java.sql.ResultSet
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import kotlin.jvm.optionals.getOrNull
import org.springframework.context.annotation.Lazy
import org.springframework.jdbc.core.RowMapper
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionOperations

/** PostgreSQL storage. The dependencies are lazy so that the health routes can start without a database. */
@Component
class JdbcEventStore(
    @Lazy private val jdbc: JdbcClient,
    @Lazy private val transactions: TransactionOperations,
) : EventStore {
    private val runRow = RowMapper { row, _ ->
        RunState(
            row.getString("run_id"), row.getInt("revision"), row.instant("clock"), row.instant("confirmed_at"),
            row.getLong("receipts"), row.getLong("sequence"),
        )
    }
    private val eventRow = RowMapper { row, _ ->
        StoredEvent(
            row.getLong("receipt"), row.getString("event_id"), row.getBoolean("original"), row.getString("patient_id"),
            requireNotNull(EventKind.of(row.getString("kind"))), row.instant("occurred_at"),
            row.optional { getInt("category") }, row.getString("box"),
            Outcome.entries.first { it.wire == row.getString("outcome") }, row.getString("reason"),
            row.getString("visit_id"), row.optional { getLong("sequence") }, row.getString("from_state"),
            row.getString("to_state"), row.optional { getBoolean("holder") },
        )
    }

    override fun <T> transaction(work: () -> T): T = transactions.execute { work() }

    override fun lockSession(session: String): Boolean =
        sql("SELECT 1 FROM web_session WHERE digest = ? FOR UPDATE", session).query(Int::class.javaObjectType).optional().isPresent

    override fun activeRun(session: String): RunRef? =
        sql("SELECT run_id, ordinal FROM run WHERE session_digest = ? ORDER BY ordinal DESC LIMIT 1", session)
            .query(RowMapper { row, _ -> RunRef(row.getString(1), row.getInt(2)) }).optional().getOrNull()

    // A read never writes: a run without state is answered at its origin, confirmed when the run was created, and its
    // state is stored when a request first locks it. Only a run that does not exist is dated with the call.
    override fun run(runId: String, now: Instant): RunState =
        sql(
            """SELECT r.run_id, r.revision, COALESCE(s.clock, CAST(? AS timestamptz)) AS clock,
                      COALESCE(s.confirmed_at, r.created_at) AS confirmed_at,
                      COALESCE(s.receipts, 0) AS receipts, COALESCE(s.sequence, 0) AS sequence
               FROM run r LEFT JOIN run_state s ON s.run_id = r.run_id WHERE r.run_id = ?""",
            RunClock.ORIGIN, runId,
        ).query(runRow).optional().getOrNull() ?: RunState(runId, 0, RunClock.ORIGIN, now, 0, 0)

    // The state is born confirmed when its run was created, so that a request that changes nothing leaves no new time.
    override fun lock(runId: String, now: Instant): RunState {
        change(
            "INSERT INTO run_state (run_id, clock, confirmed_at, receipts, sequence) " +
                "SELECT run_id, CAST(? AS timestamptz), created_at, 0, 0 FROM run WHERE run_id = ? ON CONFLICT DO NOTHING",
            RunClock.ORIGIN, runId,
        )
        return select(runId, " FOR UPDATE OF s").single()
    }

    // The revision is the one of the run, which the session layer reports too. Only the state of the run is locked.
    private fun select(runId: String, lock: String) = sql(
        """SELECT s.run_id, r.revision, s.clock, s.confirmed_at, s.receipts, s.sequence
           FROM run_state s JOIN run r ON r.run_id = s.run_id WHERE s.run_id = ?$lock""",
        runId,
    ).query(runRow)

    override fun save(state: RunState) {
        change("UPDATE run SET revision = ? WHERE run_id = ?", state.revision, state.runId)
        change(
            "UPDATE run_state SET clock = ?, confirmed_at = ?, receipts = ?, sequence = ? WHERE run_id = ?",
            state.clock, state.confirmedAt, state.receipts, state.sequence, state.runId,
        )
    }

    // The reply is a join away because other actions of the session, which have none, share the key.
    override fun action(session: String, key: String): StoredReply? =
        sql(
            """SELECT a.request_digest, r.status, r.body
               FROM session_action a LEFT JOIN event_reply r
                 ON r.session_digest = a.session_digest AND r.action_key = a.action_key
               WHERE a.session_digest = ? AND a.action_key = ?""",
            session, key,
        ).query(RowMapper { row, _ -> StoredReply(row.getString(1), row.getInt(2), row.getString(3).orEmpty()) })
            .optional().getOrNull()

    override fun record(session: String, key: String, run: RunRef, revision: Int, reply: StoredReply) {
        change(
            "INSERT INTO session_action (session_digest, action_key, request_digest, run_ordinal, revision) VALUES (?, ?, ?, ?, ?)",
            session, key, reply.digest, run.ordinal, revision,
        )
        change("INSERT INTO event_reply (session_digest, action_key, status, body) VALUES (?, ?, ?, ?)", session, key, reply.status, reply.body)
    }

    override fun original(runId: String, eventId: String): StoredEvent? =
        sql("SELECT * FROM received_event WHERE run_id = ? AND event_id = ? AND original", runId, eventId)
            .query(eventRow).optional().getOrNull()

    override fun lastAccepted(runId: String, patientId: String): StoredEvent? =
        sql(
            "SELECT * FROM received_event WHERE run_id = ? AND patient_id = ? AND outcome = 'accepted' " +
                "ORDER BY receipt DESC LIMIT 1",
            runId, patientId,
        ).query(eventRow).optional().getOrNull()

    override fun occupant(runId: String, box: String): String? =
        sql(
            "SELECT visit_id FROM received_event WHERE run_id = ? AND box = ? AND holder IS NOT NULL AND released_by IS NULL " +
                "ORDER BY receipt LIMIT 1",
            runId, box,
        ).query(String::class.java).optional().getOrNull()

    override fun add(runId: String, event: StoredEvent) = change(
        """INSERT INTO received_event (run_id, receipt, event_id, original, patient_id, kind, occurred_at, category, box,
               outcome, reason, visit_id, sequence, from_state, to_state, holder)
           VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
        runId, event.receipt, event.eventId, event.original, event.patientId, event.kind.wire, event.at, event.category,
        event.box, event.outcome.wire, event.reason, event.visitId, event.sequence, event.fromState, event.toState,
        event.holder,
    )

    override fun release(runId: String, visitId: String, receipt: Long) = change(
        "UPDATE received_event SET released_by = ? WHERE run_id = ? AND visit_id = ? AND holder IS NOT NULL AND released_by IS NULL",
        receipt, runId, visitId,
    )

    override fun events(runId: String, upTo: Long): List<StoredEvent> =
        sql("SELECT * FROM received_event WHERE run_id = ? AND receipt <= ? ORDER BY receipt", runId, upTo)
            .query(eventRow).list()

    private fun change(statement: String, vararg values: Any?) {
        sql(statement, *values).update()
    }

    private fun sql(statement: String, vararg values: Any?): JdbcClient.StatementSpec =
        jdbc.sql(statement).params(values.map { if (it is Instant) it.atOffset(ZoneOffset.UTC) else it })

    private fun ResultSet.instant(column: String): Instant = getObject(column, OffsetDateTime::class.java).toInstant()

    private fun <T> ResultSet.optional(read: ResultSet.() -> T): T? = read().takeUnless { wasNull() }
}
