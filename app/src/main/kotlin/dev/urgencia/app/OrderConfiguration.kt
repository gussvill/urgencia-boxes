package dev.urgencia.app

import java.time.Duration
import org.springframework.context.SmartLifecycle
import org.springframework.context.annotation.Configuration

@Configuration(proxyBeanMethods = false)
class OrderConfiguration {
    fun assignmentsGateway(base: String, token: String): AssignmentsGateway = HttpAssignments(base, token)
}

class HttpAssignments(base: String, token: String, limit: Duration = Duration.ofSeconds(5)) : AssignmentsGateway {
    override fun request(runId: String, order: Order): GatewayAnswer? = GatewayAnswer(501)

    override fun reconcile(runId: String, operationId: String): GatewayAnswer? = GatewayAnswer(501)

    override fun release(runId: String, order: Order): GatewayAnswer? = GatewayAnswer(501)

    override fun simulate(runId: String, mode: String): GatewayAnswer? = GatewayAnswer(501)
}

class OrderRelay(service: OrderService, events: EventStore, orders: OrderStore, waits: List<Duration>) : SmartLifecycle {
    override fun start() {}

    override fun stop() {}

    override fun isRunning(): Boolean = false
}
