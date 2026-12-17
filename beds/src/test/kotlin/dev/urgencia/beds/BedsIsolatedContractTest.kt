package dev.urgencia.beds

import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.test.context.SpringBootTest
import tools.jackson.databind.json.JsonMapper

/**
 * URG-004 HTTP contract of the isolated profile: private network only, no internal headers, one ephemeral
 * instance and a scenario fixed at deployment (SCN-020 and SCN-021, official interface).
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "beds.scope=isolated",
        "beds.store=ephemeral",
        "beds.scenario=success",
        "spring.autoconfigure.exclude=org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration," +
            "org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration",
    ],
)
class BedsIsolatedContractTest {
    @Value("\${local.server.port}")
    private var port: Int = 0

    private val json = JsonMapper.builder().build()

    private fun call(
        method: String,
        path: String,
        body: String? = null,
        headers: Map<String, String> = emptyMap(),
        type: String = "application/json",
    ): Pair<Int, String> {
        val request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port$path"))
        if (body != null) request.header("Content-Type", type)
        headers.forEach { (name, value) -> request.header(name, value) }
        request.method(method, if (body == null) HttpRequest.BodyPublishers.noBody() else HttpRequest.BodyPublishers.ofString(body))
        HttpClient.newHttpClient().use { client ->
            val response = client.send(request.build(), HttpResponse.BodyHandlers.ofString())
            return response.statusCode() to response.body()
        }
    }

    @Test
    @Tag("SCN-020")
    fun scn_020_the_isolated_profile_serves_the_two_routes_without_any_header() {
        assertEquals(200 to "[]", call("GET", "/estado"))
        val body = """{"paciente_id":"PAC-201","clave":"una-clave-por-paciente"}"""
        val (status, reply) = call("POST", "/asignar", body)
        assertEquals(200, status, reply)
        val assignment = json.readValue(reply, Map::class.java)
        assertEquals(setOf("paciente_id", "box"), assignment.keys)
        assertEquals("PAC-201", assignment["paciente_id"])
        assertEquals(200 to reply, call("POST", "/asignar", body))
        val listed = call("GET", "/estado")
        assertEquals(200, listed.first)
        assertEquals(listOf(assignment), json.readValue(listed.second, List::class.java))
        assertEquals(409, call("POST", "/asignar", """{"paciente_id":"PAC-202","clave":"una-clave-por-paciente"}""").first)
    }

    @Test
    @Tag("SCN-020")
    fun scn_020_the_isolated_profile_refuses_the_internal_headers_on_both_routes_and_has_no_internal_controls() {
        for (header in listOf("X-Run-Id" to "run-a", "X-Service-Token" to "private")) {
            val headers = mapOf(header)
            assertEquals(403, call("GET", "/estado", headers = headers).first)
            assertEquals(403, call("POST", "/asignar", """{"paciente_id":"PAC-203","clave":"op-1"}""", headers).first)
        }
        val control = """{"runId":"run-a","mode":"offline"}"""
        // The routes do not exist here, and this profile holds no credential to accept: the filter that closes the
        // private prefix before routing answers every method and media type alike, never with a 405 or a 415.
        val closed = 403 to """{"code":"forbidden"}"""
        assertEquals(closed, call("POST", "/internal/v1/simulation", control))
        assertEquals(closed, call("POST", "/internal/v1/simulation", control, mapOf("X-Service-Token" to "private")))
        assertEquals(closed, call("GET", "/internal/v1/reservations/op-1?runId=run-a"))
        assertEquals(closed, call("POST", "/internal/v1/reservations/op-1/release", control))
        assertEquals(closed, call("PUT", "/internal/v1/reservations/op-1", control))
        assertEquals(closed, call("DELETE", "/internal/v1/reservations/op-1"))
        assertEquals(closed, call("GET", "/internal/v1/simulation"))
        assertEquals(closed, call("POST", "/internal/v1/simulation", control, type = "text/plain"))
        assertEquals(closed, call("POST", "/internal/v1/reservations", control, type = "text/plain"))
        assertEquals(closed, call("POST", "/internal/v1/reservations/op-1/release", control, type = "text/plain"))
        assertEquals(200, call("GET", "/estado").first)
    }

    @Test
    @Tag("SCN-020")
    fun scn_020_a_request_that_is_not_json_is_a_client_error_that_reserves_nothing() {
        val body = """{"paciente_id":"PAC-205","clave":"op-5"}"""
        val before = call("GET", "/estado")
        for (type in listOf("text/plain", "application/x-www-form-urlencoded", "application/xml")) {
            assertEquals(415 to "", call("POST", "/asignar", body, type = type), type)
        }
        assertEquals(415 to "", call("POST", "/asignar"))
        assertEquals(before, call("GET", "/estado"))
    }
}
