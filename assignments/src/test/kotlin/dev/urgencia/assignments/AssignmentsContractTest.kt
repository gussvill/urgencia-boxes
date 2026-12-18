package dev.urgencia.assignments

import java.nio.file.Path
import java.util.UUID
import kotlin.io.path.inputStream
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.support.StaticListableBeanFactory
import org.springframework.dao.DataAccessResourceFailureException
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
 * The private contract of the service (`contracts/assignments.openapi.yaml`) names every route of [AssignmentsApi] and
 * every status that a route answers, no more and no less. The routes run in Spring MVC behind the credential filter,
 * as in the service, and each one is driven into each of its answers.
 */
class AssignmentsContractTest : ServiceScenarios() {
    private val stored = MemoryAssignmentStore()

    override fun connect(): AssignmentStore = stored

    init {
        start()
    }

    private val json = JsonMapper()
    private val credential = UUID.randomUUID().toString()

    /** The statuses that each operation of the contract declares, by method and path. */
    private val declared: Map<String, Set<Int>> =
        Path.of(System.getProperty("publicContracts")).resolve("assignments.openapi.yaml").inputStream().use { file ->
            val document = Yaml(SafeConstructor(LoaderOptions().apply { isAllowDuplicateKeys = false })).load<Map<String, Any>>(file)
            (document["paths"] as Map<*, *>).flatMap { (path, methods) ->
                (methods as Map<*, *>).filterKeys { it == "get" || it == "post" }.map { (method, operation) ->
                    val responses = (operation as Map<*, *>)["responses"] as Map<*, *>
                    "${method.toString().uppercase()} $path" to responses.keys.map { it.toString().toInt() }.toSet()
                }
            }.toMap()
        }

    /** What each route answered here, by the name the contract gives it. */
    private val answered = HashMap<String, MutableSet<Int>>()

    private fun routes(service: Assignments?): MockMvc {
        val beans = StaticListableBeanFactory(service?.let { mapOf("service" to it) }.orEmpty())
        return MockMvcBuilders.standaloneSetup(AssignmentsApi(beans.getBeanProvider(Assignments::class.java)))
            .addFilter<StandaloneMockMvcBuilder>(ServiceCredentialFilter(credential), "/internal/*").build()
    }

    private val mvc = routes(service)

    /** Sends [request] to the operation that the contract calls [route] and keeps the status it answered. */
    private fun call(route: String, request: MockHttpServletRequestBuilder, at: MockMvc = mvc, token: String? = credential): Int {
        token?.let { request.header("X-Service-Token", it) }
        val result = at.perform(request).andReturn()
        result.request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE)?.let {
            assertEquals(route, "${result.request.method} $it", "the route that answered")
        }
        return result.response.status.also { answered.getOrPut(route) { HashSet() } += it }
    }

    private fun post(path: String, body: String, type: String? = "application/json", key: String? = null) =
        MockMvcRequestBuilders.post(path).content(body).also { request ->
            type?.let { request.header("Content-Type", it) }
            key?.let { request.header("Idempotency-Key", it) }
        }

    private fun request(identity: Identity, key: String? = identity.operationId) = post(
        "/internal/v1/assignments",
        json.writeValueAsString(
            linkedMapOf("runId" to identity.runId, "visitId" to identity.visitId, "operationId" to identity.operationId, "patientId" to identity.patientId),
        ),
        key = key,
    )

    private fun state(operationId: String, runId: String) =
        MockMvcRequestBuilders.get("/internal/v1/assignments/{operationId}", operationId).param("runId", runId)

    private fun reconcile(operationId: String) = post("/internal/v1/assignments/$operationId/reconcile", "{\"runId\":\"run-1\"}")

    private fun release(operationId: String, box: String) =
        post("/internal/v1/assignments/$operationId/release", "{\"runId\":\"run-1\",\"visitId\":\"visit-$operationId\",\"box\":\"$box\"}")

    private fun simulation(body: String) = post("/internal/v1/simulation", body)

    @Test
    fun theContractNamesEveryRouteOfTheService() {
        val api = AssignmentsApi::class.java
        val base = api.getAnnotation(RequestMapping::class.java).value.single()
        val served = api.declaredMethods.flatMap { method ->
            method.getAnnotation(GetMapping::class.java)?.value.orEmpty().map { "GET $base$it" } +
                method.getAnnotation(PostMapping::class.java)?.value.orEmpty().map { "POST $base$it" }
        }.toSet()
        assertEquals(setOf(REQUEST, STATE, RECONCILE, RELEASE, SIMULATION), served)
        assertEquals(served, declared.keys)
    }

    @Test
    fun everyRouteAnswersWhatItsContractDeclares() {
        // What every write refuses before it reaches the service, and the filter before any route.
        val writes = mapOf(
            REQUEST to "/internal/v1/assignments", RECONCILE to "/internal/v1/assignments/op-1/reconcile",
            RELEASE to "/internal/v1/assignments/op-1/release", SIMULATION to "/internal/v1/simulation",
        )
        for ((route, path) in writes) {
            assertEquals(403, call(route, post(path, "{\"runId\":\"run-1\"}", key = "op-1"), token = null), route)
            assertEquals(415, call(route, post(path, "{\"runId\":\"run-1\"}", "text/plain", "op-1")), route)
            assertEquals(413, call(route, post(path, "{\"runId\":\"" + "a".repeat(17_000) + "\"}", key = "op-1")), route)
            assertEquals(400, call(route, post(path, "{", key = "op-1")), route)
            assertEquals(422, call(route, post(path, "{\"other\":1}", key = "op-1")), route)
        }
        assertEquals(403, call(STATE, state("op-1", "run-1"), token = null))
        assertEquals(400, call(STATE, state("op-1", "run 1")))

        val first = order("op-1")
        assertEquals(202, call(REQUEST, request(first)))
        assertEquals(400, call(REQUEST, request(first, key = null)), "without its key")
        assertEquals(409, call(REQUEST, request(first.copy(visitId = "visit-9"))), "another visit for the same key")
        urgency.reachable = false
        assertEquals(503, call(REQUEST, request(order("op-2"))), "Urgencia cannot confirm the order")
        urgency.reachable = true
        assertEquals(200, call(STATE, state("op-1", "run-1")))
        assertEquals(404, call(STATE, state("op-9", "run-1")))

        beds.script("op-3", Assigned("BOX-1"))
        admit("op-3").also { work(it) }
        assertEquals(409, call(RELEASE, release("op-3", "BOX-2")), "not the holder of that box")
        beds.command = Command.UNAVAILABLE
        assertEquals(503, call(RELEASE, release("op-3", "BOX-1")), "the bed system does not answer")
        beds.command = Command.DONE
        assertEquals(204, call(RELEASE, release("op-3", "BOX-1")))
        assertEquals(404, call(RELEASE, release("op-9", "BOX-1")))

        assertEquals(200, call(SIMULATION, simulation("{\"runId\":\"run-1\",\"mode\":\"fail_twice\"}")))
        assertEquals(409, call(SIMULATION, simulation("{\"runId\":\"run-1\",\"mode\":\"sealed_absent\",\"operationId\":\"op-1\"}")))
        beds.command = Command.UNAVAILABLE
        assertEquals(503, call(SIMULATION, simulation("{\"runId\":\"run-1\",\"mode\":\"success\"}")))
        beds.command = Command.DONE

        assertEquals(200, call(RECONCILE, reconcile("op-1")))
        assertEquals(404, call(RECONCILE, reconcile("op-9")))
        beds.script("op-4", Expired, NoCapacity)
        admit("op-4").also { work(it) }
        beds.reading = { Unreadable }
        assertEquals(503, call(RECONCILE, reconcile("op-4")), "the doubt cannot be read")
        service.simulate("run-1", Mode.OFFLINE)
        exhaust("op-5")
        assertEquals(409, call(RECONCILE, reconcile("op-4")), "the probe is not due")

        // A database that fails and a service without its dependencies answer the same 503 on every route.
        val down = object : AssignmentStore by stored {
            override fun <T> transaction(work: () -> T): T = throw DataAccessResourceFailureException("detail-of-the-database")
        }
        for (failing in listOf(routes(Assignments(down, beds, urgency, Resilience4jCircuitBreaker(time, time), time)), routes(null))) {
            assertEquals(503, call(REQUEST, request(order("op-6")), failing))
            assertEquals(503, call(STATE, state("op-1", "run-1"), failing))
            assertEquals(503, call(RECONCILE, reconcile("op-1"), failing))
            assertEquals(503, call(RELEASE, release("op-3", "BOX-1"), failing))
            assertEquals(503, call(SIMULATION, simulation("{\"runId\":\"run-1\",\"mode\":\"success\"}"), failing))
        }

        assertEquals(
            mapOf(
                REQUEST to setOf(202, 400, 403, 409, 413, 415, 422, 503),
                STATE to setOf(200, 400, 403, 404, 503),
                RECONCILE to setOf(200, 400, 403, 404, 409, 413, 415, 422, 503),
                RELEASE to setOf(204, 400, 403, 404, 409, 413, 415, 422, 503),
                SIMULATION to setOf(200, 400, 403, 409, 413, 415, 422, 503),
            ),
            answered,
            "the answers this test reaches",
        )
        assertEquals(declared, answered, "what the contract declares for each route")
    }

    private companion object {
        const val REQUEST = "POST /internal/v1/assignments"
        const val STATE = "GET /internal/v1/assignments/{operationId}"
        const val RECONCILE = "POST /internal/v1/assignments/{operationId}/reconcile"
        const val RELEASE = "POST /internal/v1/assignments/{operationId}/release"
        const val SIMULATION = "POST /internal/v1/simulation"
    }
}
