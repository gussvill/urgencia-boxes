package dev.urgencia.app

import org.apache.kafka.clients.consumer.ConsumerRecord
import org.springframework.kafka.support.Acknowledgment

// Signatures only: the behavior arrives with the implementation that follows.
class KafkaEventListener(private val intake: KafkaEventIntake) {
    fun on(record: ConsumerRecord<String?, ByteArray?>, acknowledgment: Acknowledgment) {
        TODO("not implemented yet")
    }
}

// Signatures only: the behavior arrives with the implementation that follows.
class KafkaIntakeConfiguration {
    companion object {
        fun retryForever(): org.springframework.util.backoff.FixedBackOff = TODO("not implemented yet")
    }
}
