package dev.urgencia.app

import org.apache.kafka.clients.consumer.ConsumerConfig
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.ApplicationContext
import org.springframework.kafka.config.KafkaListenerEndpointRegistry
import org.springframework.kafka.core.ConsumerFactory
import org.springframework.kafka.listener.AbstractMessageListenerContainer
import org.springframework.kafka.listener.ContainerProperties
import org.springframework.kafka.listener.DefaultErrorHandler
import org.springframework.util.backoff.FixedBackOff

/**
 * The integration profile as the start of the application wires it, with a broker that is not there and without
 * starting the container: what the consumer reads, when it acknowledges and what it does when storing fails.
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "spring.autoconfigure.exclude=org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration," +
            "org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration",
        "urgency.kafka.enabled=true",
        "spring.kafka.bootstrap-servers=127.0.0.1:1",
        "spring.kafka.listener.auto-startup=false",
    ],
)
class KafkaIntegrationProfileTest(@Autowired private val context: ApplicationContext) {
    private fun container(): AbstractMessageListenerContainer<*, *> {
        val registry = context.getBean(KafkaListenerEndpointRegistry::class.java)
        return assertInstanceOf(AbstractMessageListenerContainer::class.java, registry.getListenerContainer("urgency-events"))
    }

    @Test
    fun scn003_theProfileCreatesTheIntakeTheListenerAndTheRunLookup() {
        assertEquals(1, context.getBeanNamesForType(KafkaEventListener::class.java).size)
        assertEquals(1, context.getBeanNamesForType(KafkaEventIntake::class.java).size)
        assertEquals(1, context.getBeanNamesForType(RunSessions::class.java).size)
    }

    @Test
    fun scn012_theContainerReadsTheTopicOfTheGroupAndAcknowledgesEachRecordByItself() {
        val container = container()

        assertEquals(listOf("urgency.events"), container.containerProperties.topics?.toList())
        assertEquals("urgency-app", container.containerProperties.groupId)
        assertEquals(ContainerProperties.AckMode.MANUAL_IMMEDIATE, container.containerProperties.ackMode)
        assertFalse(container.isRunning)
    }

    @Test
    fun scn012_aFailureOfTheListenerRetriesTheRecordAndNeverSkipsIt() {
        assertInstanceOf(DefaultErrorHandler::class.java, container().commonErrorHandler)
        val backOff = KafkaIntakeConfiguration.retryForever()

        assertEquals(FixedBackOff.UNLIMITED_ATTEMPTS, backOff.maxAttempts)
        assertEquals(1_000L, backOff.interval)
    }

    @Test
    fun scn012_theConsumerNeverCommitsOffsetsByItselfAndStartsFromTheBeginningOfAnUnknownGroup() {
        val properties = context.getBean(ConsumerFactory::class.java).configurationProperties

        assertEquals("false", properties[ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG].toString())
        assertEquals("earliest", properties[ConsumerConfig.AUTO_OFFSET_RESET_CONFIG].toString())
        assertNotNull(properties[ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG])
        assertEquals("org.apache.kafka.common.serialization.ByteArrayDeserializer", properties[ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG].toString().removePrefix("class "))
    }
}
