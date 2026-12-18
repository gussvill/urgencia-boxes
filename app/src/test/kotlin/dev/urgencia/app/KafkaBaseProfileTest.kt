package dev.urgencia.app

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.kafka.autoconfigure.KafkaProperties
import org.springframework.context.ApplicationContext
import org.springframework.kafka.config.KafkaListenerEndpointRegistry
import org.springframework.kafka.core.ConsumerFactory
import org.springframework.kafka.core.KafkaAdmin
import org.springframework.kafka.core.KafkaTemplate
import org.springframework.kafka.core.ProducerFactory

/**
 * The base start: no broker is named by the tests and none is needed, because the consumer exists only when the
 * integration profile turns it on. The start itself is the one that ApplicationTest checks over HTTP.
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "spring.autoconfigure.exclude=org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration," +
            "org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration",
    ],
)
class KafkaBaseProfileTest(@Autowired private val context: ApplicationContext) {
    @Test
    fun scn003_theConsumerIsOffByDefault() {
        assertEquals("false", context.environment.getProperty("urgency.kafka.enabled"))
    }

    @Test
    fun scn003_withoutTheProfileNoConsumerNoIntakeAndNoListenerContainerExist() {
        assertEquals(emptyList<String>(), context.getBeanNamesForType(KafkaEventListener::class.java).toList())
        assertEquals(emptyList<String>(), context.getBeanNamesForType(KafkaEventIntake::class.java).toList())
        assertEquals(emptyList<String>(), context.getBeanNamesForType(RunSessions::class.java).toList())
        val registry = context.getBeanProvider(KafkaListenerEndpointRegistry::class.java).getIfAvailable()
        assertTrue(registry == null || registry.listenerContainers.isEmpty())
    }

    @Test
    fun scn003_withoutTheProfileSpringBootCreatesNothingOfKafkaNotEvenTheTemplateTheAdminOrTheFactories() {
        val types = listOf(
            KafkaTemplate::class.java, KafkaAdmin::class.java, ProducerFactory::class.java, ConsumerFactory::class.java,
            KafkaProperties::class.java, KafkaListenerEndpointRegistry::class.java,
        )

        types.forEach { assertEquals(emptyList<String>(), context.getBeanNamesForType(it).toList(), it.simpleName) }
    }

    @Test
    fun scn003_theEventsKeepTheirRouteWithoutTheProfile() {
        assertEquals(1, context.getBeanNamesForType(EventProcessor::class.java).size)
        assertEquals(1, context.getBeanNamesForType(EventsApi::class.java).size)
    }
}
