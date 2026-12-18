package dev.urgencia.app

import kotlin.jvm.optionals.getOrNull
import org.springframework.jdbc.core.simple.JdbcClient

/**
 * The session of a run, read from the database and locked with the row of the session store. The run is a bound
 * parameter, never part of the statement.
 */
class JdbcRunSessions(private val jdbc: JdbcClient, private val sessions: SessionStore) : RunSessions {
    override fun lockOwnerOf(runId: String): StoredSession? =
        jdbc.sql("SELECT session_digest FROM run WHERE run_id = ?").param(runId).query(String::class.java).optional().getOrNull()
            ?.let(sessions::lockSession)
}
