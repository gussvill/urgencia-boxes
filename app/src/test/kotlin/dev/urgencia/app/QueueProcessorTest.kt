package dev.urgencia.app

/** The scenarios of [QueueScenariosTest] over the in-memory stores. */
class QueueProcessorTest : QueueScenariosTest() {
    private val events = EventProcessorTest.MemoryStore()
    private val records = MemoryQueueStore()

    override fun stores(): Pair<EventStore, QueueStore> = events to records
}
