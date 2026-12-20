package dev.urgencia.app

/** Which run answers which case, kept in memory with the limit the database also enforces. */
class MemoryCaseStore : CaseStore {
    private val cases = LinkedHashMap<String, CaseId>()

    override fun open(runId: String, caseId: CaseId) {
        check(runId !in cases) { "a second case for the run" }
        cases[runId] = caseId
    }

    private val proofs = mutableMapOf<String, String>()

    override fun evidence(runId: String): String? = proofs[runId]

    override fun freeze(runId: String, document: String) {
        proofs.putIfAbsent(runId, document)
    }

    override fun caseOf(runId: String): CaseId? = cases[runId]
}
