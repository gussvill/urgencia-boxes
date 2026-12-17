package dev.urgencia.app

import java.time.Instant
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.mock.web.MockHttpServletRequest

/**
 * The checks of the event routes, in the order the contract lists them (E2). The guards of the public boundary
 * (origin, body size, session, token, quotas) run before the routes and are covered with the real boundary in
 * [EventsHttpTest]; here a route is called with the session its scope names.
 */
class EventsApiTest {
    private val session = "b".repeat(64)
    private val store = EventProcessorTest.MemoryStore().also { it.directory.add(session, "run-api") }
    private val processor = EventProcessor(store, EventScenariosTest.Ticking(Instant.parse("2026-12-17T12:00:00Z")))
    private val arrival = """{"event_id":"EV-1","paciente_id":"PAC-1","tipo":"llegada","fecha_hora":"2026-12-16T10:00:00-03:00"}"""

    private fun api(scope: RunScope = RunScope { session }) = EventsApi(processor, scope)

    private fun post(body: ByteArray, type: String? = "application/json", vararg keys: String = arrayOf("key-1")): MockHttpServletRequest {
        val request = MockHttpServletRequest("POST", "/api/v1/events")
        if (type != null) request.contentType = type
        keys.forEach { request.addHeader("Idempotency-Key", it) }
        request.setContent(body)
        return request
    }

    private fun post(body: String, type: String? = "application/json", vararg keys: String = arrayOf("key-1")) =
        post(body.toByteArray(), type, *keys)

    /** A refusal of the route leaves as the failure the error advice of the API answers. */
    private fun assertFailure(status: Int, code: String, call: () -> Any?): ApiFailure {
        val failure = assertThrows(ApiFailure::class.java) { call() }
        assertEquals(status, failure.status)
        assertEquals(code, failure.code)
        return failure
    }

    private fun history(api: EventsApi = api()): ResponseEntity<Map<String, Any?>> =
        api.history(MockHttpServletRequest("GET", "/api/v1/history"))

    @Test
    fun withoutASessionBothRoutesAnswerUnauthorizedAndTouchNothing() {
        val api = api { null }

        assertFailure(401, "session_required") { api.record(post(arrival)) }
        assertFailure(401, "session_required") { history(api) }
        assertEquals(0, history().body!!["revision"])
    }

    @Test
    fun aSessionThatNoLongerExistsIsUnauthorizedOnBothRoutes() {
        val gone = api { "c".repeat(64) }

        val reply = gone.record(post(arrival))

        assertEquals(401, reply.statusCode.value())
        assertEquals("""{"code":"session_required"}""", reply.body)
        assertFailure(401, "session_required") { history(gone) }
        assertEquals(0, history().body!!["revision"])
    }

    @Test
    fun theBodyMustBeJson() {
        for (type in listOf(null, "text/plain", "application/xml", "not a type", "application/jsonx")) {
            assertFailure(415, "unsupported_media_type") { api().record(post(arrival, type)) }
        }
        assertEquals(200, api().record(post(arrival, "application/json; charset=UTF-8")).statusCode.value())
    }

    @Test
    fun oneIdempotencyKeyOfOneToTwoHundredFiftySixCharactersIsRequired() {
        assertFailure(400, "idempotency_key_required") { api().record(post(arrival, "application/json", *emptyArray())) }
        assertFailure(400, "idempotency_key_required") { api().record(post(arrival, "application/json", "")) }
        assertFailure(400, "idempotency_key_required") { api().record(post(arrival, "application/json", "a", "b")) }
        assertFailure(400, "idempotency_key_required") { api().record(post(arrival, "application/json", "k".repeat(257))) }
        assertEquals(200, api().record(post(arrival, "application/json", "k".repeat(256))).statusCode.value())
    }

    @Test
    fun aBodyThatIsNotOneJsonObjectIsMalformed() {
        val badUtf8 = byteArrayOf('{'.code.toByte(), 0xC3.toByte(), 0x28, '}'.code.toByte())
        assertFailure(400, "malformed_body") { api().record(post(badUtf8)) }
        for (body in listOf("", "{", "[]", """{"event_id":"A","event_id":"B"}""", "$arrival $arrival")) {
            assertFailure(400, "malformed_body") { api().record(post(body)) }
        }
    }

    @Test
    fun anEventOutsideTheSchemaIsRefusedWithoutEffectAndWithoutEchoingIt() {
        val triage = """{"event_id":"EV-2","paciente_id":"PAC-1","tipo":"triage","fecha_hora":"2026-12-16T10:05:00-03:00","categoria":%s}"""
        val bodies = listOf(
            triage.format("0"),
            triage.format("6"),
            """{"event_id":"EV-3","paciente_id":"PAC-1","tipo":"inicio_atencion","fecha_hora":"2026-12-16T10:10:00-03:00"}""",
            arrival.dropLast(1) + ",\"extra\":\"secret-looking-value\"}",
            arrival.replace("-03:00", ""),
            // The history writes years from 0001 to 9999 only, so these two dates are not events of this API.
            arrival.replace("2026-12-16T10:00:00-03:00", "0000-01-01T00:00:00+18:00"),
            arrival.replace("2026-12-16T10:00:00-03:00", "9999-12-31T23:59:59-18:00"),
        )
        for (body in bodies) {
            val failure = assertFailure(422, "invalid_event") { api().record(post(body)) }
            assertFalse(failure.message.orEmpty().contains("secret-looking-value"))
        }

        assertEquals(0, history().body!!["revision"])
    }

    @Test
    fun anAcceptedEventIsAnsweredAgainUnderTheSameKeyAndShownInTheHistory() {
        val first = api().record(post(arrival))
        val again = api().record(post(arrival))

        assertEquals(200, first.statusCode.value())
        assertEquals("""{"outcome":"accepted","reason":null}""", first.body)
        assertEquals(MediaType.APPLICATION_JSON, first.headers.contentType)
        assertEquals(first.body, again.body)
        val history = history()
        assertEquals(200, history.statusCode.value())
        val body = history.body as Map<*, *>
        assertEquals("run-api", body["runId"])
        assertEquals(1, (body["transitions"] as List<*>).size)
        assertEquals(1, body["revision"])
    }

    @Test
    fun whenTwoRulesAreBrokenTheFirstOneOfTheDocumentedOrderAnswers() {
        val garbage = "{"

        assertFailure(401, "session_required") { api { null }.record(post(garbage, "text/plain", *emptyArray())) }
        assertFailure(415, "unsupported_media_type") { api().record(post(garbage, "text/plain", *emptyArray())) }
        assertFailure(400, "idempotency_key_required") { api().record(post(garbage, "application/json", *emptyArray())) }
        assertFailure(400, "malformed_body") { api().record(post(garbage)) }
        assertFailure(422, "invalid_event") { api().record(post("""{"event_id":"EV-1"}""")) }
    }
}
