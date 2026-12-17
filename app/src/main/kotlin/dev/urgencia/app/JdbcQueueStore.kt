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

/** PostgreSQL storage of what the queue decided. The client is lazy so that the health routes start without a database. */
@Component
class JdbcQueueStore(@Lazy private val jdbc: JdbcClient) : QueueStore {
    private val alertRow = RowMapper { row, _ ->
        AlertRecord(
            requireNotNull(AlertKind.entries.firstOrNull { it.wire == row.getString("kind") }), row.instant("occurred_at"),
            row.getString("visit_id"), row.getString("patient_id"), row.place(),
        )
    }
    private val escalationRow = RowMapper { row, _ ->
        EscalationRecord(
            row.getString("visit_id"), row.getString("patient_id"), row.getInt("from_category"), row.getInt("to_category"),
            row.instant("detected_at"), row.getLong("wait_seconds"), row.getLong("sequence"), row.place(),
        )
    }
    private val correctionRow = RowMapper { row, _ ->
        CorrectionRecord(row.getString("visit_id"), row.getString("patient_id"), row.getString("event_id"), row.instant("noted_at"), row.place())
    }

    override fun profile(runId: String): RunProfile? =
        sql("SELECT mode, source, input_sha256, lines FROM run_profile WHERE run_id = ?", runId)
            .query(
                RowMapper { row, _ ->
                    RunProfile(
                        RunMode.entries.first { it.wire == row.getString("mode") }, row.getString("source"),
                        row.getString("input_sha256"), row.getInt("lines").takeUnless { row.wasNull() },
                    )
                },
            ).optional().getOrNull()

    override fun open(runId: String, profile: RunProfile) = change(
        "INSERT INTO run_profile (run_id, mode, source, input_sha256, lines) VALUES (?, ?, ?, ?, ?)",
        runId, profile.mode.wire, profile.source, profile.inputSha256, profile.lines,
    )

    override fun records(runId: String) = QueueRecords(
        sql(
            "SELECT kind, occurred_at, visit_id, patient_id, at_receipt, phase FROM queue_alert WHERE run_id = ? ORDER BY alert_no",
            runId,
        ).query(alertRow).list(),
        sql(
            "SELECT visit_id, patient_id, from_category, to_category, detected_at, wait_seconds, sequence, at_receipt, phase " +
                "FROM queue_escalation WHERE run_id = ? ORDER BY sequence",
            runId,
        ).query(escalationRow).list(),
        sql(
            "SELECT visit_id, patient_id, event_id, noted_at, at_receipt, phase FROM queue_correction WHERE run_id = ? " +
                "ORDER BY at_receipt, phase, visit_id",
            runId,
        ).query(correctionRow).list(),
    )

    override fun add(runId: String, alert: AlertRecord) = change(
        "INSERT INTO queue_alert (run_id, kind, occurred_at, visit_id, patient_id, at_receipt, phase) VALUES (?, ?, ?, ?, ?, ?, ?)",
        runId, alert.kind.wire, alert.at, alert.visitId, alert.patientId, alert.place.receipt, alert.place.phase,
    )

    override fun add(runId: String, escalation: EscalationRecord) = change(
        """INSERT INTO queue_escalation (run_id, visit_id, patient_id, from_category, to_category, detected_at, wait_seconds,
               sequence, at_receipt, phase)
           VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
        runId, escalation.visitId, escalation.patientId, escalation.from, escalation.to, escalation.at,
        escalation.waitSeconds, escalation.sequence, escalation.place.receipt, escalation.place.phase,
    )

    override fun add(runId: String, correction: CorrectionRecord) = change(
        "INSERT INTO queue_correction (run_id, visit_id, patient_id, event_id, noted_at, at_receipt, phase) VALUES (?, ?, ?, ?, ?, ?, ?)",
        runId, correction.visitId, correction.patientId, correction.eventId, correction.notedAt, correction.place.receipt,
        correction.place.phase,
    )

    override fun snapshots(runId: String): Map<String, String> =
        sql("SELECT name, document FROM replay_snapshot WHERE run_id = ? ORDER BY name", runId)
            .query(RowMapper { row, _ -> row.getString("name") to row.getString("document") }).list().toMap()

    override fun snapshot(runId: String, name: String, document: String) = change(
        "INSERT INTO replay_snapshot (run_id, name, document) VALUES (?, ?, ?) " +
            "ON CONFLICT (run_id, name) DO UPDATE SET document = EXCLUDED.document",
        runId, name, document,
    )

    private fun change(statement: String, vararg values: Any?) {
        sql(statement, *values).update()
    }

    private fun sql(statement: String, vararg values: Any?): JdbcClient.StatementSpec =
        jdbc.sql(statement).params(values.map { if (it is Instant) it.atOffset(ZoneOffset.UTC) else it })

    private fun ResultSet.instant(column: String): Instant = getObject(column, OffsetDateTime::class.java).toInstant()

    private fun ResultSet.place() = Place(getLong("at_receipt"), getInt("phase"))
}
