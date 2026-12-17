package dev.urgencia.assignments

import com.sun.net.httpserver.HttpServer
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.boot.WebApplicationType
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.context.ConfigurableApplicationContext
import tools.jackson.databind.json.JsonMapper

/**
 * The service as it is deployed: its own configuration, its migrations, its worker and its routes, between two HTTP
 * servers that act as Urgencia and as the bed system.
 */
@Tag("recovery")
class PostgresServiceTest {
    private val json = JsonMapper()
    private val threads = Executors.newCachedThreadPool()
    private val client = HttpClient.newHttpClient()
    private val sends: MutableList<String> = Collections.synchronizedList(ArrayList())
    private val results: MutableList<Map<*, *>> = Collections.synchronizedList(ArrayList())
    private val boxes = ConcurrentHashMap<String, String>()
    private var service: ConfigurableApplicationContext? = null

    /** What the bed system does with each send, the first one first. Without a line it assigns a box. */
    private val script = Collections.synchronizedList(ArrayList<Int>())

    @Volatile
    private var available = true

    private fun server(work: (String, String) -> Pair<Int, String>): HttpServer =
        HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
            executor = threads
            createContext("/") { exchange ->
                exchange.use {
                    val body = it.requestBody.readAllBytes().decodeToString()
                    val allowed = it.requestHeaders["X-Service-Token"] == listOf(if (it.requestURI.path.startsWith("/internal/v1/operations")) "app-link" else "beds-link")
                    val (status, answer) = if (allowed) work(it.requestURI.toString(), body) else 403 to ""
                    it.sendResponseHeaders(status, if (answer.isEmpty()) -1 else answer.length.toLong())
                    if (answer.isNotEmpty()) it.responseBody.write(answer.toByteArray())
                }
            }
            start()
        }

    private val urgency = server { path, body ->
        val operation = path.substringAfter("/operations/").substringBefore('/')
        if (path.endsWith("/results")) {
            results += json.readValue(body, Map::class.java) + ("operationId" to operation)
            204 to ""
        } else {
            200 to "{\"runId\":\"run-1\",\"visitId\":\"visit-$operation\",\"operationId\":\"$operation\",\"patientId\":\"PAC-$operation\",\"eligible\":true}"
        }
    }
    private val beds = server { path, body ->
        when {
            path == "/estado" && !available -> 503 to ""
            path == "/estado" -> 200 to json.writeValueAsString(boxes.map { mapOf("paciente_id" to it.key, "box" to it.value) })
            path == "/asignar" -> {
                val patient = json.readValue(body, Map::class.java)["paciente_id"] as String
                sends += patient
                when (val status = synchronized(script) { if (script.isEmpty()) 200 else script.removeAt(0) }) {
                    200 -> 200 to "{\"paciente_id\":\"$patient\",\"box\":\"${boxes.getOrPut(patient) { "BOX-${boxes.size + 1}" }}\"}"
                    else -> status to ""
                }
            }
            path.endsWith("/release") -> 204 to ""
            else -> 200 to "{\"mode\":\"offline\"}"
        }
    }

    @BeforeEach
    fun begin() = AssignmentsDatabase.reset()

    @AfterEach
    fun end() {
        service?.close()
        listOf(urgency, beds).forEach { it.stop(0) }
        threads.shutdownNow()
    }

    private fun start() {
        val properties = AssignmentsDatabase.properties() + mapOf(
            "server.port" to "0", "urgency.base-url" to "http://127.0.0.1:${urgency.address.port}",
            "beds.base-url" to "http://127.0.0.1:${beds.address.port}", "beds.scope" to "shared", "service.app-token" to "app-link",
            "service.beds-token" to "beds-link", "service.assignments-token" to "assignments-link",
        )
        service = SpringApplicationBuilder(Application::class.java).web(WebApplicationType.SERVLET)
            .run(*properties.map { "--${it.key}=${it.value}" }.toTypedArray())
    }

    private fun call(path: String, body: String? = null, key: String? = null): Pair<Int, Map<*, *>> {
        val port = requireNotNull(service).environment.getProperty("local.server.port")
        val request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/internal/v1$path")).timeout(Duration.ofSeconds(10))
            .header("X-Service-Token", "assignments-link")
        key?.let { request.header("Idempotency-Key", it) }
        body?.let { request.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(it)) }
        val answer = client.send(request.build(), HttpResponse.BodyHandlers.ofString())
        return answer.statusCode() to if (answer.body().isEmpty()) emptyMap<String, Any>() else json.readValue(answer.body(), Map::class.java)
    }

    private fun order(id: String) {
        val (status, _) = call("/assignments", "{\"runId\":\"run-1\",\"visitId\":\"visit-$id\",\"operationId\":\"$id\",\"patientId\":\"PAC-$id\"}", id)
        assertEquals(202, status)
    }

    private fun state(id: String): Map<*, *> = call("/assignments/$id?runId=run-1").second

    private fun awaitState(id: String, status: String, version: Int? = null) = await().atMost(Duration.ofSeconds(20)).until {
        val told = results.lastOrNull { it["operationId"] == id }
        told?.get("status") == status && (version == null || told["resultVersion"] == version)
    }

    @Test
    fun scn005_anOrderGoesFromTheRequestToItsBoxAndBackAfterTwoFailures() {
        start()
        script += listOf(503, 503)
        order("op-1")
        awaitState("op-1", "reserved")
        val state = state("op-1")
        assertEquals(listOf("reserved", 3, "BOX-1", 1, "confirmed"), listOf("status", "attempts", "box", "reservations", "resolution").map { state[it] })
        assertEquals(listOf("PAC-op-1", "PAC-op-1", "PAC-op-1"), sends)
        val release = "{\"runId\":\"run-1\",\"visitId\":\"visit-op-1\",\"box\":\"BOX-1\"}"
        assertEquals(204, call("/assignments/op-1/release", release).first)
        assertEquals(404, call("/assignments/op-9?runId=run-1").first)
    }

    @Test
    fun scn026_theProtectionAndThePendingOrderSurviveTheRestartOfTheService() {
        start()
        assertEquals(200 to mapOf("mode" to "offline"), call("/simulation", "{\"runId\":\"run-1\",\"mode\":\"offline\"}"))
        script += listOf(503, 503, 503)
        available = false
        order("op-1")
        awaitState("op-1", "pending")
        order("op-2")
        service?.close()

        start()
        assertEquals(listOf("pending", "uncertain", 3), listOf("status", "resolution", "attempts").map { state("op-1")[it] })
        assertEquals(listOf("processing", "circuit_open", 0), listOf("status", "blockedReason", "attempts").map { state("op-2")[it] })
        val (status, refusal) = call("/assignments/op-1/reconcile", "{\"runId\":\"run-1\"}")
        assertEquals(409 to "probe_not_due", status to refusal["code"])
        assertTrue(refusal["retryAfterSeconds"] as Int in 1..30)
        assertEquals(3, sends.size, "the restart sends nothing again")
    }
}
