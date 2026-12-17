package dev.urgencia.app

/** The scenarios of [ReplayScenariosTest] over the in-memory stores. */
class ReplayImportTest : ReplayScenariosTest() {
    private val stores = QueueScenariosTest.MemoryQueueStore.pair()

    override fun stores(): Pair<EventStore, QueueStore> = stores

    override fun runRows(runId: String): Int = if ((stores.first as EventProcessorTest.MemoryStore).has(runId)) 1 else 0
}
