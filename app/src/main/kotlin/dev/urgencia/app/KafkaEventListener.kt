package dev.urgencia.app

import java.time.Clock
import org.apache.kafka.clients.consumer.ConsumerRecord
import org.slf4j.LoggerFactory
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.kafka.autoconfigure.KafkaAutoConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Lazy
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.kafka.annotation.KafkaListener
import org.springframework.kafka.listener.DefaultErrorHandler
import org.springframework.kafka.support.Acknowledgment
import org.springframework.stereotype.Component
import org.springframework.util.backoff.FixedBackOff

/**
 * The consumer of the events topic, which exists only in the integration profile (`urgency.kafka.enabled`). Each
 * record goes through the [KafkaEventIntake] and its offset is acknowledged after the transaction of the data has
 * committed. If anything stops before that, the offset stays where it was and the record is delivered again, which
 * the idempotency of the reception makes harmless.
 */
@Component
@ConditionalOnProperty("urgency.kafka.enabled", havingValue = "true")
class KafkaEventListener(private val intake: KafkaEventIntake) {
    private val log = LoggerFactory.getLogger(javaClass)

    @KafkaListener(id = "urgency-events", topics = ["\${urgency.kafka.topic}"], groupId = "\${urgency.kafka.group}")
    fun on(record: ConsumerRecord<String?, ByteArray?>, acknowledgment: Acknowledgment) {
        // The bytes of the header are read as ISO-8859-1, as the server reads the headers of a request, so that the same
        // bytes are the same receipt on both channels and no sequence of bytes is lost or confused with another.
        val keys = record.headers().headers(RECEIPT_HEADER).map { header -> header.value()?.toString(Charsets.ISO_8859_1) }
        when (val result = intake.receive(EventMessage(record.key(), keys, record.value()))) {
            // The body of a message is never logged: only where it came from and what became of it.
            is Intake.Isolated -> log.warn("Event set aside: {} at partition {} offset {}", result.code, record.partition(), record.offset())
            is Intake.Processed -> if (result.reply.status != 200) {
                log.warn("Event refused with status {} at partition {} offset {}", result.reply.status, record.partition(), record.offset())
            }
        }
        // Reached only when the data is committed or the message was set aside: an exception above skips it.
        acknowledgment.acknowledge()
    }

    private companion object {
        const val RECEIPT_HEADER = "Idempotency-Key"
    }
}

/**
 * What the consumer needs besides its listener: the Kafka configuration of Spring Boot, which the application leaves
 * out of the base start, the intake, the lookup of runs and what to do when storing fails.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty("urgency.kafka.enabled", havingValue = "true")
// A plain import: the group of the auto-configurations removes from every import the classes that the application
// excludes, so importing it as an auto-configuration would leave the profile without it.
@Import(KafkaAutoConfiguration::class)
class KafkaIntakeConfiguration {
    @Bean
    fun runSessions(@Lazy jdbc: JdbcClient, sessions: SessionStore): RunSessions = JdbcRunSessions(jdbc, sessions)

    @Bean
    fun kafkaEventIntake(
        processor: EventProcessor,
        store: EventStore,
        runs: RunSessions,
        clock: Clock,
        limits: SessionLimits,
    ): KafkaEventIntake = KafkaEventIntake(processor, store, runs, clock, limits.body.toBytes())

    /** A failure of the listener, which is a failure to store, repeats the record until it succeeds and never skips it. */
    @Bean
    fun kafkaErrorHandler(): DefaultErrorHandler = DefaultErrorHandler(retryForever())

    companion object {
        fun retryForever(): FixedBackOff = FixedBackOff(1_000L, FixedBackOff.UNLIMITED_ATTEMPTS)
    }
}
