package dev.urgencia.app

/** Which run answers which case, kept in memory with the limit the database also enforces. */
class MemoryCaseStore : CaseStore {
    private val cases = LinkedHashMap<String, CaseId>()

    override fun open(runId: String, caseId: CaseId) {
        check(runId !in cases) { "a second case for the run" }
        cases[runId] = caseId
    }

    override fun caseOf(runId: String): CaseId? = cases[runId]
}
