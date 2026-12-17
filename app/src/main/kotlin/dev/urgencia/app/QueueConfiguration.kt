package dev.urgencia.app

import org.springframework.beans.factory.ObjectProvider
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

@Configuration(proxyBeanMethods = false)
class QueueConfiguration {
    /** The queue keeps its records and its orders in the database next to the events, and nowhere when the events are not there. */
    @Bean
    fun queueRecorder(
        store: EventStore,
        database: ObjectProvider<JdbcQueueStore>,
        orders: ObjectProvider<JdbcOrderStore>? = null,
    ): QueueRecorder = if (store is JdbcEventStore) QueueRecorder(database.getObject(), orders?.getIfAvailable()) else QueueRecorder.NONE
}
