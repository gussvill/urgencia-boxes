package dev.urgencia.app

import java.time.Instant
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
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

/** The checks of the queue, alert, advance, import and evidence routes, in the order the contract lists them. */
@Tag("queue")
class QueueApiTest {
    private val clock = EventScenariosTest.Ticking(Instant.parse("2026-12-17T12:00:00Z"))
    private val stores = QueueScenariosTest.MemoryQueueStore.pair()
    private val events = stores.first
    private val recorder = QueueRecorder(stores.second)
    private val processor = EventProcessor(events, clock, recorder)
    private val service = QueueService(events, recorder, clock)
    private val replay = ReplayService(processor, events, recorder, clock)
    private val json = JsonMapper()
    private val arrival = IncomingEvent("visit-1", "PAC-1", EventKind.ARRIVAL, Instant.parse("2026-12-16T13:00:00Z"), null, null)
    private val triage = IncomingEvent("triage-1", "PAC-1", EventKind.TRIAGE, Instant.parse("2026-12-16T13:00:00Z"), 3, null)

    private fun beans(scope: RunScope?, opening: RunOpening?) = StaticListableBeanFactory().also {
        if (scope != null) it.addBean("scope", scope)
        if (opening != null) it.addBean("opening", opening)
    }

    private fun queueApi(scope: RunScope? = RunScope { "run-api" }) =
        QueueApi(service, beans(scope, null).getBeanProvider(RunScope::class.java))

    private fun importApi(scope: RunScope? = RunScope { "run-api" }, opening: RunOpening? = RunOpening { "run-imported" }) =
        ImportApi(replay, beans(scope, opening).getBeanProvider(RunScope::class.java), beans(scope, opening).getBeanProvider(RunOpening::class.java))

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

    private fun assertFailure(status: Int, code: String, response: ResponseEntity<*>) {
        assertEquals(status, response.statusCode.value())
        val body = response.body
        assertEquals(mapOf("code" to code), if (body is String) json.readValue(body, Map::class.java) else body)
        assertEquals(MediaType.APPLICATION_JSON, response.headers.contentType)
    }

    @Test
    fun withoutARunEveryRouteAnswersUnauthorizedAndTouchesNothing() {
        for (scope in listOf(null, RunScope { null })) {
            val queue = queueApi(scope)
            assertFailure(401, "session_required", queue.queue(get("/api/v1/queue")))
            assertFailure(401, "session_required", queue.alerts(get("/api/v1/alerts")))
            assertFailure(401, "session_required", queue.advance(advance("""{"seconds":60}""")))
            val imports = importApi(scope)
            assertFailure(401, "session_required", imports.import(upload("{}".toByteArray())))
            assertFailure(401, "session_required", imports.evidence("run-api", get("/api/v1/runs/run-api/evidence")))
        }
        assertEquals(0, service.queue("run-api")["revision"])
    }

    @Test
    fun theQueueAndTheAlertsAreTheDocumentsOfTheRunOfTheSession() {
        processor.record("run-api", "k1", arrival)
        processor.record("run-api", "k2", triage)
        service.advance("run-api", "k3", 4000)

        val queue = queueApi().queue(get("/api/v1/queue"))
        val alerts = queueApi().alerts(get("/api/v1/alerts"))

        assertEquals(200, queue.statusCode.value())
        assertEquals(service.queue("run-api"), queue.body)
        assertEquals(200, alerts.statusCode.value())
        assertEquals(service.alerts("run-api"), alerts.body)
        assertEquals(3, (alerts.body as Map<*, *>)["revision"])
        assertEquals(1, ((alerts.body as Map<*, *>)["items"] as List<*>).size)
        assertEquals(service.queue("run-api"), queueApi { "run-api" }.queue(get("/api/v1/queue")).body)
    }

    @Test
    fun theAdvanceMovesTheClockAndAnswersItsNewTimeAndRevision() {
        val answer = queueApi().advance(advance("""{"seconds":3600}"""))

        assertEquals(200, answer.statusCode.value())
        assertEquals(MediaType.APPLICATION_JSON, answer.headers.contentType)
        assertEquals(mapOf("now" to "2026-12-16T01:00:00-03:00", "revision" to 1), json.readValue(answer.body, Map::class.java))
        assertEquals(answer.body, queueApi().advance(advance("""{"seconds":3600}""")).body)
        assertEquals(1, service.queue("run-api")["revision"])
    }

    @Test
    fun theAdvanceBodyMustBeJsonAndTheKeyOneToTwoHundredFiftySixCharacters() {
        for (type in listOf(null, "text/plain", "application/xml", "not a type", "application/jsonx")) {
            assertFailure(415, "unsupported_media_type", queueApi().advance(advance("""{"seconds":60}""", type)))
        }
        assertEquals(200, queueApi().advance(advance("""{"seconds":60}""", "application/json; charset=UTF-8")).statusCode.value())
        assertFailure(400, "idempotency_key_required", queueApi().advance(advance("""{"seconds":60}""", "application/json", *emptyArray())))
        assertFailure(400, "idempotency_key_required", queueApi().advance(advance("""{"seconds":60}""", "application/json", "")))
        assertFailure(400, "idempotency_key_required", queueApi().advance(advance("""{"seconds":60}""", "application/json", "a", "b")))
        assertFailure(400, "idempotency_key_required", queueApi().advance(advance("""{"seconds":60}""", "application/json", "k".repeat(257))))
        assertEquals(200, queueApi().advance(advance("""{"seconds":60}""", "application/json", "k".repeat(256))).statusCode.value())
    }

    @Test
    fun anAdvanceBodyThatIsNotOneJsonObjectIsMalformedAndAHugeOneIsRefused() {
        val request = MockHttpServletRequest("POST", "/api/v1/clock/advance")
        request.contentType = "application/json"
        request.addHeader("Idempotency-Key", "key-1")
        request.setContent(byteArrayOf('{'.code.toByte(), 0xC3.toByte(), 0x28, '}'.code.toByte()))

        assertFailure(400, "malformed_body", queueApi().advance(request))
        for (body in listOf("", "{", "[]", "60", """{"seconds":60}{"seconds":60}""", """{"seconds":1,"seconds":2}""")) {
            assertFailure(400, "malformed_body", queueApi().advance(advance(body)))
        }
        assertFailure(413, "payload_too_large", queueApi().advance(advance("{" + " ".repeat(16 * 1024))))
    }

    @Test
    fun theSecondsMustBeOneWholeNumberAndTheCodeTellsWhatWentWrong() {
        for (body in listOf("{}", """{"seconds":0}""", """{"seconds":-5}""", """{"seconds":1.5}""", """{"seconds":"60"}""", """{"seconds":null}""", """{"seconds":60,"extra":1}""", """{"seconds":1e2}""", """{"seconds":99999999999999999999}""")) {
            assertFailure(422, "invalid_seconds", queueApi().advance(advance(body)))
        }
        assertFailure(422, "clock_advance_exceeded", queueApi().advance(advance("""{"seconds":86401}""", "application/json", "key-big")))
        assertEquals(0, service.queue("run-api")["revision"])
        assertEquals(200, queueApi().advance(advance("""{"seconds":86400}""", "application/json", "key-day")).statusCode.value())
    }

    @Test
    fun whenTwoRulesAreBrokenTheFirstOneOfTheDocumentedOrderAnswers() {
        assertFailure(401, "session_required", queueApi(null).advance(advance("{", "text/plain", *emptyArray())))
        assertFailure(415, "unsupported_media_type", queueApi().advance(advance("{", "text/plain", *emptyArray())))
        assertFailure(400, "idempotency_key_required", queueApi().advance(advance("{", "application/json", *emptyArray())))
        assertFailure(400, "malformed_body", queueApi().advance(advance("{")))
        assertFailure(422, "invalid_seconds", queueApi().advance(advance("{}")))
    }

    @Test
    fun aStorageFailureIsAnsweredUnavailableByEveryRouteWithoutItsDetail() {
        val detail = "password=hunter2 host=db.internal"
        val scopes = StaticListableBeanFactory().also {
            it.addBean("scope", RunScope { "run-api" })
            it.addBean("opening", RunOpening { "run-imported" })
        }

        for (cause in listOf(DataAccessResourceFailureException(detail), CannotCreateTransactionException(detail))) {
            val unavailable = object : EventStore by EventProcessorTest.MemoryStore() {
                override fun <T> transaction(work: () -> T): T = throw cause
            }
            val broken = QueueService(unavailable, recorder, clock)
            val failing = ReplayService(EventProcessor(unavailable, clock, recorder), unavailable, recorder, clock)
            val mvc = MockMvcBuilders.standaloneSetup(
                QueueApi(broken, scopes.getBeanProvider(RunScope::class.java)),
                ImportApi(failing, scopes.getBeanProvider(RunScope::class.java), scopes.getBeanProvider(RunOpening::class.java)),
            ).build()
            val requests = listOf(
                MockMvcRequestBuilders.get("/api/v1/queue"),
                MockMvcRequestBuilders.get("/api/v1/alerts"),
                MockMvcRequestBuilders.post("/api/v1/clock/advance").contentType(MediaType.APPLICATION_JSON)
                    .header("Idempotency-Key", "key-1").content("""{"seconds":60}"""),
                MockMvcRequestBuilders.post("/api/v1/imports").contentType("application/x-ndjson")
                    .header("Idempotency-Key", "key-1")
                    .content("""{"event_id":"EV-1","paciente_id":"PAC-1","tipo":"llegada","fecha_hora":"2026-12-16T10:00"}"""),
                MockMvcRequestBuilders.get("/api/v1/runs/run-api/evidence"),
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
    fun anImportMustBeNdjsonWithAKeyAndWithinTheSizeBeforeItIsRead() {
        val good = """{"event_id":"EV-1","paciente_id":"PAC-1","tipo":"llegada","fecha_hora":"2026-12-16T10:00"}""".toByteArray()

        for (type in listOf(null, "application/json", "text/plain", "application/x-ndjsonx")) {
            assertFailure(415, "unsupported_media_type", importApi().import(upload(good, type)))
        }
        assertFailure(400, "idempotency_key_required", importApi().import(upload(good, "application/x-ndjson", *emptyArray())))
        assertFailure(400, "idempotency_key_required", importApi().import(upload(good, "application/x-ndjson", "a", "b")))
        assertFailure(413, "payload_too_large", importApi().import(upload(ByteArray(2 * 1024 * 1024 + 1) { 'a'.code.toByte() })))
        assertFailure(422, "invalid_import", importApi().import(upload("not json".toByteArray())))
        assertEquals(0, service.queue("run-imported")["revision"])
    }

    @Test
    fun anAcceptedImportAnswers202WithTheNewRunAndTheEvidenceIsReadFromThatRun() {
        val file = ReplayScenariosTest.syntheticDay()
        var active = "run-api"
        val api = importApi({ active }, { "run-imported" })

        val answer = api.import(upload(file))

        assertEquals(202, answer.statusCode.value())
        assertEquals(MediaType.APPLICATION_JSON, answer.headers.contentType)
        assertEquals(mapOf("runId" to "run-imported"), json.readValue(answer.body, Map::class.java))
        assertFailure(404, "evidence_not_found", api.evidence("run-imported", get("/api/v1/runs/run-imported/evidence")))
        active = "run-imported"
        val evidence = api.evidence("run-imported", get("/api/v1/runs/run-imported/evidence"))
        assertEquals(200, evidence.statusCode.value())
        assertEquals(MediaType.APPLICATION_JSON, evidence.headers.contentType)
        assertEquals("replay", json.readValue(evidence.body, Map::class.java)["mode"])
        assertFailure(404, "evidence_not_found", api.evidence("run-api", get("/api/v1/runs/run-api/evidence")))
        assertFailure(404, "evidence_not_found", api.evidence("bad id", get("/api/v1/runs/bad%20id/evidence")))
    }

    @Test
    fun anImportWithoutASessionToOpenARunAnswersUnauthorizedBeforeAnyRunChanges() {
        val answer = importApi(opening = RunOpening { null }).import(upload(ReplayScenariosTest.syntheticDay()))

        assertFailure(401, "session_required", answer)
        assertEquals(0, service.queue("run-imported")["revision"])
        assertFailure(401, "session_required", importApi(opening = null).import(upload(ReplayScenariosTest.syntheticDay())))
    }

    @Test
    fun anImportOverARunThatAlreadyHasEventsAnswers409() {
        processor.record("run-imported", "k1", arrival)

        assertFailure(409, "run_not_empty", importApi().import(upload(ReplayScenariosTest.syntheticDay())))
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
