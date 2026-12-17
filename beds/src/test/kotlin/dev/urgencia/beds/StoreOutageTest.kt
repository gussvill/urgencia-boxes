package dev.urgencia.beds

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import java.io.IOException
import java.io.UncheckedIOException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.mock.web.MockHttpServletRequest

/**
 * An outage of the store of a turn, seen from both route families: a 503 without details for the caller and one
 * warning for the operator that names the failure by its type only. Also the gate of the private routes before any
 * body is read: the media type, and a turn that this instance does not serve.
 */
class StoreOutageTest {
    private val failing = object : RunStore {
        override fun load(run: String): String? = throw UncheckedIOException(IOException("disk"))

        override fun save(run: String, state: String) = throw UncheckedIOException(IOException("disk"))
    }
    private val simulator = BedSimulator(failing, { }, BedSimulator.DEFAULT_SEED, true, 3, SimulationMode.NORMAL)
    private val availability = BedsAvailability("shared", "memory", "", "turn-a", "credential", simulator)
    private val controls = BedsInternalControls(availability, simulator)

    private fun headers(type: String? = MediaType.APPLICATION_JSON_VALUE) = HttpHeaders().apply {
        add("X-Service-Token", "credential")
        add("X-Run-Id", "turn-a")
        type?.let { add(HttpHeaders.CONTENT_TYPE, it) }
    }

    private fun body(json: String) = MockHttpServletRequest("POST", "/internal/v1/simulation").apply {
        setContent(json.toByteArray())
    }

    private fun <T> warnings(type: Class<*>, work: () -> T): Pair<T, List<ILoggingEvent>> {
        val logger = LoggerFactory.getLogger(type) as Logger
        val captured = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(captured)
        try {
            return work() to captured.list.toList()
        } finally {
            logger.detachAppender(captured)
        }
    }

    @Test
    fun thePublicRoutesReportAnOutageAndLogItsType() {
        val (status, statusLog) = warnings(BedsAvailability::class.java) { availability.status(headers()) }
        assertEquals(503, status.statusCode.value())
        val (assign, assignLog) = warnings(BedsAvailability::class.java) {
            availability.assign(headers(), """{"paciente_id":"P-1","clave":"K-1"}""")
        }
        assertEquals(503, assign.statusCode.value())
        for (log in listOf(statusLog, assignLog)) {
            val event = log.single()
            assertEquals(Level.WARN, event.level)
            assertEquals("The state of the turn cannot be read (UncheckedIOException)", event.formattedMessage)
        }
    }

    @Test
    fun thePrivateRoutesReportAnOutageAndLogItsType() {
        val (answer, log) = warnings(BedsInternalControls::class.java) {
            controls.simulate(headers(), body("""{"runId":"turn-a","mode":"normal"}"""))
        }
        assertEquals(503, answer.statusCode.value())
        assertEquals(mapOf("code" to "temporary_failure"), answer.body)
        val event = log.single()
        assertEquals(Level.WARN, event.level)
        assertEquals("The state of the turn cannot be read (UncheckedIOException)", event.formattedMessage)
    }

    @Test
    fun thePrivateRoutesRefuseAnotherMediaTypeBeforeReadingTheBody() {
        val answer = controls.simulate(headers(MediaType.TEXT_PLAIN_VALUE), body("""{"runId":"turn-a","mode":"normal"}"""))
        assertEquals(415, answer.statusCode.value())
        assertEquals(mapOf("code" to "unsupported_media_type"), answer.body)
    }

    @Test
    fun thePrivateRoutesRefuseACallerWithoutTheCredential() {
        val headers = HttpHeaders().apply { add(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE) }
        val answer = controls.simulate(headers, body("""{"runId":"turn-a","mode":"normal"}"""))
        assertEquals(403, answer.statusCode.value())
        assertEquals(mapOf("code" to "forbidden"), answer.body)
    }

    @Test
    fun thePrivateRoutesNeedTheTurnInTheBody() {
        val answer = controls.simulate(headers(), body("""{"mode":"normal"}"""))
        assertEquals(422, answer.statusCode.value())
        assertEquals(mapOf("code" to "invalid_request"), answer.body)
    }

    @Test
    fun thePrivateRoutesRefuseATurnThatIsNotServedHere() {
        val answer = controls.simulate(headers(), body("""{"runId":"turn-b","mode":"normal"}"""))
        assertEquals(403, answer.statusCode.value())
        assertEquals(mapOf("code" to "forbidden"), answer.body)
    }
}
