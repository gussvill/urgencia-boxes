package dev.urgencia.assignments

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
class JdbcAssignmentStore(
    @Lazy private val jdbc: JdbcClient,
    @Lazy private val transactions: TransactionOperations,
) : AssignmentStore {
    private val circuitRow = RowMapper { row, _ ->
        Circuit(
            row.getString("run_id"), Mode.entries.first { it.wire == row.getString("mode") }, row.getBoolean("is_open"),
            row.getInt("revision"), row.getInt("streak"), row.instant("open_until"), row.getString("probe"),
            row.instant("probe_until"),
        )
    }
    private val operationRow = RowMapper { row, _ ->
        Operation(
            Identity(row.getString("run_id"), row.getString("operation_id"), row.getString("visit_id"), row.getString("patient_id")),
            requireNotNull(row.instant("next_at")),
            Status.entries.first { it.wire == row.getString("status") },
            Resolution.entries.first { it.wire == row.getString("resolution") },
            row.getInt("attempts"), row.getString("box"), row.getString("error_code"),
            Hold.entries.firstOrNull { it.wire == row.getString("hold") }, row.getInt("version"), row.getBoolean("in_flight"),
            row.getBoolean("doubt"), row.getBoolean("verify"), row.getInt("waits"), row.getLong("epoch"),
            row.instant("lease_until"), row.instant("released_at"), row.getInt("failed_reads"),
        )
    }

    override fun <T> transaction(work: () -> T): T = transactions.execute { work() }

    override fun lock(runId: String): Circuit {
        change(
            "INSERT INTO bed_circuit (run_id, mode, is_open, revision, streak) VALUES (?, 'normal', false, 0, 0) ON CONFLICT DO NOTHING",
            runId,
        )
        return sql("SELECT * FROM bed_circuit WHERE run_id = ? FOR UPDATE", runId).query(circuitRow).single()
    }

    override fun save(circuit: Circuit) = change(
        "UPDATE bed_circuit SET mode = ?, is_open = ?, revision = ?, streak = ?, open_until = ?, probe = ?, probe_until = ? WHERE run_id = ?",
        circuit.mode.wire, circuit.open, circuit.revision, circuit.streak, circuit.openUntil, circuit.probe, circuit.probeUntil,
        circuit.runId,
    )

    override fun find(key: Key): Operation? =
        sql("SELECT * FROM bed_operation WHERE run_id = ? AND operation_id = ?", key.runId, key.operationId)
            .query(operationRow).optional().getOrNull()

    override fun operations(runId: String): List<Operation> =
        sql("SELECT * FROM bed_operation WHERE run_id = ? ORDER BY operation_id", runId).query(operationRow).list()

    override fun add(operation: Operation) = change(
        """INSERT INTO bed_operation (status, resolution, attempts, box, error_code, hold, version, in_flight, doubt,
               verify, waits, next_at, epoch, lease_until, released_at, failed_reads, run_id, operation_id, visit_id, patient_id)
           VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
        *values(operation), operation.identity.visitId, operation.identity.patientId,
    )

    override fun save(operation: Operation) = change(
        """UPDATE bed_operation SET status = ?, resolution = ?, attempts = ?, box = ?, error_code = ?, hold = ?,
               version = ?, in_flight = ?, doubt = ?, verify = ?, waits = ?, next_at = ?, epoch = ?, lease_until = ?, released_at = ?, failed_reads = ?
           WHERE run_id = ? AND operation_id = ?""",
        *values(operation),
    )

    private fun values(operation: Operation): Array<Any?> = arrayOf(
        operation.status.wire, operation.resolution.wire, operation.attempts, operation.box, operation.errorCode,
        operation.hold?.wire, operation.version, operation.inFlight, operation.doubt, operation.verify,
        operation.waits, operation.nextAt, operation.epoch, operation.leaseUntil, operation.releasedAt, operation.failedReads,
        operation.identity.runId, operation.identity.operationId,
    )

    override fun consume(key: Key, ordinal: Int, at: Instant) = change(
        "INSERT INTO bed_attempt (run_id, operation_id, ordinal, consumed_at) VALUES (?, ?, ?, ?)",
        key.runId, key.operationId, ordinal, at,
    )

    override fun end(key: Key, ordinal: Int, ending: Ending, at: Instant) = change(
        "UPDATE bed_attempt SET ending = ?, ended_at = ? WHERE run_id = ? AND operation_id = ? AND ordinal = ?",
        ending.wire, at, key.runId, key.operationId, ordinal,
    )

    override fun attempts(key: Key): List<Ending?> =
        sql("SELECT ending FROM bed_attempt WHERE run_id = ? AND operation_id = ? ORDER BY ordinal", key.runId, key.operationId)
            .query(RowMapper { row, _ -> Ending.entries.firstOrNull { it.wire == row.getString("ending") } }).list()

    override fun add(notice: Notice) = change(
        "INSERT INTO bed_notice (run_id, operation_id, version, body) VALUES (?, ?, ?, ?)",
        notice.key.runId, notice.key.operationId, notice.version, notice.body,
    )

    override fun nextNotice(key: Key): Notice? =
        sql(
            "SELECT version, body FROM bed_notice WHERE run_id = ? AND operation_id = ? AND delivered_at IS NULL ORDER BY version LIMIT 1",
            key.runId, key.operationId,
        ).query(RowMapper { row, _ -> Notice(key, row.getInt("version"), row.getString("body")) }).optional().getOrNull()

    override fun delivered(key: Key, version: Int, at: Instant) = change(
        "UPDATE bed_notice SET delivered_at = ? WHERE run_id = ? AND operation_id = ? AND version = ? AND delivered_at IS NULL",
        at, key.runId, key.operationId, version,
    )

    override fun due(now: Instant, limit: Int): List<Key> =
        sql(
            """SELECT run_id, operation_id FROM bed_operation o
               WHERE next_at <= ? AND (lease_until IS NULL OR lease_until <= ?)
                 AND (status = 'processing' OR EXISTS (
                     SELECT 1 FROM bed_notice n
                     WHERE n.run_id = o.run_id AND n.operation_id = o.operation_id AND n.delivered_at IS NULL))
               ORDER BY next_at LIMIT ?""",
            now, now, limit,
        ).query(RowMapper { row, _ -> Key(row.getString("run_id"), row.getString("operation_id")) }).list()

    private fun change(statement: String, vararg values: Any?) {
        sql(statement, *values).update()
    }

    private fun sql(statement: String, vararg values: Any?): JdbcClient.StatementSpec =
        jdbc.sql(statement).params(values.map { if (it is Instant) it.atOffset(ZoneOffset.UTC) else it })

    private fun ResultSet.instant(column: String): Instant? = getObject(column, OffsetDateTime::class.java)?.toInstant()
}
