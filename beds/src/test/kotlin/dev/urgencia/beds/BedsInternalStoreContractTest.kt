package dev.urgencia.beds

import java.io.IOException
import java.io.UncheckedIOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Primary
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import tools.jackson.databind.json.JsonMapper

/**
 * URG-004 private extensions when the store of the turn fails: a store that cannot be read, cannot be written or
 * holds a state that is not one is an outage of the simulator (503 `temporary_failure`), never a server error and
 * never a detail of the store.
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "beds.scope=shared",
        "beds.test-run-id=run-a",
        "spring.autoconfigure.exclude=org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration," +
            "org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration",
    ],
)
// A Kotlin class is final and the test context only detects non-final nested configurations: import it explicitly.
@Import(BedsInternalStoreContractTest.BrokenStore::class)
class BedsInternalStoreContractTest {
    @Value("\${local.server.port}")
    private var port: Int = 0

    private val json = JsonMapper.builder().build()

    private fun call(method: String, path: String, body: String? = null, key: String? = null): Pair<Int, String> {
        val request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port$path"))
            .header("X-Service-Token", credential)
        if (body != null) request.header("Content-Type", "application/json")
        key?.let { request.header("Idempotency-Key", it) }
        request.method(method, if (body == null) HttpRequest.BodyPublishers.noBody() else HttpRequest.BodyPublishers.ofString(body))
        HttpClient.newHttpClient().use { client ->
            val response = client.send(request.build(), HttpResponse.BodyHandlers.ofString())
            return response.statusCode() to response.body()
        }
    }

    @AfterEach
    fun repair() {
        failure.set(Failure.NONE)
    }

    private fun assertOutageOnEveryRoute() {
        val unavailable = 503 to mapOf("code" to "temporary_failure")
        val reservation = """{"runId":"run-a","visitId":"visit-1","operationId":"op-1","patientId":"PAC-103"}"""
        fun answer(reply: Pair<Int, String>) = reply.first to json.readValue(reply.second, Map::class.java)
        assertEquals(unavailable, answer(call("POST", "/internal/v1/simulation", """{"runId":"run-a","mode":"success"}""")))
        assertEquals(unavailable, answer(call("POST", "/internal/v1/reservations", reservation, key = "op-1")))
        assertEquals(unavailable, answer(call("GET", "/internal/v1/reservations/op-1?runId=run-a")))
        assertEquals(
            unavailable,
            answer(call("POST", "/internal/v1/reservations/op-1/release", """{"runId":"run-a","visitId":"visit-1","box":"BOX-1"}""")),
        )
    }

    @Test
    @Tag("SCN-021")
    fun scn_021_a_store_that_cannot_be_read_is_an_outage_on_every_private_route() {
        failure.set(Failure.UNREADABLE)
        assertOutageOnEveryRoute()
    }

    @Test
    @Tag("SCN-021")
    fun scn_021_a_store_that_holds_a_corrupt_state_is_an_outage_on_every_private_route() {
        failure.set(Failure.CORRUPT)
        assertOutageOnEveryRoute()
    }

    @Test
    @Tag("SCN-021")
    fun scn_021_a_store_that_cannot_be_written_is_an_outage_for_the_calls_that_write() {
        failure.set(Failure.UNWRITABLE)
        val reply = call("POST", "/internal/v1/simulation", """{"runId":"run-a","mode":"success"}""")
        assertEquals(503, reply.first)
        assertEquals(mapOf("code" to "temporary_failure"), json.readValue(reply.second, Map::class.java))
        // Reading still works: the turn holds nothing.
        assertEquals(404, call("GET", "/internal/v1/reservations/op-1?runId=run-a").first)
    }

    enum class Failure { NONE, UNREADABLE, CORRUPT, UNWRITABLE }

    /** A store that fails the way a test asks, under the simulator that serves the private routes. */
    @TestConfiguration(proxyBeanMethods = false)
    class BrokenStore {
        @Bean
        @Primary
        fun brokenSimulator(): BedSimulator = BedSimulator(
            object : RunStore {
                override fun load(run: String): String? = when (failure.get()) {
                    Failure.UNREADABLE -> throw UncheckedIOException(IOException("database down"))
                    Failure.CORRUPT -> "not a stored state"
                    else -> null
                }

                override fun save(run: String, state: String) {
                    if (failure.get() != Failure.NONE) throw UncheckedIOException(IOException("database down"))
                }
            },
            Pause.SYSTEM, 7, true, 10, SimulationMode.SUCCESS,
        )
    }

    companion object {
        private val credential = UUID.randomUUID().toString()

        val failure = AtomicReference(Failure.NONE)

        @JvmStatic
        @DynamicPropertySource
        fun setCredential(registry: DynamicPropertyRegistry) {
            registry.add("service.beds-token") { credential }
        }
    }
}
