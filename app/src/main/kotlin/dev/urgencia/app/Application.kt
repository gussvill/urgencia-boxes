package dev.urgencia.app

import java.time.Clock
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.kafka.autoconfigure.KafkaAutoConfiguration
import org.springframework.boot.kafka.autoconfigure.metrics.KafkaMetricsAutoConfiguration
import org.springframework.boot.runApplication
import org.springframework.context.annotation.Bean

// Spring Boot's Kafka configuration is left out of the base start, which then holds no template, admin, factory or
// listener registry. The integration profile (KafkaIntakeConfiguration) imports it back.
@SpringBootApplication(proxyBeanMethods = false, exclude = [KafkaAutoConfiguration::class, KafkaMetricsAutoConfiguration::class])
class Application {
    @Bean
    fun wallClock(): Clock = Clock.systemUTC()
}

fun main(args: Array<String>) {
    runApplication<Application>(*args)
}
