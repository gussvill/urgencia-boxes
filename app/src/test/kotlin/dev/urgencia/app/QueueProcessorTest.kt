package dev.urgencia.app

/** The scenarios of [QueueScenariosTest] over the in-memory stores. */
class QueueProcessorTest : QueueScenariosTest() {
    private val stores = MemoryQueueStore.pair()

    override fun stores(): Pair<EventStore, QueueStore> = stores
}
