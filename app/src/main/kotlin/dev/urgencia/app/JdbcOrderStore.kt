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

/** PostgreSQL storage of the orders. The client is lazy so that the health routes start without a database. */
@Component
class JdbcOrderStore(@Lazy private val jdbc: JdbcClient) : OrderStore {
    private val controlRow = RowMapper { row, _ ->
        RunControl(
            row.getBoolean("paused"), row.getString("mode"), row.getString("before_outage"), row.getBoolean("circuit_open"),
            row.getInt("circuit_revision"),
        )
    }
    private val orderRow = RowMapper { row, _ ->
        Order(
            row.getString("operation_id"), row.getString("visit_id"), row.getString("patient_id"),
            OrderStatus.entries.first { it.wire == row.getString("status") },
            OrderResolution.entries.first { it.wire == row.getString("resolution") },
            row.getInt("attempts"), row.getString("box"), row.getString("error_code"), row.getString("hold"), row.getInt("version"),
            row.getBoolean("granted"), row.getInt("checks"), row.instant("alerted_at"), row.getBoolean("alert_closed"),
            row.getBoolean("conflict"), Release.entries.first { it.wire == row.getString("release") },
        )
    }
    private val transitionRow = RowMapper { row, _ ->
        OrderTransition(
            row.getLong("sequence"), requireNotNull(row.instant("occurred_at")), row.getString("operation_id"), row.getString("visit_id"),
            row.getString("from_state"), row.getString("to_state"), row.getString("reason"), row.getString("correlation_id"),
        )
    }
    private val activityRow = RowMapper { row, _ ->
        OrderActivity(
            ActivityKind.entries.first { it.wire == row.getString("kind") }, requireNotNull(row.instant("occurred_at")),
            Place(row.getLong("at_receipt"), row.getInt("phase")), row.getString("operation_id"), row.getString("visit_id"),
            row.getString("patient_id"), row.getInt("attempt").takeUnless { row.wasNull() }, row.getString("box"),
            row.getString("reason"), row.getString("event_id"),
        )
    }
    private val conflictRow = RowMapper { row, _ ->
        BoxConflict(requireNotNull(row.instant("occurred_at")), row.getString("box"), row.getString("visit_id"), row.getString("holder_id"))
    }

    override fun control(runId: String): RunControl =
        sql("SELECT * FROM run_control WHERE run_id = ?", runId).query(controlRow).optional().getOrNull() ?: RunControl()

    override fun save(runId: String, control: RunControl) = change(
        """INSERT INTO run_control (run_id, paused, mode, before_outage, circuit_open, circuit_revision) VALUES (?, ?, ?, ?, ?, ?)
           ON CONFLICT (run_id) DO UPDATE SET paused = EXCLUDED.paused, mode = EXCLUDED.mode, before_outage = EXCLUDED.before_outage,
               circuit_open = EXCLUDED.circuit_open, circuit_revision = EXCLUDED.circuit_revision""",
        runId, control.paused, control.mode, control.beforeOutage, control.circuitOpen, control.circuitRevision,
    )

    override fun orders(runId: String): List<Order> =
        sql("SELECT * FROM bed_order WHERE run_id = ? ORDER BY order_no", runId).query(orderRow).list()

    override fun order(runId: String, operationId: String): Order? =
        sql("SELECT * FROM bed_order WHERE run_id = ? AND operation_id = ?", runId, operationId).query(orderRow).optional().getOrNull()

    override fun add(runId: String, order: Order) = change(
        """INSERT INTO bed_order (status, resolution, attempts, box, error_code, hold, version, granted, checks, alerted_at,
               alert_closed, conflict, release, run_id, operation_id, visit_id, patient_id)
           VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
        *values(runId, order), order.visitId, order.patientId,
    )

    override fun save(runId: String, order: Order) = change(
        """UPDATE bed_order SET status = ?, resolution = ?, attempts = ?, box = ?, error_code = ?, hold = ?, version = ?, granted = ?,
               checks = ?, alerted_at = ?, alert_closed = ?, conflict = ?, release = ?, refusal = NULL
           WHERE run_id = ? AND operation_id = ?""",
        *values(runId, order),
    )

    override fun refuse(runId: String, operationId: String, code: String) =
        change("UPDATE bed_order SET refusal = ? WHERE run_id = ? AND operation_id = ?", code, runId, operationId)

    private fun values(runId: String, order: Order): Array<Any?> = arrayOf(
        order.status.wire, order.resolution.wire, order.attempts, order.box, order.errorCode, order.hold, order.version,
        order.granted, order.checks, order.alertedAt, order.alertClosed, order.conflict, order.release.wire, runId, order.operationId,
    )

    override fun records(runId: String) = OrderRecords(
        control(runId),
        orders(runId),
        sql("SELECT * FROM order_transition WHERE run_id = ? ORDER BY sequence", runId).query(transitionRow).list(),
        sql("SELECT * FROM order_activity WHERE run_id = ? ORDER BY activity_no", runId).query(activityRow).list(),
        sql("SELECT * FROM box_conflict WHERE run_id = ? ORDER BY conflict_no", runId).query(conflictRow).list(),
    )

    override fun add(runId: String, transition: OrderTransition) = change(
        """INSERT INTO order_transition (run_id, sequence, occurred_at, operation_id, visit_id, from_state, to_state, reason, correlation_id)
           VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)""",
        runId, transition.sequence, transition.at, transition.operationId, transition.visitId, transition.from, transition.to,
        transition.reason, transition.correlationId,
    )

    override fun add(runId: String, activity: OrderActivity) = change(
        """INSERT INTO order_activity (run_id, kind, occurred_at, at_receipt, phase, operation_id, visit_id, patient_id, attempt, box,
               reason, event_id)
           VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
        runId, activity.kind.wire, activity.at, activity.place.receipt, activity.place.phase, activity.operationId, activity.visitId,
        activity.patientId, activity.attempt, activity.box, activity.reason, activity.eventId,
    )

    override fun add(runId: String, conflict: BoxConflict) = change(
        "INSERT INTO box_conflict (run_id, occurred_at, box, visit_id, holder_id) VALUES (?, ?, ?, ?, ?)",
        runId, conflict.at, conflict.box, conflict.visitId, conflict.holderId,
    )

    override fun untold(limit: Int): List<Pair<String, String>> =
        sql(
            "SELECT run_id, operation_id FROM bed_order WHERE refusal IS NULL AND (status = 'transport_pending' OR release = 'wanted') " +
                "ORDER BY order_no LIMIT ?",
            limit,
        ).query(RowMapper { row, _ -> row.getString(1) to row.getString(2) }).list()

    private fun change(statement: String, vararg values: Any?) {
        sql(statement, *values).update()
    }

    private fun sql(statement: String, vararg values: Any?): JdbcClient.StatementSpec =
        jdbc.sql(statement).params(values.map { if (it is Instant) it.atOffset(ZoneOffset.UTC) else it })

    private fun ResultSet.instant(column: String): Instant? = getObject(column, OffsetDateTime::class.java)?.toInstant()
}
