package dev.urgencia.app

import kotlin.jvm.optionals.getOrNull
import org.springframework.jdbc.core.simple.JdbcClient

/** The session of a run, read from the database. The run is a bound parameter, never part of the statement. */
class JdbcRunSessions(private val jdbc: JdbcClient) : RunSessions {
    override fun sessionOf(runId: String): String? =
        jdbc.sql("SELECT session_digest FROM run WHERE run_id = ?").param(runId).query(String::class.java).optional().getOrNull()
}
