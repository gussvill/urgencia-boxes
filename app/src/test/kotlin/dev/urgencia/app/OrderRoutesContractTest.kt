package dev.urgencia.app

import java.io.File
import java.time.Instant
import java.util.UUID
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.springframework.dao.DataAccessResourceFailureException
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.test.web.servlet.setup.StandaloneMockMvcBuilder
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.servlet.HandlerMapping
import org.yaml.snakeyaml.LoaderOptions
import org.yaml.snakeyaml.Yaml
import org.yaml.snakeyaml.constructor.SafeConstructor
import tools.jackson.databind.json.JsonMapper

/**
 * The routes of the orders answer only what the contract of Urgencia (`contracts/urgencia.openapi.yaml`) declares for
 * them, with the documents it declares. Each route is driven into each of its answers. The private routes, behind the
 * credential filter, answer exactly what the contract declares; the public ones answer part of it, because the guards
 * of the public boundary give the rest before a route runs (`PublicErrorContractTest` covers those).
 */
class OrderRoutesContractTest {
    private val clock = EventScenariosTest.Ticking(Instant.parse("2026-12-17T12:00:00Z"))
    private val events = EventProcessorTest.MemoryStore()
    private val orders = MemoryOrderStore()
    private val recorder = QueueRecorder(QueueScenariosTest.MemoryQueueStore(), orders)
    private val processor = EventProcessor(events, clock, recorder)
    private val assignments = OrderScenariosTest.FakeAssignments()
    private val enrolled = "a".repeat(64)
    private var session: String? = enrolled.also { events.directory.add(it, "run-api") }
    private val credential = UUID.randomUUID().toString()
    private val json = JsonMapper()

    /** The statuses that each operation of the contract declares, by method and path. */
    private val declared: Map<String, Set<Int>> = run {
        val file = File(System.getProperty("publicContracts"), "urgencia.openapi.yaml")
        val document = Yaml(SafeConstructor(LoaderOptions().apply { isAllowDuplicateKeys = false })).load<Map<String, Any>>(file.readText())
        (document["paths"] as Map<*, *>).flatMap { (path, methods) ->
            (methods as Map<*, *>).filterKeys { it == "get" || it == "post" }.map { (method, operation) ->
                val responses = (operation as Map<*, *>)["responses"] as Map<*, *>
                "${method.toString().uppercase()} $path" to responses.keys.map { it.toString().toInt() }.toSet()
            }
        }.toMap()
    }

    /** What each route answered here, by the name the contract gives it. */
    private val answered = HashMap<String, MutableSet<Int>>()

    private fun routes(service: OrderService): MockMvc =
        MockMvcBuilders.standaloneSetup(OrdersApi(service, RunScope { session }), OperationsApi(service)).setControllerAdvice(ApiErrors())
            .addFilter<StandaloneMockMvcBuilder>(ServiceCredentialFilter(credential), "/internal/*").build()

    private val mvc = routes(OrderService(events, recorder, orders, assignments, clock))

    /**
     * Sends [request] to the operation that the contract calls [route], keeps the status it answered and checks the
     * document of a declared status against its schema.
     */
    private fun answer(route: String, request: MockHttpServletRequestBuilder, at: MockMvc = mvc, token: String? = credential): MockHttpServletResponse {
        val (method, path) = route.split(' ')
        if (path.startsWith("/internal/")) token?.let { request.header("X-Service-Token", it) }
        val result = at.perform(request).andReturn()
        result.request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE)?.let {
            assertEquals(route, "${result.request.method} $it", "the route that answered")
        }
        val status = result.response.status
        answered.getOrPut(route) { HashSet() } += status
        val text = result.response.contentAsString
        if (status in declared[route].orEmpty() && text.isNotEmpty()) {
            assertNull(ContractSchema.fault(method.lowercase(), path, status, json.readValue(text, Any::class.java)), "$route $status $text")
        }
        return result.response
    }

    private fun call(route: String, request: MockHttpServletRequestBuilder, at: MockMvc = mvc, token: String? = credential): Int =
        answer(route, request, at, token).status

    private fun post(path: String, body: String, type: String? = "application/json", key: String? = UUID.randomUUID().toString()) =
        MockMvcRequestBuilders.post(path).content(body).also { request ->
            type?.let { request.header("Content-Type", it) }
            key?.let { request.header("Idempotency-Key", it) }
        }

    private fun waiting() {
        val at = Instant.parse("2026-12-16T13:00:00Z")
        processor.record(enrolled, "k1", IncomingEvent("visit-1", "PAC-1", EventKind.ARRIVAL, at, null, null))
        processor.record(enrolled, "k2", IncomingEvent("triage-1", "PAC-1", EventKind.TRIAGE, at, 3, null))
    }

    private fun result(box: String): String = json.writeValueAsString(
        linkedMapOf<String, Any?>("runId" to "run-api", "visitId" to "visit-1") + OrderScenariosTest.state("reserved", "confirmed", 2, 3, box),
    )

    private fun eligibility(operationId: String, query: String = "?runId=run-api") =
        MockMvcRequestBuilders.get("/internal/v1/operations/$operationId/eligibility$query")

    private fun results(operationId: String, body: String, type: String? = "application/json") =
        post("/internal/v1/operations/$operationId/results", body, type, null)

    @Test
    fun theContractNamesEveryRouteOfTheOrders() {
        val served = listOf(OrdersApi::class.java, OperationsApi::class.java).flatMap { api ->
            val base = api.getAnnotation(RequestMapping::class.java).value.single()
            api.declaredMethods.flatMap { method ->
                method.getAnnotation(GetMapping::class.java)?.value.orEmpty().map { "GET $base$it" } +
                    method.getAnnotation(PostMapping::class.java)?.value.orEmpty().map { "POST $base$it" }
            }
        }.toSet()
        assertEquals(setOf(DISPATCH, ORDER, CONTROL, SIMULATION, ELIGIBILITY, RESULTS), served)
        assertEquals(served, served.filter { it in declared }.toSet(), "the routes the contract does not name")
    }

    @Test
    fun everyRouteOfTheOrdersAnswersWhatItsContractDeclares() {
        // What every public write refuses before it acts, in the order of the contract.
        val writes = mapOf(DISPATCH to "/api/v1/dispatches", CONTROL to "/api/v1/control", SIMULATION to "/api/v1/simulation")
        for ((route, path) in writes) {
            assertEquals(415, call(route, post(path, "{}", "text/plain")), route)
            assertEquals(400, call(route, post(path, "{}", key = null)), route)
            assertEquals(413, call(route, post(path, "{" + " ".repeat(16 * 1024))), route)
            assertEquals(400, call(route, post(path, "{")), route)
            assertEquals(422, call(route, post(path, "{}")), route)
        }

        waiting()
        val dispatched = answer(DISPATCH, post("/api/v1/dispatches", "{\"expectedRunId\":\"run-api\",\"expectedRevision\":2}"))
        assertEquals(202, dispatched.status)
        val operation = json.readValue(dispatched.contentAsString, Map::class.java)["operationId"] as String
        val stale = post("/api/v1/dispatches", "{\"expectedRunId\":\"run-api\",\"expectedRevision\":1}")
        assertEquals(409, call(DISPATCH, stale), "a tab that did not see the last revision")
        assertEquals(200, call(ORDER, MockMvcRequestBuilders.get("/api/v1/dispatches/$operation")))
        assertEquals(404, call(ORDER, MockMvcRequestBuilders.get("/api/v1/dispatches/op-9")))
        assertEquals(200, call(CONTROL, post("/api/v1/control", "{\"action\":\"pause\"}")))
        assertEquals(409, call(CONTROL, post("/api/v1/control", "{\"action\":\"reauthorize\",\"operationId\":\"$operation\",\"closureId\":\"fence-1\"}")))
        assertEquals(200, call(SIMULATION, post("/api/v1/simulation", "{\"mode\":\"lost_reply\"}")))
        assertEquals(409, call(SIMULATION, post("/api/v1/simulation", "{\"mode\":\"sealed_absent\",\"operationId\":\"$operation\"}")))

        assertEquals(403, call(ELIGIBILITY, eligibility(operation), token = null))
        assertEquals(200, call(ELIGIBILITY, eligibility(operation)))
        assertEquals(400, call(ELIGIBILITY, eligibility(operation, "")))
        assertEquals(404, call(ELIGIBILITY, eligibility("op-9")))
        assertEquals(403, call(RESULTS, results(operation, result("BOX-01")), token = null))
        assertEquals(204, call(RESULTS, results(operation, result("BOX-01"))))
        assertEquals(409, call(RESULTS, results(operation, result("BOX-02"))), "a second box for the same order")
        assertEquals(404, call(RESULTS, results("op-9", result("BOX-01"))))
        assertEquals(415, call(RESULTS, results(operation, "{", "text/plain")))
        assertEquals(413, call(RESULTS, results(operation, "{" + " ".repeat(16 * 1024))))
        assertEquals(400, call(RESULTS, results(operation, "{")))
        assertEquals(422, call(RESULTS, results(operation, "{}")))

        session = null
        for ((route, path) in writes) assertEquals(401, call(route, post(path, "{}")), route)
        assertEquals(401, call(ORDER, MockMvcRequestBuilders.get("/api/v1/dispatches/$operation")))
        session = enrolled

        val unavailable = object : EventStore by events {
            override fun <T> transaction(work: () -> T): T = throw DataAccessResourceFailureException("detail-of-the-database")
        }
        val broken = routes(OrderService(unavailable, recorder, orders, assignments, clock))
        assertEquals(503, call(DISPATCH, post("/api/v1/dispatches", "{\"expectedRunId\":\"run-api\",\"expectedRevision\":4}"), broken))
        assertEquals(503, call(ORDER, MockMvcRequestBuilders.get("/api/v1/dispatches/$operation"), broken))
        assertEquals(503, call(CONTROL, post("/api/v1/control", "{\"action\":\"resume\"}"), broken))
        assertEquals(503, call(SIMULATION, post("/api/v1/simulation", "{\"mode\":\"normal\"}"), broken))
        assertEquals(503, call(ELIGIBILITY, eligibility(operation), broken))
        assertEquals(503, call(RESULTS, results(operation, result("BOX-01")), broken))

        val publicAnswers = setOf(400, 401, 409, 413, 415, 422, 503)
        assertEquals(
            mapOf(
                DISPATCH to publicAnswers + 202, ORDER to setOf(200, 401, 404, 503), CONTROL to publicAnswers + 200,
                SIMULATION to publicAnswers + 200, ELIGIBILITY to setOf(200, 400, 403, 404, 503),
                RESULTS to setOf(204, 400, 403, 404, 409, 413, 415, 422, 503),
            ),
            answered,
            "the answers this test reaches",
        )
        val undeclared = answered.mapValues { (route, statuses) -> statuses - declared[route].orEmpty() }.filterValues { it.isNotEmpty() }
        assertEquals(emptyMap<String, Set<Int>>(), undeclared, "what a route answers and its contract does not declare")
        for (route in listOf(ELIGIBILITY, RESULTS)) assertEquals(declared[route], answered[route], "$route declares what it never answers")
    }

    private companion object {
        const val DISPATCH = "POST /api/v1/dispatches"
        const val ORDER = "GET /api/v1/dispatches/{operationId}"
        const val CONTROL = "POST /api/v1/control"
        const val SIMULATION = "POST /api/v1/simulation"
        const val ELIGIBILITY = "GET /internal/v1/operations/{operationId}/eligibility"
        const val RESULTS = "POST /internal/v1/operations/{operationId}/results"
    }
}
