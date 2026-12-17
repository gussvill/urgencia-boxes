package dev.urgencia.assignments

import java.time.Clock
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

/** The service of the orders exists only when the deployment says where the other two systems are. */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = ["urgency.base-url", "beds.base-url"])
class AssignmentConfiguration {
    @Bean
    fun assignments(
        store: AssignmentStore,
        @Value("\${urgency.base-url}") urgency: String,
        @Value("\${service.app-token:}") urgencyToken: String,
        @Value("\${beds.base-url}") beds: String,
        @Value("\${service.beds-token:}") bedsToken: String,
        @Value("\${beds.scope:}") scope: String,
        @Value("\${beds.interface:official}") bedInterface: String,
    ): Assignments {
        require(scope in setOf("shared", "isolated")) { "beds.scope must be shared or isolated" }
        require(bedInterface in setOf("official", "extension")) { "beds.interface must be official or extension" }
        val shared = scope == "shared"
        require(shared || bedInterface == "official") { "the private extension needs the shared scope" }
        val clock = Clock.systemUTC()
        return Assignments(
            store,
            HttpBeds(beds, bedsToken, shared, bedInterface == "extension"),
            HttpUrgency(urgency, urgencyToken),
            Resilience4jCircuitBreaker(clock, System::nanoTime),
            clock,
        )
    }

    @Bean
    fun assignmentWorker(service: Assignments, store: AssignmentStore): AssignmentWorker =
        AssignmentWorker(service, store, Clock.systemUTC())
}
