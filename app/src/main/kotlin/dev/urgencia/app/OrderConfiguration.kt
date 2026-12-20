package dev.urgencia.app

import java.time.Clock
import java.time.Duration
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

/** The orders keep their state next to the events, and reach Asignaciones only where the deployment says it is. */
@Configuration(proxyBeanMethods = false)
class OrderConfiguration {
    /** A blank address sends nothing; a wrong one stops the start, because it can never be right later. */
    @Bean
    fun assignmentsGateway(
        @Value("\${assignments.base-url:}") base: String,
        @Value("\${service.assignments-token:}") token: String,
    ): AssignmentsGateway = if (base.isBlank()) NoAssignments else HttpAssignments(base, token)

    @Bean
    fun orderService(store: EventStore, queue: QueueRecorder, orders: JdbcOrderStore, assignments: AssignmentsGateway, clock: Clock, cases: CaseRecorder) =
        OrderService(store, queue, orders, assignments, clock, cases)

    @Bean
    @ConditionalOnProperty("assignments.base-url")
    fun orderRelay(service: OrderService, store: EventStore, orders: JdbcOrderStore) = OrderRelay(service, store, orders, WAITS)

    private companion object {
        /** The waits after a silence of Asignaciones: short at first, then once every few seconds. */
        val WAITS: List<Duration> = listOf(1L, 2L, 5L).map(Duration::ofSeconds)
    }
}
