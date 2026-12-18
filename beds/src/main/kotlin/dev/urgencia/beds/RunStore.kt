package dev.urgencia.beds

import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import javax.sql.DataSource
import org.springframework.jdbc.core.JdbcOperations
import org.springframework.jdbc.core.JdbcTemplate

/** Keeps the serialized [RunState] of every turn. A turn is never mixed with another one. */
interface RunStore {
    fun load(run: String): String?

    fun save(run: String, state: String)

    /** The turns with a stored state. While a store cannot tell them, the session turns of the shared profile get a 503. */
    fun runs(): List<String> = throw UnsupportedOperationException("This store cannot list its turns")

    /** The turns saved within the last [window], with the moment of their last save. */
    fun recent(window: Duration): Map<String, Instant> = throw UnsupportedOperationException("This store cannot list its turns")
}

/** Volatile store: the isolated profile and the tests. */
class MemoryRunStore(private val clock: Clock = Clock.systemUTC()) : RunStore {
    private val states = ConcurrentHashMap<String, String>()

    override fun load(run: String): String? = states[run]

    override fun save(run: String, state: String) {
        states[run] = state
    }

    override fun runs(): List<String> = states.keys.toList()
}

/** Durable store: one row per turn in the schema of the service, so a restart keeps every reservation. */
class JdbcRunStore(private val jdbc: JdbcOperations) : RunStore {
    override fun load(run: String): String? =
        jdbc.queryForList("SELECT state FROM beds.run_state WHERE run_id = ?", String::class.java, run).firstOrNull()

    override fun save(run: String, state: String) {
        jdbc.update(
            "INSERT INTO beds.run_state (run_id, state) VALUES (?, ?) " +
                "ON CONFLICT (run_id) DO UPDATE SET state = EXCLUDED.state, revision = beds.run_state.revision + 1, " +
                "updated_at = now()",
            run,
            state,
        )
    }

    override fun runs(): List<String> = jdbc.queryForList("SELECT run_id FROM beds.run_state", String::class.java).filterNotNull()
}

/** The isolated profile keeps its state in memory; a shared one uses the database whenever there is one. */
fun selectRunStore(store: String, dataSource: DataSource?): RunStore =
    if (store != "ephemeral" && dataSource != null) JdbcRunStore(JdbcTemplate(dataSource, true)) else MemoryRunStore()
