package dev.urgencia.app

import kotlin.jvm.optionals.getOrNull
import org.springframework.beans.factory.ObjectProvider
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Lazy
import org.springframework.jdbc.core.RowMapper
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Component

/** The explicit cases of the criteria. `jornada` is the day of the official package, which a run can only replay. */
enum class CaseId(val wire: String) {
    CA1("CA1"),
    CA2("CA2"),
    CA3("CA3"),
    CA4("CA4"),
    CA5("CA5"),
    CA6("CA6"),
    R7("R7"),
    JORNADA("jornada"),
    ;

    companion object {
        fun of(wire: String?): CaseId? = entries.firstOrNull { it.wire == wire }
    }
}

/** Which run answers which case. Calls run inside the transaction of the [EventStore] they accompany. */
interface CaseStore {
    fun open(runId: String, caseId: CaseId)

    fun caseOf(runId: String): CaseId?
}

/** What the runs of the cases need from storage, or nothing where the events are not stored either. */
class CaseRecorder(private val store: CaseStore?) {
    fun open(runId: String, caseId: CaseId) {
        store?.open(runId, caseId)
    }

    fun caseOf(runId: String): CaseId? = store?.caseOf(runId)

    companion object {
        /** A recorder with no storage: no run answers a case. */
        val NONE = CaseRecorder(null)
    }
}

/** PostgreSQL storage of the cases. The client is lazy so that the health routes start without a database. */
@Component
class JdbcCaseStore(@Lazy private val jdbc: JdbcClient) : CaseStore {
    override fun open(runId: String, caseId: CaseId) {
        jdbc.sql("INSERT INTO case_run (run_id, case_id) VALUES (?, ?)").params(runId, caseId.wire).update()
    }

    override fun caseOf(runId: String): CaseId? =
        jdbc.sql("SELECT case_id FROM case_run WHERE run_id = ?").param(runId)
            .query(RowMapper { row, _ -> row.getString("case_id") }).optional().getOrNull()?.let(CaseId::of)
}

/** The cases are kept next to the events, and nowhere when the events are not there. */
@Configuration(proxyBeanMethods = false)
class CaseConfiguration {
    @Bean
    fun caseRecorder(store: EventStore, database: ObjectProvider<JdbcCaseStore>): CaseRecorder =
        if (store is JdbcEventStore) CaseRecorder(database.getObject()) else CaseRecorder.NONE
}
