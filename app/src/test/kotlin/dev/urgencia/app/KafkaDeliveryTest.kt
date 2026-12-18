package dev.urgencia.app

import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.sql.DriverManager
import java.time.Duration
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import org.apache.kafka.clients.consumer.ConsumerRecord
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.kafka.core.ConsumerFactory
import org.springframework.kafka.listener.AcknowledgingMessageListener
import org.springframework.kafka.listener.ContainerProperties
import org.springframework.kafka.listener.KafkaMessageListenerContainer
import org.springframework.kafka.support.Acknowledgment
import tools.jackson.databind.json.JsonMapper

/**
 * The delivery of events through a real Kafka broker over a real PostgreSQL (SCN-003, SCN-004, SCN-012). The data
 * of a message is committed before its offset, a consumer that dies between the two gets the message again after
 * the restart, and what the topic leaves in the queue, the alerts, the reservations and the rejections is what the
 * same events leave over HTTP. The patients and the events are synthetic.
 */
@Tag("integration")
class KafkaDeliveryTest {
    /** What a browser holds after opening a session. */
    private data class Session(val cookie: String, val csrf: String, val run: String)

    private val http = HttpClient.newHttpClient()
    private val json = JsonMapper()
    private val serviceKey = UUID.randomUUID().toString()

    /** The application over the real database. With [consume] false the container of the topic is created but not started. */
    private fun launch(topic: String, group: String, consume: Boolean = true, brokers: String = KafkaBroker.bootstrapServers): ConfigurableApplicationContext =
        SpringApplicationBuilder(Application::class.java)
            .properties(
                "spring.datasource.url=${PostgresEventProcessorTest.Database.url}",
                "spring.datasource.username=${PostgresEventProcessorTest.Database.USER}",
                "spring.datasource.password=${PostgresEventProcessorTest.Database.appPassword}",
            )
            // Startup arguments beat application.properties, which fixes these values; default properties do not.
            .run(
                "--server.port=0", "--urgency.kafka.enabled=true", "--urgency.kafka.topic=$topic", "--urgency.kafka.group=$group",
                "--spring.kafka.bootstrap-servers=$brokers", "--spring.kafka.listener.auto-startup=$consume",
                "--service.app-token=$serviceKey",
            )

    private fun port(context: ConfigurableApplicationContext): Int = requireNotNull(context.environment.getProperty("local.server.port")).toInt()

    private fun request(port: Int, path: String) = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port$path")).timeout(Duration.ofSeconds(20))

    private fun send(request: HttpRequest.Builder): HttpResponse<String> = http.send(request.build(), HttpResponse.BodyHandlers.ofString())

    /** Opens a session as the browser does: a token from the bootstrap, then the session with the origin. */
    private fun open(port: Int): Session {
        val bootstrap = send(request(port, "/api/v1/bootstrap").GET())
        val response = send(
            request(port, "/api/v1/sessions").header("Origin", ORIGIN)
                .header("X-CSRF-Token", json.readTree(bootstrap.body()).get("csrfToken").asString())
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString("{}")),
        )
        assertEquals(201, response.statusCode())
        val body = json.readTree(response.body())
        return Session(response.headers().firstValue("Set-Cookie").orElseThrow().substringBefore(';'), body.get("csrfToken").asString(), body.get("runId").asString())
    }

    private fun write(port: Int, session: Session, path: String, key: String, body: String): HttpResponse<String> = send(
        request(port, path).header("Cookie", session.cookie).header("X-CSRF-Token", session.csrf).header("Origin", ORIGIN)
            .header("Idempotency-Key", key).header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body)),
    )

    private fun read(port: Int, session: Session, path: String): String {
        val response = send(request(port, path).header("Cookie", session.cookie).GET())
        assertEquals(200, response.statusCode())
        return response.body()
    }

    /** What the run stored for each event it received, in order of reception. */
    private fun received(run: String): List<String> = DriverManager.getConnection(
        PostgresEventProcessorTest.Database.url, PostgresEventProcessorTest.Database.USER, PostgresEventProcessorTest.Database.appPassword,
    ).use { connection ->
        connection.prepareStatement(
            "SELECT event_id || ':' || outcome || ':' || coalesce(reason, '') FROM received_event WHERE run_id = ? ORDER BY receipt",
        ).use { statement ->
            statement.setString(1, run)
            statement.executeQuery().use { rows -> generateSequence { if (rows.next()) rows.getString(1) else null }.toList() }
        }
    }

    /** Makes the session of the run look as if it had last been used [ago] before now, as an idle session looks. */
    private fun idleSince(run: String, ago: Duration) = DriverManager.getConnection(
        PostgresEventProcessorTest.Database.url, PostgresEventProcessorTest.Database.USER, PostgresEventProcessorTest.Database.appPassword,
    ).use { connection ->
        connection.prepareStatement(
            "UPDATE web_session SET last_seen_at = ? WHERE digest = (SELECT session_digest FROM run WHERE run_id = ?)",
        ).use { statement ->
            statement.setObject(1, OffsetDateTime.now(ZoneOffset.UTC).minus(ago))
            statement.setString(2, run)
            assertEquals(1, statement.executeUpdate())
        }
    }

    /** A document of the API as two runs can be compared: without the run, the instants of the server and the operations. */
    private fun neutral(document: String, run: String): String = document.replace(run, "<run>")
        .replace(Regex("\\d{4}-\\d{2}-\\d{2}T[0-9:.]+Z"), "<time>")
        .replace(Regex("op-[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"), "<operation>")

    private fun caughtUp(topic: String, group: String) {
        await().atMost(Duration.ofSeconds(90)).pollInterval(Duration.ofMillis(250)).until { KafkaBroker.caughtUp(topic, group) }
    }

    /**
     * A consumer that commits the data of each message and dies before its offset reaches the broker: it runs the
     * listener of the application with an acknowledgment that does nothing, and stops once it has delivered [expected].
     */
    @Suppress("UNCHECKED_CAST")
    private fun deliverWithoutAcknowledging(context: ConfigurableApplicationContext, topic: String, group: String, expected: Int) {
        val listener = context.getBean(KafkaEventListener::class.java)
        val delivered = AtomicInteger()
        val properties = ContainerProperties(topic).apply {
            setGroupId(group)
            ackMode = ContainerProperties.AckMode.MANUAL_IMMEDIATE
            setMessageListener(
                AcknowledgingMessageListener<String, ByteArray> { record, _ ->
                    listener.on(record as ConsumerRecord<String?, ByteArray?>, Acknowledgment { })
                    delivered.incrementAndGet()
                },
            )
        }
        val container = KafkaMessageListenerContainer(context.getBean(ConsumerFactory::class.java) as ConsumerFactory<String, ByteArray>, properties)
        container.start()
        try {
            await().atMost(Duration.ofSeconds(90)).until { delivered.get() >= expected }
        } finally {
            container.stop()
        }
    }

    /** A line of the topic: the receipt it travels under and its body. */
    private class Line(val receipt: String, val body: String)

    @Test
    fun scn012_aCrashAfterTheCommitAndBeforeTheOffsetChangesNothingWhenTheMessagesComeAgain() {
        PostgresEventProcessorTest.Database.reset()
        val topic = KafkaBroker.topic()
        val group = KafkaBroker.group()
        val lines = listOf(
            Line("rcpt-1", KafkaEvents.arrival("EV-1", "PAC-1", "10:00")),
            Line("rcpt-2", KafkaEvents.triage("EV-2", "PAC-1", "10:05")),
            Line("rcpt-3", KafkaEvents.discharge("EV-3", "PAC-1", "10:10")),
            Line("rcpt-4", KafkaEvents.arrival("EV-4", "PAC-2", "10:15")),
            Line("rcpt-5", KafkaEvents.triage("EV-5", "PAC-2", "10:16", 2)),
            Line("rcpt-6", KafkaEvents.discharge("EV-6", "PAC-2", "10:17")),
        )
        val expected = listOf(
            "EV-1:accepted:", "EV-2:accepted:", "EV-3:rejected:invalid_transition",
            "EV-4:accepted:", "EV-5:accepted:", "EV-6:rejected:invalid_transition",
        )

        val crashed = launch(topic, group, consume = false)
        val session: Session
        val before: String
        try {
            session = open(port(crashed))
            lines.forEach { KafkaBroker.send(topic, session.run, it.body, it.receipt) }
            deliverWithoutAcknowledging(crashed, topic, group, lines.size)
            // The data is committed and the broker has not heard of it.
            assertEquals(expected, received(session.run))
            assertEquals(emptyMap<Int, Long>(), KafkaBroker.committed(topic, group))
            before = read(port(crashed), session, "/api/v1/history")
        } finally {
            crashed.close()
        }

        val restarted = launch(topic, group)
        try {
            caughtUp(topic, group)
            // The messages came again and the premature discharges were reported once each, in the order they came.
            assertEquals(expected, received(session.run))
            assertEquals(before, read(port(restarted), session, "/api/v1/history"))

            // The same event under another receipt is one duplicate; the same receipt again adds nothing.
            KafkaBroker.send(topic, session.run, lines[0].body, "rcpt-7")
            caughtUp(topic, group)
            assertEquals(expected + "EV-1:duplicate:", received(session.run))
            KafkaBroker.send(topic, session.run, lines[0].body, "rcpt-7")
            caughtUp(topic, group)
            assertEquals(expected + "EV-1:duplicate:", received(session.run))
            val after = json.readValue(read(port(restarted), session, "/api/v1/history"), Map::class.java)
            val items = (after["items"] as List<*>).map { it as Map<*, *> }
            assertEquals(3, items.size)
            assertEquals(listOf("rejected", "rejected", "duplicate"), items.map { it["kind"] })
            assertEquals(listOf("EV-3", "EV-6", "EV-1"), items.map { it["eventId"] })
            val moved = (after["transitions"] as List<*>).map { (it as Map<*, *>)["correlationId"] }
            assertEquals(listOf("EV-1", "EV-2", "EV-4", "EV-5"), moved)
        } finally {
            restarted.close()
        }
    }

    /** The events of a day, as lines of a run. The same list goes over HTTP and over the topic. */
    private fun shift() = listOf(
        Line("rcpt-1", KafkaEvents.arrival("EV-1", "PAC-1", "10:00")),
        Line("rcpt-2", KafkaEvents.triage("EV-2", "PAC-1", "10:05")),
        Line("rcpt-3", KafkaEvents.arrival("EV-3", "PAC-2", "10:10")),
        Line("rcpt-4", KafkaEvents.triage("EV-4", "PAC-2", "10:12", 2)),
        Line("rcpt-5", KafkaEvents.discharge("EV-5", "PAC-2", "10:15")),
        Line("rcpt-6", KafkaEvents.arrival("EV-1", "PAC-1", "10:00")),
        Line("rcpt-7", KafkaEvents.arrival("EV-7", "PAC-3", "12:00")),
        Line("rcpt-8", KafkaEvents.triage("EV-8", "PAC-3", "11:30")),
        Line("rcpt-9", KafkaEvents.triage("EV-9", "PAC-3", "12:20", 4)),
        Line("rcpt-10", KafkaEvents.careStart("EV-10", "PAC-2", "12:30", "BOX-1")),
    )

    @Test
    fun scn003_theQueueTheAlertsTheReservationsAndTheRejectionsOfKafkaAreTheOnesOfHttp() {
        PostgresEventProcessorTest.Database.reset()
        val topic = KafkaBroker.topic()
        val group = KafkaBroker.group()
        val context = launch(topic, group)
        try {
            val port = port(context)
            val overHttp = open(port)
            val overKafka = open(port)

            shift().forEach { line ->
                assertEquals(200, write(port, overHttp, "/api/v1/events", line.receipt, line.body).statusCode())
                KafkaBroker.send(topic, overKafka.run, line.body, line.receipt)
            }
            caughtUp(topic, group)

            val rows = listOf(
                "EV-1:accepted:", "EV-2:accepted:", "EV-3:accepted:", "EV-4:accepted:", "EV-5:rejected:invalid_transition",
                "EV-1:duplicate:", "EV-7:accepted:", "EV-8:rejected:time_regression", "EV-9:accepted:", "EV-10:accepted:",
            )
            assertEquals(rows, received(overHttp.run))
            assertEquals(rows, received(overKafka.run))
            val alerts = read(port, overHttp, "/api/v1/alerts")
            assertTrue(json.readTree(alerts).get("items").size() > 0, "the day has alerts to compare")
            for (path in listOf("/api/v1/history", "/api/v1/queue", "/api/v1/alerts")) {
                assertEquals(neutral(read(port, overHttp, path), overHttp.run), neutral(read(port, overKafka, path), overKafka.run), path)
            }

            // The reservation: the same order for the same visit, and the box that Asignaciones gave it.
            val reserved = listOf(overHttp, overKafka).map { session ->
                val queue = json.readTree(read(port, session, "/api/v1/queue"))
                val visit = queue.get("nextEligibleVisitId").asString()
                val dispatch = write(
                    port, session, "/api/v1/dispatches", "dispatch-1",
                    json.writeValueAsString(linkedMapOf("expectedRunId" to session.run, "expectedRevision" to queue.get("revision").asInt())),
                )
                assertEquals(202, dispatch.statusCode())
                val operation = json.readTree(dispatch.body()).get("operationId").asString()
                val result = send(
                    request(port, "/internal/v1/operations/$operation/results").header("X-Service-Token", serviceKey)
                        .header("Content-Type", "application/json")
                        .POST(
                            HttpRequest.BodyPublishers.ofString(
                                json.writeValueAsString(
                                    linkedMapOf<String, Any?>(
                                        "runId" to session.run, "visitId" to visit, "status" to "reserved", "resolution" to "confirmed",
                                        "attempts" to 1, "box" to "BOX-02", "reservations" to 1, "resultVersion" to 2,
                                    ),
                                ),
                            ),
                        ),
                )
                assertEquals(204, result.statusCode())
                visit to neutral(read(port, session, "/api/v1/dispatches/$operation"), session.run)
            }
            assertEquals("EV-1", reserved[0].first)
            assertEquals(reserved[0], reserved[1])
            for (path in listOf("/api/v1/history", "/api/v1/queue", "/api/v1/alerts")) {
                assertEquals(neutral(read(port, overHttp, path), overHttp.run), neutral(read(port, overKafka, path), overKafka.run), path)
            }
        } finally {
            context.close()
        }
    }

    @Test
    fun scn004_turnsOfTwoRunsInterleavedInOneTopicKeepTheOrderOfEachRun() {
        PostgresEventProcessorTest.Database.reset()
        val topic = KafkaBroker.topic(partitions = 3)
        val group = KafkaBroker.group()
        val context = launch(topic, group)
        try {
            val port = port(context)
            val one = open(port)
            val two = open(port)
            val turns = listOf(
                one to Line("a-1", KafkaEvents.arrival("EV-1", "PAC-A", "10:00")),
                two to Line("b-1", KafkaEvents.arrival("EV-1", "PAC-B", "10:01")),
                one to Line("a-2", KafkaEvents.discharge("EV-2", "PAC-A", "10:05")),
                two to Line("b-2", KafkaEvents.triage("EV-2", "PAC-B", "10:06")),
                one to Line("a-3", KafkaEvents.triage("EV-3", "PAC-A", "10:07")),
                two to Line("b-3", KafkaEvents.discharge("EV-3", "PAC-B", "10:08")),
                // Business disorder: the triage comes before the arrival it follows.
                one to Line("a-4", KafkaEvents.triage("EV-4", "PAC-C", "10:10")),
                one to Line("a-5", KafkaEvents.arrival("EV-5", "PAC-C", "10:09")),
                one to Line("a-6", KafkaEvents.triage("EV-6", "PAC-C", "10:11")),
            )

            turns.forEach { (session, line) -> KafkaBroker.send(topic, session.run, line.body, line.receipt) }
            caughtUp(topic, group)

            assertEquals(
                listOf(
                    "EV-1:accepted:", "EV-2:rejected:invalid_transition", "EV-3:accepted:", "EV-4:rejected:invalid_transition",
                    "EV-5:accepted:", "EV-6:accepted:",
                ),
                received(one.run),
            )
            assertEquals(listOf("EV-1:accepted:", "EV-2:accepted:", "EV-3:rejected:invalid_transition"), received(two.run))
        } finally {
            context.close()
        }
    }

    @Test
    fun scn012_aMessageThatCannotBeReadIsSetAsideAndTheMessagesBehindItAreApplied() {
        PostgresEventProcessorTest.Database.reset()
        val topic = KafkaBroker.topic()
        val group = KafkaBroker.group()
        val context = launch(topic, group)
        try {
            val session = open(port(context))
            KafkaBroker.send(topic, session.run, "not json", "bad-1")
            KafkaBroker.send(topic, session.run, KafkaEvents.arrival("EV-9", "PAC-9", "10:00"), null)
            KafkaBroker.send(topic, "run-nobody-owns", KafkaEvents.arrival("EV-9", "PAC-9", "10:00"), "bad-3")
            KafkaBroker.send(topic, null, KafkaEvents.arrival("EV-9", "PAC-9", "10:00"), "bad-4")
            KafkaBroker.send(topic, session.run, KafkaEvents.arrival("EV-1", "PAC-1", "10:00"), "rcpt-1")

            caughtUp(topic, group)

            assertEquals(listOf("EV-1:accepted:"), received(session.run))
            assertEquals(5L, KafkaBroker.committed(topic, group).values.sum())
        } finally {
            context.close()
        }
    }

    @Test
    fun scn003_aMessageForASessionThatHttpWouldRefuseIsSetAsideAndTheOffsetMovesOn() {
        PostgresEventProcessorTest.Database.reset()
        val topic = KafkaBroker.topic()
        val group = KafkaBroker.group()
        val context = launch(topic, group)
        try {
            val port = port(context)
            val idle = open(port)
            val live = open(port)
            idleSince(idle.run, Duration.ofMinutes(61))
            // The same session, over HTTP, is one that nobody may act for any longer.
            assertEquals(401, send(request(port, "/api/v1/history").header("Cookie", idle.cookie).GET()).statusCode())

            KafkaBroker.send(topic, idle.run, KafkaEvents.arrival("EV-1", "PAC-1", "10:00"), "rcpt-1")
            KafkaBroker.send(topic, live.run, KafkaEvents.arrival("EV-1", "PAC-1", "10:00"), "rcpt-2")
            caughtUp(topic, group)

            assertEquals(emptyList<String>(), received(idle.run))
            assertEquals(listOf("EV-1:accepted:"), received(live.run))
            assertEquals(2L, KafkaBroker.committed(topic, group).values.sum())
        } finally {
            context.close()
        }
    }

    @Test
    fun scn003_aMessageSentCompressedWithGzipIsAppliedByAConsumerThatHasNeitherLz4NorSnappy() {
        PostgresEventProcessorTest.Database.reset()
        val topic = KafkaBroker.topic()
        val group = KafkaBroker.group()
        val context = launch(topic, group)
        try {
            val session = open(port(context))
            // The broker recompresses the batches it receives, so the consumer reads them as it reads uncompressed ones.
            KafkaBroker.send(topic, session.run, KafkaEvents.arrival("EV-1", "PAC-1", "10:00"), "rcpt-1", compression = "gzip")
            KafkaBroker.send(topic, session.run, KafkaEvents.triage("EV-2", "PAC-1", "10:05"), "rcpt-2", compression = "gzip")

            caughtUp(topic, group)

            assertEquals(listOf("EV-1:accepted:", "EV-2:accepted:"), received(session.run))
        } finally {
            context.close()
        }
    }

    @Test
    fun scn003_theBrokerStoresTheMessagesOfATopicUncompressedAsTheComposeOneDoes() {
        assertEquals("uncompressed", KafkaBroker.storedAs(KafkaBroker.topic()))
    }

    @Test
    fun scn003_theApplicationStartsAndStaysReadyWhileTheBrokerIsAway() {
        PostgresEventProcessorTest.Database.reset()
        val context = launch("urgency.events", "urgency-app", brokers = "127.0.0.1:1")
        try {
            val health = send(request(port(context), "/actuator/health").GET())
            assertEquals(200, health.statusCode())
            assertTrue(Regex("\"status\"\\s*:\\s*\"UP\"").containsMatchIn(health.body()))
            // A broker that is not there does not stop the events that come over HTTP.
            val session = open(port(context))
            assertEquals(200, write(port(context), session, "/api/v1/events", "rcpt-1", KafkaEvents.arrival("EV-1", "PAC-1", "10:00")).statusCode())
        } finally {
            context.close()
        }
    }

    private companion object {
        const val ORIGIN = "http://127.0.0.1:8080"
    }
}
