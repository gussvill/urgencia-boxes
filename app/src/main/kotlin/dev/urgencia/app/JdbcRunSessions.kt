package dev.urgencia.app

import org.springframework.jdbc.core.simple.JdbcClient

// Signatures only: the behavior arrives with the implementation that follows.
class JdbcRunSessions(private val jdbc: JdbcClient) : RunSessions {
    override fun sessionOf(runId: String): String? = TODO("not implemented yet")
}
