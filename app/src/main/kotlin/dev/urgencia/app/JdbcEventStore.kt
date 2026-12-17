package dev.urgencia.app

import java.time.Instant
import org.springframework.context.annotation.Lazy
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionOperations

/** PostgreSQL storage. The dependencies are lazy so that the health routes can start without a database. */
@Component
class JdbcEventStore(
    @Lazy private val jdbc: JdbcClient,
    @Lazy private val transactions: TransactionOperations,
) : EventStore {
    override fun <T> transaction(work: () -> T): T = TODO("storage")

    override fun run(runId: String, now: Instant): RunState = TODO("storage")

    override fun lock(runId: String, now: Instant): RunState = TODO("storage")

    override fun save(state: RunState): Unit = TODO("storage")

    override fun action(runId: String, key: String): RecordedAction? = TODO("storage")

    override fun record(runId: String, key: String, action: RecordedAction): Unit = TODO("storage")

    override fun original(runId: String, eventId: String): StoredEvent? = TODO("storage")

    override fun lastAccepted(runId: String, patientId: String): StoredEvent? = TODO("storage")

    override fun occupant(runId: String, box: String): String? = TODO("storage")

    override fun add(runId: String, event: StoredEvent): Unit = TODO("storage")

    override fun release(runId: String, visitId: String, receipt: Long): Unit = TODO("storage")

    override fun events(runId: String, upTo: Long): List<StoredEvent> = TODO("storage")
}
