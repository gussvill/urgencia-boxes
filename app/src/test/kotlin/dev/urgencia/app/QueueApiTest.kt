package dev.urgencia.app

import java.time.Instant
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.support.StaticListableBeanFactory
import org.springframework.dao.DataAccessResourceFailureException
import org.springframework.http.MediaType
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.http.ResponseEntity
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.transaction.CannotCreateTransactionException
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.json.JsonMapper

/**
 * The checks of the queue, alert, advance and import routes, in the order the contract lists them. The guards of the
 * public boundary (origin, body size, session, token, quotas) run before the routes and are covered over real HTTP in
 * [QueueHttpTest]; here a route is called with the session its scope names. The evidence of a run is read through the
 * route of the session layer, which [QueueHttpTest] covers too.
 */
@Tag("queue")
@OptIn(RequiresOwnedRun::class)
class QueueApiTest {
    private val clock = EventScenariosTest.Ticking(Instant.parse("2026-12-17T12:00:00Z"))
    private val session = "b".repeat(64)
    private val storage = QueueScenariosTest.MemoryStorage().also { it.enroll(session, "run-api") }
    private val events = storage.events
    private val recorder = QueueRecorder(storage.records)
    private val processor = EventProcessor(events, clock, recorder)
    private val service = QueueService(events, recorder, clock)
    private val replay = ReplayService(processor, events, recorder, clock, storage.opening)
    private val json = JsonMapper()
    private val arrival = IncomingEvent("visit-1", "PAC-1", EventKind.ARRIVAL, Instant.parse("2026-12-16T13:00:00Z"), null, null)
    private val triage = IncomingEvent("triage-1", "PAC-1", EventKind.TRIAGE, Instant.parse("2026-12-16T13:00:00Z"), 3, null)

    private fun queueApi(scope: RunScope = RunScope { session }) = QueueApi(service, scope)

    private fun importApi(scope: RunScope = RunScope { session }) = ImportApi(replay, scope)

    private fun get(path: String) = MockHttpServletRequest("GET", path)

    private fun advance(body: String, type: String? = "application/json", vararg keys: String = arrayOf("key-1")): MockHttpServletRequest {
        val request = MockHttpServletRequest("POST", "/api/v1/clock/advance")
        if (type != null) request.contentType = type
        keys.forEach { request.addHeader("Idempotency-Key", it) }
        request.setContent(body.toByteArray())
        return request
    }

    private fun upload(body: ByteArray, type: String? = "application/x-ndjson", vararg keys: String = arrayOf("key-1")): MockHttpServletRequest {
        val request = MockHttpServletRequest("POST", "/api/v1/imports")
        if (type != null) request.contentType = type
        keys.forEach { request.addHeader("Idempotency-Key", it) }
        request.setContent(body)
        return request
    }

    /** A refusal of the route itself leaves as the failure the error advice of the API answers. */
    private fun assertFailure(status: Int, code: String, call: () -> Any?) {
        val failure = assertThrows(ApiFailure::class.java) { call() }
        assertEquals(status, failure.status)
        assertEquals(code, failure.code)
    }

    /** A refusal of the service is the answer of the route, with the code as its JSON body. */
    private fun assertReply(status: Int, code: String, response: ResponseEntity<*>) {
        assertEquals(status, response.statusCode.value())
        assertEquals(mapOf("code" to code), json.readValue(response.body as String, Map::class.java))
        assertEquals(MediaType.APPLICATION_JSON, response.headers.contentType)
    }

    @Test
    fun withoutASessionEveryRouteAnswersUnauthorizedAndTouchesNothing() {
        val queue = queueApi { null }
        val imports = importApi { null }

        assertFailure(401, "session_required") { queue.queue(get("/api/v1/queue")) }
        assertFailure(401, "session_required") { queue.alerts(get("/api/v1/alerts")) }
        assertFailure(401, "session_required") { queue.advance(advance("""{"seconds":60}""")) }
        assertFailure(401, "session_required") { imports.import(upload("{}".toByteArray())) }
        assertEquals(0, service.queueOfRun("run-api")["revision"])
    }

    @Test
    fun aSessionThatNoLongerExistsIsUnauthorizedOnEveryRoute() {
        val gone = "c".repeat(64)
        val queue = queueApi { gone }

        assertFailure(401, "session_required") { queue.queue(get("/api/v1/queue")) }
        assertFailure(401, "session_required") { queue.alerts(get("/api/v1/alerts")) }
        assertReply(401, "session_required", queue.advance(advance("""{"seconds":60}""")))
        assertReply(401, "session_required", importApi { gone }.import(upload(ReplayScenariosTest.syntheticDay())))
        assertEquals(0, service.queueOfRun("run-api")["revision"])
        assertEquals(listOf("run-api"), storage.runsOf(session))
    }

    @Test
    fun theQueueAndTheAlertsAreTheDocumentsOfTheRunOfTheSession() {
        processor.record(session, "k1", arrival)
        processor.record(session, "k2", triage)
        service.advance(session, "k3", 4000)

        val queue = queueApi().queue(get("/api/v1/queue"))
        val alerts = queueApi().alerts(get("/api/v1/alerts"))

        assertEquals(200, queue.statusCode.value())
        assertEquals(service.queue(session), queue.body)
        assertEquals(service.queueOfRun("run-api"), queue.body)
        assertEquals(200, alerts.statusCode.value())
        assertEquals(service.alerts(session), alerts.body)
        assertEquals(3, (alerts.body as Map<*, *>)["revision"])
        assertEquals(1, ((alerts.body as Map<*, *>)["items"] as List<*>).size)
    }

    @Test
    fun theQueueFollowsTheActiveRunOfTheSessionAndAReplayIsReadOnlyThere() {
        processor.record(session, "k1", arrival)
        assertEquals(202, importApi().import(upload(ReplayScenariosTest.syntheticDay())).statusCode.value())

        val queue = queueApi().queue(get("/api/v1/queue")).body as Map<*, *>

        assertEquals("replay", queue["mode"])
        assertEquals(1, service.queueOfRun("run-api")["revision"])
        assertReply(409, "replay_read_only", queueApi().advance(advance("""{"seconds":60}""", "application/json", "key-advance")))
    }

    @Test
    fun theAdvanceMovesTheClockAndAnswersItsNewTimeAndRevision() {
        val answer = queueApi().advance(advance("""{"seconds":3600}"""))

        assertEquals(200, answer.statusCode.value())
        assertEquals(MediaType.APPLICATION_JSON, answer.headers.contentType)
        assertEquals(mapOf("now" to "2026-12-16T01:00:00-03:00", "revision" to 1), json.readValue(answer.body, Map::class.java))
        assertEquals(answer.body, queueApi().advance(advance("""{"seconds":3600}""")).body)
        assertEquals(1, service.queueOfRun("run-api")["revision"])
    }

    @Test
    fun theAdvanceBodyMustBeJsonAndTheKeyOneToTwoHundredFiftySixCharacters() {
        for (type in listOf(null, "text/plain", "application/xml", "not a type", "application/jsonx")) {
            assertFailure(415, "unsupported_media_type") { queueApi().advance(advance("""{"seconds":60}""", type)) }
        }
        assertEquals(200, queueApi().advance(advance("""{"seconds":60}""", "application/json; charset=UTF-8")).statusCode.value())
        assertFailure(400, "idempotency_key_required") { queueApi().advance(advance("""{"seconds":60}""", "application/json", *emptyArray())) }
        assertFailure(400, "idempotency_key_required") { queueApi().advance(advance("""{"seconds":60}""", "application/json", "")) }
        assertFailure(400, "idempotency_key_required") { queueApi().advance(advance("""{"seconds":60}""", "application/json", "a", "b")) }
        assertFailure(400, "idempotency_key_required") { queueApi().advance(advance("""{"seconds":60}""", "application/json", "k".repeat(257))) }
        assertEquals(200, queueApi().advance(advance("""{"seconds":60}""", "application/json", "k".repeat(256))).statusCode.value())
    }

    @Test
    fun anAdvanceBodyThatIsNotOneJsonObjectIsMalformed() {
        val request = MockHttpServletRequest("POST", "/api/v1/clock/advance")
        request.contentType = "application/json"
        request.addHeader("Idempotency-Key", "key-1")
        request.setContent(byteArrayOf('{'.code.toByte(), 0xC3.toByte(), 0x28, '}'.code.toByte()))

        assertFailure(400, "malformed_body") { queueApi().advance(request) }
        for (body in listOf("", "{", "[]", "60", """{"seconds":60}{"seconds":60}""", """{"seconds":1,"seconds":2}""")) {
            assertFailure(400, "malformed_body") { queueApi().advance(advance(body)) }
        }
    }

    @Test
    fun theSecondsMustBeOneWholeNumberAndTheCodeTellsWhatWentWrong() {
        for (body in listOf("{}", """{"seconds":0}""", """{"seconds":-5}""", """{"seconds":1.5}""", """{"seconds":"60"}""", """{"seconds":null}""", """{"seconds":60,"extra":1}""", """{"seconds":1e2}""", """{"seconds":99999999999999999999}""")) {
            assertReply(422, "invalid_seconds", queueApi().advance(advance(body)))
        }
        assertReply(422, "clock_advance_exceeded", queueApi().advance(advance("""{"seconds":86401}""", "application/json", "key-big")))
        assertEquals(0, service.queueOfRun("run-api")["revision"])
        assertEquals(200, queueApi().advance(advance("""{"seconds":86400}""", "application/json", "key-day")).statusCode.value())
    }

    @Test
    fun whenTwoRulesAreBrokenTheFirstOneOfTheDocumentedOrderAnswers() {
        assertFailure(401, "session_required") { queueApi { null }.advance(advance("{", "text/plain", *emptyArray())) }
        assertFailure(415, "unsupported_media_type") { queueApi().advance(advance("{", "text/plain", *emptyArray())) }
        assertFailure(400, "idempotency_key_required") { queueApi().advance(advance("{", "application/json", *emptyArray())) }
        assertFailure(400, "malformed_body") { queueApi().advance(advance("{")) }
        assertReply(422, "invalid_seconds", queueApi().advance(advance("{}")))
    }

    @Test
    fun aStorageFailureIsAnsweredUnavailableByEveryRouteWithoutItsDetail() {
        val detail = "internal detail host=db.internal relation=queue"
        val scope = RunScope { session }

        for (cause in listOf(DataAccessResourceFailureException(detail), CannotCreateTransactionException(detail))) {
            val unavailable = object : EventStore by events {
                override fun <T> transaction(work: () -> T): T = throw cause
            }
            val broken = QueueService(unavailable, recorder, clock)
            val failing = ReplayService(EventProcessor(unavailable, clock, recorder), unavailable, recorder, clock, storage.opening)
            val mvc = MockMvcBuilders.standaloneSetup(QueueApi(broken, scope), ImportApi(failing, scope))
                .setControllerAdvice(ApiErrors()).build()
            val requests = listOf(
                MockMvcRequestBuilders.get("/api/v1/queue"),
                MockMvcRequestBuilders.get("/api/v1/alerts"),
                MockMvcRequestBuilders.post("/api/v1/clock/advance").contentType(MediaType.APPLICATION_JSON)
                    .header("Idempotency-Key", "key-1").content("""{"seconds":60}"""),
                MockMvcRequestBuilders.post("/api/v1/imports").contentType("application/x-ndjson")
                    .header("Idempotency-Key", "key-1")
                    .content("""{"event_id":"EV-1","paciente_id":"PAC-1","tipo":"llegada","fecha_hora":"2026-12-16T10:00"}"""),
            )
            for (request in requests) {
                val answer = mvc.perform(request).andReturn().response
                assertEquals(503, answer.status)
                assertEquals("""{"code":"storage_unavailable"}""", answer.contentAsString)
                assertTrue(answer.contentType?.startsWith(MediaType.APPLICATION_JSON_VALUE) == true)
                assertFalse(answer.contentAsString.contains("db.internal"))
            }
        }
    }

    @Test
    fun anImportMustBeNdjsonWithAKeyAndWithinTheSizeBeforeItIsRead() {
        val good = """{"event_id":"EV-1","paciente_id":"PAC-1","tipo":"llegada","fecha_hora":"2026-12-16T10:00"}""".toByteArray()

        for (type in listOf(null, "application/json", "text/plain", "application/x-ndjsonx")) {
            assertFailure(415, "unsupported_media_type") { importApi().import(upload(good, type)) }
        }
        assertFailure(400, "idempotency_key_required") { importApi().import(upload(good, "application/x-ndjson", *emptyArray())) }
        assertFailure(400, "idempotency_key_required") { importApi().import(upload(good, "application/x-ndjson", "a", "b")) }
        assertFailure(400, "idempotency_key_required") { importApi().import(upload(good, "application/x-ndjson", "")) }
        assertFailure(400, "idempotency_key_required") { importApi().import(upload(good, "application/x-ndjson", "k".repeat(257))) }
        assertReply(413, "payload_too_large", importApi().import(upload(ByteArray(2 * 1024 * 1024 + 1) { 'a'.code.toByte() })))
        assertReply(422, "invalid_import", importApi().import(upload("not json".toByteArray())))
        assertEquals(listOf("run-api"), storage.runsOf(session))
        assertEquals(0, service.queueOfRun("run-api")["revision"])
    }

    @Test
    fun anAcceptedImportAnswers202WithTheNewRunAndRepeatsItUnderTheSameKey() {
        val file = ReplayScenariosTest.syntheticDay()

        val answer = importApi().import(upload(file))
        val again = importApi().import(upload(file))

        assertEquals(202, answer.statusCode.value())
        assertEquals(MediaType.APPLICATION_JSON, answer.headers.contentType)
        val opened = json.readValue(answer.body, Map::class.java)["runId"] as String
        assertEquals(listOf("run-api", opened), storage.runsOf(session))
        assertEquals(answer.body, again.body)
        assertEquals(202, again.statusCode.value())
        assertEquals("replay", replay.of(opened)?.get("mode"))
        assertReply(409, "idempotency_conflict", importApi().import(upload(ReplayScenariosTest.busyDay())))
        assertEquals(listOf("run-api", opened), storage.runsOf(session))
    }

    @Test
    fun theQueueConfigurationUsesTheDatabaseOnlyWhenTheEventsAreInIt() {
        val configuration = QueueConfiguration()
        val none = StaticListableBeanFactory().getBeanProvider(JdbcQueueStore::class.java)

        assertTrue(configuration.queueRecorder(EventProcessorTest.MemoryStore(), none) === QueueRecorder.NONE)
        val client = JdbcClient.create(DriverManagerDataSource())
        val queueStore = StaticListableBeanFactory().also { it.addBean("store", JdbcQueueStore(client)) }
        val database = JdbcEventStore(client, TransactionTemplate())
        assertFalse(configuration.queueRecorder(database, queueStore.getBeanProvider(JdbcQueueStore::class.java)) === QueueRecorder.NONE)
    }
}
