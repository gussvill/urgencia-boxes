package dev.urgencia.app

/** The scenarios of [ReplayScenariosTest] over the in-memory stores. */
class ReplayImportTest : ReplayScenariosTest() {
    private val storage = QueueScenariosTest.MemoryStorage()

    override fun storage(): QueueScenariosTest.Storage = storage
}
