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
class JdbcSessionStore(
    @Lazy private val jdbc: JdbcClient,
    @Lazy private val transactions: TransactionOperations,
) : SessionStore {
    private val budget = RowMapper { row, _ -> Budget(row.instant(1), row.getInt(2)) }
    private val session = RowMapper { row, _ ->
        StoredSession(row.getString(1), row.instant(2), row.instant(3), Budget(row.instant(4), row.getInt(5)))
    }
    private val run = RowMapper { row, _ -> Run(row.getString(1), row.getInt(2), row.getInt(3)) }
    private val action = RowMapper { row, _ ->
        RecordedAction(row.getString(1), Run(row.getString(2), row.getInt(3), row.getInt(4)))
    }

    override fun <T> transaction(work: () -> T): T = transactions.execute { work() }

    override fun signingKey(): ByteArray =
        sql("SELECT signing_key FROM opening_gate").query(RowMapper { row, _ -> row.getBytes(1) }).single()

    override fun lockOpenings(): Budget =
        sql("SELECT window_started_at, window_used FROM opening_gate FOR UPDATE").query(budget).single()

    override fun saveOpenings(openings: Budget) =
        change("UPDATE opening_gate SET window_started_at = ?, window_used = ?", openings.startedAt, openings.used)

    override fun consume(opening: Opening): Boolean =
        sql("INSERT INTO consumed_opening VALUES (?, ?) ON CONFLICT DO NOTHING", opening.nonce, opening.expiresAt)
            .update() == 1

    override fun findSession(digest: String): StoredSession? = selectSession(digest)

    override fun lockSession(digest: String): StoredSession? = selectSession(digest, "FOR UPDATE")

    private fun selectSession(digest: String, lock: String = ""): StoredSession? =
        sql(
            """SELECT digest, opened_at, last_seen_at, writes_started_at, writes_used
               FROM web_session WHERE digest = ? $lock""",
            digest,
        ).query(session).optional().getOrNull()

    override fun addSession(session: StoredSession) = change(
        """INSERT INTO web_session (digest, opened_at, last_seen_at, writes_started_at, writes_used)
           VALUES (?, ?, ?, ?, ?)""",
        session.digest, session.openedAt, session.lastSeenAt, session.writes.startedAt, session.writes.used,
    )

    override fun saveSession(session: StoredSession) = change(
        "UPDATE web_session SET last_seen_at = ?, writes_started_at = ?, writes_used = ? WHERE digest = ?",
        session.lastSeenAt, session.writes.startedAt, session.writes.used, session.digest,
    )

    override fun removeSession(digest: String) = change("DELETE FROM web_session WHERE digest = ?", digest)

    override fun transfer(previous: String, replacement: String, repeatUntil: Instant) {
        change("UPDATE run SET session_digest = ? WHERE session_digest = ?", replacement, previous)
        change("UPDATE session_recovery SET replacement_digest = ? WHERE replacement_digest = ?", replacement, previous)
        change(
            "INSERT INTO session_recovery (previous_digest, replacement_digest, expires_at) VALUES (?, ?, ?)",
            previous, replacement, repeatUntil,
        )
        removeSession(previous)
    }

    override fun lockReplacement(previous: String, now: Instant): StoredSession? =
        sql("SELECT replacement_digest FROM session_recovery WHERE previous_digest = ? AND expires_at > ?", previous, now)
            .query(String::class.java).optional().getOrNull()?.let(::lockSession)

    override fun removeExpired(lastSeen: Instant, opened: Instant, now: Instant, retainSince: Instant) {
        change(
            """DELETE FROM web_session s WHERE (last_seen_at <= ? OR opened_at <= ?)
               AND (last_seen_at <= ? OR NOT EXISTS (
                   SELECT 1 FROM run WHERE session_digest = s.digest AND revision > 0
               ))""",
            lastSeen, opened, retainSince,
        )
        change("DELETE FROM consumed_opening WHERE expires_at <= ?", now)
        change("DELETE FROM session_recovery WHERE expires_at <= ?", now)
    }

    // Always a statement after the one that locked the session, so it sees what the previous holder committed.
    override fun activeRun(digest: String): Run =
        sql(
            "SELECT run_id, ordinal, revision FROM run WHERE session_digest = ? ORDER BY ordinal DESC LIMIT 1",
            digest,
        ).query(run).single()

    override fun ownedRun(digest: String, runId: String): Run? =
        sql("SELECT run_id, ordinal, revision FROM run WHERE session_digest = ? AND run_id = ?", digest, runId)
            .query(run).optional().getOrNull()

    override fun addRun(digest: String, run: Run) = change(
        "INSERT INTO run (run_id, session_digest, ordinal, revision) VALUES (?, ?, ?, ?)",
        run.runId, digest, run.ordinal, run.revision,
    )

    override fun recordedAction(digest: String, key: String): RecordedAction? =
        sql(
            """SELECT a.request_digest, r.run_id, r.ordinal, a.revision
               FROM session_action a JOIN run r ON r.session_digest = a.session_digest AND r.ordinal = a.run_ordinal
               WHERE a.session_digest = ? AND a.action_key = ?""",
            digest, key,
        ).query(action).optional().getOrNull()

    override fun recordAction(digest: String, key: String, action: RecordedAction) = change(
        """INSERT INTO session_action (session_digest, action_key, request_digest, run_ordinal, revision)
           VALUES (?, ?, ?, ?, ?)""",
        digest, key, action.requestDigest, action.run.ordinal, action.run.revision,
    )

    private fun change(statement: String, vararg values: Any) {
        sql(statement, *values).update()
    }

    private fun sql(statement: String, vararg values: Any): JdbcClient.StatementSpec =
        jdbc.sql(statement).params(values.map { if (it is Instant) it.atOffset(ZoneOffset.UTC) else it })

    private fun ResultSet.instant(column: Int): Instant = getObject(column, OffsetDateTime::class.java).toInstant()
}
