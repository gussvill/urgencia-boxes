package dev.urgencia.beds

import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import javax.sql.DataSource
import org.springframework.jdbc.core.JdbcOperations
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.RowMapper

/** Keeps the serialized [RunState] of every turn. A turn is never mixed with another one. */
interface RunStore {
    fun load(run: String): String?

    fun save(run: String, state: String)

    /**
     * The turns saved within the last [window], with the time since their last save. The store measures both with its
     * own clock, the one that dated the saves, so a reader with another clock only counts that time back from its own.
     * While a store cannot tell them, a session turn of the shared profile that needs a place gets a 503.
     */
    fun recent(window: Duration): Map<String, Duration> = throw UnsupportedOperationException("This store cannot list its turns")
}

/** Volatile store: the isolated profile and the tests. */
class MemoryRunStore(private val clock: Clock = Clock.systemUTC()) : RunStore {
    private val states = ConcurrentHashMap<String, String>()
    private val saved = ConcurrentHashMap<String, Instant>()

    override fun load(run: String): String? = states[run]

    override fun save(run: String, state: String) {
        states[run] = state
        saved[run] = clock.instant()
    }

    override fun recent(window: Duration): Map<String, Duration> {
        val now = clock.instant()
        return saved.mapValues { (_, at) -> maxOf(Duration.between(at, now), Duration.ZERO) }.filterValues { it <= window }
    }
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

    /** The database measures the window and the ages, in milliseconds, with the clock that wrote `updated_at`. */
    override fun recent(window: Duration): Map<String, Duration> = jdbc.query(
        "SELECT run_id, CAST(GREATEST(EXTRACT(EPOCH FROM now() - updated_at), 0) * 1000 AS bigint) FROM beds.run_state " +
            "WHERE updated_at >= now() - make_interval(secs => ?)",
        RowMapper { row, _ -> row.getString(1) to Duration.ofMillis(row.getLong(2)) },
        window.toSeconds().toDouble(),
    ).toMap()
}

/** The isolated profile keeps its state in memory; a shared one uses the database whenever there is one. */
fun selectRunStore(store: String, dataSource: DataSource?): RunStore =
    if (store != "ephemeral" && dataSource != null) JdbcRunStore(JdbcTemplate(dataSource, true)) else MemoryRunStore()
