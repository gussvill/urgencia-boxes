package dev.urgencia.app

/** The scenarios of [QueueScenariosTest] over the in-memory stores. */
class QueueProcessorTest : QueueScenariosTest() {
    private val storage = MemoryStorage()

    override fun storage(): Storage = storage
}
