package dev.urgencia.app

import java.time.Clock
import java.time.Instant
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.support.StaticListableBeanFactory
import org.springframework.dao.DataAccessResourceFailureException
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.transaction.CannotCreateTransactionException

/** The checks of the event routes, in the order the contract lists them (E2). */
class EventsApiTest {
    private val processor = EventProcessor(EventProcessorTest.MemoryStore(), EventScenariosTest.Ticking(Instant.parse("2026-12-17T12:00:00Z")))
    private val arrival = """{"event_id":"EV-1","paciente_id":"PAC-1","tipo":"llegada","fecha_hora":"2026-12-16T10:00:00-03:00"}"""

    private fun api(scope: RunScope? = RunScope { "run-api" }): EventsApi {
        val beans = StaticListableBeanFactory()
        if (scope != null) beans.addBean("scope", scope)
        return EventsApi(processor, beans.getBeanProvider(RunScope::class.java))
    }

    private fun post(body: ByteArray, type: String? = "application/json", vararg keys: String = arrayOf("key-1")): MockHttpServletRequest {
        val request = MockHttpServletRequest("POST", "/api/v1/events")
        if (type != null) request.contentType = type
        keys.forEach { request.addHeader("Idempotency-Key", it) }
        request.setContent(body)
        return request
    }

    private fun post(body: String, type: String? = "application/json", vararg keys: String = arrayOf("key-1")) =
        post(body.toByteArray(), type, *keys)

    private fun assertFailure(status: Int, code: String, response: ResponseEntity<*>) {
        assertEquals(status, response.statusCode.value())
        assertEquals("""{"code":"$code"}""", response.body)
        assertEquals(MediaType.APPLICATION_JSON, response.headers.contentType)
    }

    @Test
    fun withoutARunBothRoutesAnswerUnauthorizedAndTouchNothing() {
        for (api in listOf(api(null), api { null })) {
            assertFailure(401, "session_required", api.record(post(arrival)))
            val history = api.history(MockHttpServletRequest("GET", "/api/v1/history"))
            assertEquals(401, history.statusCode.value())
            assertEquals(mapOf("code" to "session_required"), history.body)
        }
    }

    @Test
    fun theBodyMustBeJson() {
        for (type in listOf(null, "text/plain", "application/xml", "not a type", "application/jsonx")) {
            assertFailure(415, "unsupported_media_type", api().record(post(arrival, type)))
        }
        assertEquals(200, api().record(post(arrival, "application/json; charset=UTF-8")).statusCode.value())
    }

    @Test
    fun oneIdempotencyKeyOfOneToTwoHundredFiftySixCharactersIsRequired() {
        assertFailure(400, "idempotency_key_required", api().record(post(arrival, "application/json", *emptyArray())))
        assertFailure(400, "idempotency_key_required", api().record(post(arrival, "application/json", "")))
        assertFailure(400, "idempotency_key_required", api().record(post(arrival, "application/json", "a", "b")))
        assertFailure(400, "idempotency_key_required", api().record(post(arrival, "application/json", "k".repeat(257))))
        assertEquals(200, api().record(post(arrival, "application/json", "k".repeat(256))).statusCode.value())
    }

    @Test
    fun aBodyThatIsNotOneJsonObjectIsMalformed() {
        val badUtf8 = byteArrayOf('{'.code.toByte(), 0xC3.toByte(), 0x28, '}'.code.toByte())
        assertFailure(400, "malformed_body", api().record(post(badUtf8)))
        for (body in listOf("", "{", "[]", """{"event_id":"A","event_id":"B"}""", "$arrival $arrival")) {
            assertFailure(400, "malformed_body", api().record(post(body)))
        }
    }

    @Test
    fun aBodyOverSixteenKibibytesIsTooLarge() {
        val padded = arrival.dropLast(1) + ",\"p\":\"" + "x".repeat(16 * 1024) + "\"}"

        assertFailure(413, "payload_too_large", api().record(post(padded)))
        assertEquals(200, api().record(post(arrival)).statusCode.value())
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
        )
        for (body in bodies) {
            val response = api().record(post(body))
            assertFailure(422, "invalid_event", response)
            assertFalse(response.body!!.contains("secret-looking-value"))
        }

        assertEquals(0, api().history(MockHttpServletRequest("GET", "/api/v1/history")).body.let { (it as Map<*, *>)["revision"] })
    }

    @Test
    fun anAcceptedEventIsAnsweredAgainUnderTheSameKeyAndShownInTheHistory() {
        val first = api().record(post(arrival))
        val again = api().record(post(arrival))

        assertEquals(200, first.statusCode.value())
        assertEquals("""{"outcome":"accepted","reason":null}""", first.body)
        assertEquals(MediaType.APPLICATION_JSON, first.headers.contentType)
        assertEquals(first.body, again.body)
        val history = api().history(MockHttpServletRequest("GET", "/api/v1/history"))
        assertEquals(200, history.statusCode.value())
        val body = history.body as Map<*, *>
        assertEquals("run-api", body["runId"])
        assertEquals(1, (body["transitions"] as List<*>).size)
        assertEquals(1, body["revision"])
    }

    @Test
    fun aStorageFailureIsAnsweredUnavailableByBothRoutesWithoutItsDetail() {
        val detail = "password=hunter2 host=db.internal"
        val scopes = StaticListableBeanFactory().also { it.addBean("scope", RunScope { "run-api" }) }

        for (cause in listOf(DataAccessResourceFailureException(detail), CannotCreateTransactionException(detail))) {
            val unavailable = object : EventStore by EventProcessorTest.MemoryStore() {
                override fun <T> transaction(work: () -> T): T = throw cause
            }
            val api = EventsApi(EventProcessor(unavailable, Clock.systemUTC()), scopes.getBeanProvider(RunScope::class.java))
            val mvc = MockMvcBuilders.standaloneSetup(api).build()
            val requests = listOf(
                MockMvcRequestBuilders.post("/api/v1/events").contentType(MediaType.APPLICATION_JSON)
                    .header("Idempotency-Key", "key-1").content(arrival),
                MockMvcRequestBuilders.get("/api/v1/history"),
            )
            for (request in requests) {
                val answer = mvc.perform(request).andReturn().response
                assertEquals(503, answer.status)
                assertEquals("""{"code":"storage_unavailable"}""", answer.contentAsString)
                assertTrue(answer.contentType?.startsWith(MediaType.APPLICATION_JSON_VALUE) == true)
                assertFalse(answer.contentAsString.contains("hunter2"))
            }
        }
    }

    @Test
    fun whenTwoRulesAreBrokenTheFirstOneOfTheDocumentedOrderAnswers() {
        val garbage = "{"
        val tooLarge = "{".repeat(16 * 1024 + 1)

        assertFailure(401, "session_required", api(null).record(post(garbage, "text/plain", *emptyArray())))
        assertFailure(415, "unsupported_media_type", api().record(post(tooLarge, "text/plain", *emptyArray())))
        assertFailure(400, "idempotency_key_required", api().record(post(tooLarge, "application/json", *emptyArray())))
        assertFailure(413, "payload_too_large", api().record(post(tooLarge)))
        assertFailure(400, "malformed_body", api().record(post(garbage)))
        assertFailure(422, "invalid_event", api().record(post("""{"event_id":"EV-1"}""")))
    }
}
