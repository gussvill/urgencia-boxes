package dev.urgencia.app

import java.io.File
import java.time.Duration
import java.util.Properties
import java.util.UUID
import org.apache.kafka.clients.admin.Admin
import org.apache.kafka.clients.admin.AdminClientConfig
import org.apache.kafka.clients.admin.NewTopic
import org.apache.kafka.clients.consumer.ConsumerConfig
import org.apache.kafka.clients.consumer.KafkaConsumer
import org.apache.kafka.clients.producer.KafkaProducer
import org.apache.kafka.clients.producer.ProducerConfig
import org.apache.kafka.clients.producer.ProducerRecord
import org.apache.kafka.common.TopicPartition
import org.apache.kafka.common.config.ConfigResource
import org.apache.kafka.common.header.internals.RecordHeader
import org.apache.kafka.common.serialization.ByteArrayDeserializer
import org.apache.kafka.common.serialization.ByteArraySerializer
import org.apache.kafka.common.serialization.StringDeserializer
import org.apache.kafka.common.serialization.StringSerializer
import org.testcontainers.kafka.KafkaContainer

/**
 * The real broker of the integration tests: the image that the Compose stack runs, in a container that lives as long
 * as the test JVM, and the few operations the tests need on it. Each test works on a topic and a group of its own.
 */
object KafkaBroker {
    private val container: KafkaContainer by lazy {
        val compose = File(System.getProperty("composeFile", "compose.yaml")).takeIf { it.isFile }?.readText()
        val image = compose?.let { Regex("image:\\s*(apache/kafka:[^@\\s]+)").find(it)?.groupValues?.get(1) } ?: "apache/kafka:4.2.2"
        // The broker stores what it receives as the Compose one does: the consumer has no lz4 or snappy codec.
        val compression = compose?.let { Regex("KAFKA_COMPRESSION_TYPE:\\s*\"?(\\w+)").find(it)?.groupValues?.get(1) } ?: "uncompressed"
        KafkaContainer(image).withEnv("KAFKA_COMPRESSION_TYPE", compression).also { it.start() }
    }

    val bootstrapServers: String get() = container.bootstrapServers

    /** A new topic with [partitions] partitions and a name nobody else uses. */
    fun topic(partitions: Int = 1): String {
        val name = "urgency.events." + UUID.randomUUID().toString().take(8)
        admin().use { it.createTopics(listOf(NewTopic(name, partitions, 1.toShort()))).all().get() }
        return name
    }

    /** A group nobody else uses. */
    fun group(): String = "urgency-app-" + UUID.randomUUID().toString().take(8)

    /**
     * Sends one message as a producer of the topic would: the run is the key, the receipt travels in a header. The
     * producer compresses the batch with [compression], one of the codecs of the JDK or none.
     */
    fun send(topic: String, run: String?, body: ByteArray?, receipt: String?, compression: String = "none") {
        producer(compression).use { producer ->
            val record = ProducerRecord<String?, ByteArray?>(topic, run, body)
            if (receipt != null) record.headers().add(RecordHeader("Idempotency-Key", receipt.toByteArray()))
            producer.send(record).get()
        }
    }

    fun send(topic: String, run: String?, body: String, receipt: String?, compression: String = "none") =
        send(topic, run, body.toByteArray(), receipt, compression)

    /** The `compression.type` the broker applies to the topic: what its messages are stored as. */
    fun storedAs(topic: String): String = admin().use { admin ->
        val resource = ConfigResource(ConfigResource.Type.TOPIC, topic)
        admin.describeConfigs(listOf(resource)).all().get().getValue(resource).get("compression.type").value()
    }

    /** The offsets the group has committed in the topic, one per partition that has one. */
    fun committed(topic: String, group: String): Map<Int, Long> = admin().use { admin ->
        admin.listConsumerGroupOffsets(group).partitionsToOffsetAndMetadata().get()
            .filterKeys { it.topic() == topic }.entries.associate { it.key.partition() to it.value.offset() }
    }

    /** The offset after the last message of each partition of the topic. */
    fun end(topic: String): Map<Int, Long> = consumer().use { consumer ->
        val partitions = consumer.partitionsFor(topic).map { TopicPartition(topic, it.partition()) }
        consumer.endOffsets(partitions).entries.associate { it.key.partition() to it.value }
    }

    /** Whether the group has acknowledged every message the topic holds. */
    fun caughtUp(topic: String, group: String): Boolean = committed(topic, group) == end(topic).filterValues { it > 0 }

    private fun admin(): Admin = Admin.create(Properties().apply { put(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers) })

    private fun producer(compression: String) = KafkaProducer<String?, ByteArray?>(
        Properties().apply {
            put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers)
            put(ProducerConfig.COMPRESSION_TYPE_CONFIG, compression)
            put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer::class.java.name)
            put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, ByteArraySerializer::class.java.name)
            put(ProducerConfig.ACKS_CONFIG, "all")
        },
    )

    private fun consumer() = KafkaConsumer<String?, ByteArray?>(
        Properties().apply {
            put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers)
            put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer::class.java.name)
            put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, ByteArrayDeserializer::class.java.name)
            put(ConsumerConfig.DEFAULT_API_TIMEOUT_MS_CONFIG, Duration.ofSeconds(30).toMillis().toString())
        },
    )
}
