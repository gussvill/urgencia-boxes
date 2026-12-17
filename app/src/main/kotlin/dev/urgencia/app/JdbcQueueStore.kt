package dev.urgencia.app

import org.springframework.context.annotation.Lazy
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Component

/** PostgreSQL storage of what the queue decided. The client is lazy so that the health routes start without a database. */
@Component
class JdbcQueueStore(@Lazy private val jdbc: JdbcClient) : QueueStore {
    override fun profile(runId: String): RunProfile? = TODO("placeholder")

    override fun open(runId: String, profile: RunProfile) = TODO("placeholder")

    override fun records(runId: String): QueueRecords = TODO("placeholder")

    override fun add(runId: String, alert: AlertRecord) = TODO("placeholder")

    override fun add(runId: String, escalation: EscalationRecord) = TODO("placeholder")

    override fun add(runId: String, correction: CorrectionRecord) = TODO("placeholder")

    override fun snapshots(runId: String): Map<String, String> = TODO("placeholder")

    override fun snapshot(runId: String, name: String, document: String) = TODO("placeholder")
}
