package dev.urgencia.beds

import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import tools.jackson.databind.json.JsonMapper

/**
 * URG-004 HTTP contract of the shared profile.
 *
 * SCN-020: POST /asignar and GET /estado with the internal headers verified on both routes, one answer in five
 * is HTTP 503, and turns A and B share neither reservation nor outage.
 * SCN-021: a reservation without a reply is recovered with the same key, a key with another patient is
 * rejected, and the lack of capacity is not an outage.
 *
 * Fast mode keeps every wait under 0.6 s. Each test uses its own turn so that the cases do not depend on order.
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "beds.scope=shared",
        "beds.test-run-id=run-a,run-b,run-c,run-d,run-e,run-f,run-g,run-h,run-i,run-j,run-k,run-l,run-m,run-n,run-o,run-p,ops-startup",
        "beds.fast-mode=true",
        "beds.capacity=50",
        "spring.autoconfigure.exclude=org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration," +
            "org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration",
    ],
)
// A Kotlin class is final and the test context only detects non-final nested configurations: import it explicitly.
@Import(BedsHttpContractTest.WithheldReplies::class)
class BedsHttpContractTest {
    @Value("\${local.server.port}")
    private var port: Int = 0

    private val json = JsonMapper.builder().build()

    private class Reply(val status: Int, val body: String)

    private fun call(
        method: String,
        path: String,
        body: String? = null,
        run: String? = null,
        token: String? = credential,
        extra: List<Pair<String, String>> = emptyList(),
        type: String = "application/json",
        timeout: Duration = Duration.ofSeconds(10),
    ): Reply {
        val request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port$path")).timeout(timeout)
        if (body != null) request.header("Content-Type", type)
        run?.let { request.header("X-Run-Id", it) }
        token?.let { request.header("X-Service-Token", it) }
        extra.forEach { request.header(it.first, it.second) }
        request.method(method, if (body == null) HttpRequest.BodyPublishers.noBody() else HttpRequest.BodyPublishers.ofString(body))
        HttpClient.newHttpClient().use { client ->
            val response = client.send(request.build(), HttpResponse.BodyHandlers.ofString())
            return Reply(response.statusCode(), response.body())
        }
    }

    private fun assign(run: String, patient: String, key: String, timeout: Duration = Duration.ofSeconds(10)) =
        call("POST", "/asignar", request(patient, key), run, timeout = timeout)

    private fun request(patient: String, key: String) = """{"paciente_id":"$patient","clave":"$key"}"""

    private fun status(run: String) = call("GET", "/estado", run = run)

    private fun mode(run: String, mode: String) {
        val reply = call("POST", "/internal/v1/simulation", """{"runId":"$run","mode":"$mode"}""")
        assertEquals(200, reply.status, reply.body)
        assertEquals(mode, map(reply)["mode"])
    }

    private fun map(reply: Reply): Map<*, *> = json.readValue(reply.body, Map::class.java)

    private fun list(reply: Reply): List<*> = json.readValue(reply.body, List::class.java)

    // ------------------------------------------------------------------ SCN-020: headers on both routes

    @Test
    @Tag("SCN-020")
    fun scn_020_both_routes_verify_the_internal_headers_for_every_turn() {
        for ((method, path) in listOf("GET" to "/estado", "POST" to "/asignar")) {
            val body = if (method == "POST") request("PAC-103", "op-21") else null
            val denied = listOf(
                call(method, path, body, run = null, token = null),
                call(method, path, body, run = "run-a", token = null),
                call(method, path, body, run = null),
                call(method, path, body, run = "run-a", token = "not-the-credential"),
                call(method, path, body, run = "run-z"),
                call(method, path, body, run = "bad run!"),
                call(method, path, body, run = "run-a", extra = listOf("X-Run-Id" to "run-a")),
                call(method, path, body, run = "run-a", extra = listOf("X-Service-Token" to credential)),
            )
            denied.forEach {
                assertEquals(403, it.status, "$method $path")
                assertEquals("", it.body)
            }
        }
        mode("run-a", "success")
        assertEquals("[]", status("run-a").body)
    }

    @Test
    @Tag("SCN-020")
    fun scn_020_an_authorized_assignment_returns_one_box_and_the_status_lists_it_without_the_key() {
        mode("run-b", "success")
        assertEquals("[]", status("run-b").body)
        val first = assign("run-b", "PAC-103", "op-21")
        assertEquals(200, first.status, first.body)
        assertEquals(setOf("paciente_id", "box"), map(first).keys)
        assertEquals("PAC-103", map(first)["paciente_id"])
        assertTrue(map(first)["box"].toString().isNotBlank())
        assertEquals(first.body, assign("run-b", "PAC-103", "op-21").body)
        val listed = status("run-b")
        assertEquals(200, listed.status)
        assertEquals(listOf(map(first)), list(listed))
        assertFalse(listed.body.contains("op-21"))
    }

    @Test
    @Tag("SCN-020")
    fun scn_020_normal_mode_answers_503_with_an_empty_body_in_one_call_out_of_five() {
        val replies = (0 until 10).map { assign("run-c", "PAC-$it", "op-$it") }
        val failed = replies.filter { it.status == 503 }
        assertEquals(2, failed.size, replies.map { it.status }.toString())
        failed.forEach { assertEquals("", it.body) }
        assertEquals(setOf(200, 503), replies.map { it.status }.toSet())
        replies.chunked(5).forEach { block -> assertEquals(1, block.count { it.status == 503 }) }
        // A failure leaves no reservation behind.
        assertEquals(8, list(status("run-c")).size)
    }

    @Test
    @Tag("SCN-020")
    fun scn_020_turns_a_and_b_share_neither_the_reservation_nor_the_outage_of_the_same_patient() {
        mode("run-d", "success")
        mode("run-e", "success")
        val inD = assign("run-d", "PAC-103", "op-21")
        assertEquals("[]", status("run-e").body)
        val inE = assign("run-e", "PAC-103", "op-21")
        assertEquals(200, inD.status)
        assertEquals(200, inE.status)
        assertEquals(list(status("run-d")).size, 1)
        assertEquals(list(status("run-e")).size, 1)

        mode("run-d", "offline")
        assertEquals(503, assign("run-d", "PAC-103", "op-21").status)
        assertEquals(503, status("run-d").status)
        assertEquals(200, status("run-e").status)
        assertEquals(inE.body, assign("run-e", "PAC-103", "op-21").body)
        mode("run-d", "success")
        assertEquals(inD.body, assign("run-d", "PAC-103", "op-21").body)
    }

    @Test
    @Tag("SCN-020")
    fun scn_020_requests_that_cannot_identify_a_reservation_never_reserve() {
        mode("run-f", "success")
        val invalid = listOf(
            "{" to 400,
            "[]" to 400,
            "" to 400,
            """{"paciente_id":"PAC-103","paciente_id":"PAC-104","clave":"op-1"}""" to 400,
            """{"paciente_id":"PAC-103"}""" to 422,
            """{"clave":"op-1"}""" to 422,
            """{"paciente_id":"PAC-103","clave":"op-1","box":"BOX-9"}""" to 422,
            """{"paciente_id":"","clave":"op-1"}""" to 422,
            """{"paciente_id":103,"clave":"op-1"}""" to 422,
            """{"paciente_id":null,"clave":"op-1"}""" to 422,
            """{"paciente_id":"PAC-103","clave":""}""" to 422,
            """{"paciente_id":"PAC-103","clave":"${"k".repeat(257)}"}""" to 422,
            """{"paciente_id":"${"p".repeat(257)}","clave":"op-1"}""" to 422,
        )
        for ((body, expected) in invalid) {
            assertEquals(expected, call("POST", "/asignar", body, "run-f").status, body)
        }
        // A request that is not JSON identifies no reservation: it is a client error and reserves nothing.
        for (reply in listOf(
            call("POST", "/asignar", request("PAC-103", "op-1"), "run-f", type = "text/plain"),
            call("POST", "/asignar", request("PAC-103", "op-1"), "run-f", type = "application/x-www-form-urlencoded"),
            call("POST", "/asignar", run = "run-f"),
        )) {
            assertEquals(415, reply.status)
            assertEquals("", reply.body)
        }
        // An unauthorized caller learns nothing from a malformed body or from a wrong media type either.
        assertEquals(403, call("POST", "/asignar", "{", run = "run-z").status)
        assertEquals(403, call("POST", "/asignar", request("PAC-103", "op-1"), run = "run-z", type = "text/plain").status)
        assertEquals(403, call("POST", "/asignar", request("PAC-103", "op-1"), "run-f", token = null, type = "text/plain").status)
        assertEquals("[]", status("run-f").body)
    }

    @Test
    @Tag("SCN-020")
    fun scn_020_a_rejected_media_type_consumes_no_draw_of_the_turn() {
        // The turn of the startup suite fails its third call; calls that never reached the simulator do not count.
        repeat(2) {
            val refused = call("POST", "/asignar", request("PAC-103", "op-21"), "ops-startup", type = "text/plain")
            assertEquals(415, refused.status)
        }
        val statuses = (1..3).map { assign("ops-startup", "PAC-10$it", "op-2$it").status }
        assertEquals(listOf(200, 200, 503), statuses)
    }

    @Test
    @Tag("SCN-020")
    fun scn_020_any_key_the_official_package_accepts_is_accepted() {
        mode("run-l", "success")
        val accepted = listOf(
            "PAC-201" to "PAC-201:1",
            "PAC-202" to "una-clave-por-paciente",
            "Paciente ñandú 203" to "clave con espacios, ñ, % + ~ y / barras",
            "PAC-204" to "k".repeat(256),
            // JSON escapes: the schema of the official package accepts any non-empty text, control characters included.
            "PAC-205" to "control\\u0001 nul\\u0000 tab\\u0009",
        )
        val replies = accepted.map { (patient, key) -> assign("run-l", patient, key) }
        replies.forEachIndexed { index, reply -> assertEquals(200, reply.status, accepted[index].toString()) }
        accepted.forEachIndexed { index, (patient, key) ->
            assertEquals(replies[index].body, assign("run-l", patient, key).body)
        }
        assertEquals(accepted.size, list(status("run-l")).size)
        assertEquals(accepted.map { it.first }, list(status("run-l")).map { (it as Map<*, *>)["paciente_id"] })
        // The identity of every one of those keys is kept, so another patient cannot take it over.
        accepted.forEach { (_, key) ->
            val rejected = assign("run-l", "PAC-299", key)
            assertEquals(409, rejected.status)
            assertEquals(mapOf("code" to "key_conflict"), map(rejected))
        }
        assertEquals(accepted.size, list(status("run-l")).size)
    }

    // ------------------------------------------------------------------ SCN-021: reservations

    @Test
    @Tag("SCN-021")
    fun scn_021_a_key_with_another_patient_is_rejected_with_409_and_discloses_no_reservation() {
        mode("run-g", "success")
        val holder = assign("run-g", "PAC-103", "op-21")
        val box = map(holder)["box"].toString()
        val rejected = assign("run-g", "PAC-104", "op-21")
        assertEquals(409, rejected.status)
        assertEquals(mapOf("code" to "key_conflict"), map(rejected))
        assertFalse(rejected.body.contains(box) || rejected.body.contains("PAC-103"))
        val second = assign("run-g", "PAC-103", "op-22")
        assertEquals(409, second.status)
        assertEquals(mapOf("code" to "patient_conflict"), map(second))
        assertEquals(listOf(map(holder)), list(status("run-g")))
    }

    @Test
    @Tag("SCN-021")
    fun scn_021_a_reply_lost_after_the_reservation_is_recovered_with_the_same_key() {
        mode("run-h", "lost_reply")
        // The withheld reply is held by the test, not by a clock: it is released only after the checks below.
        val hold = Hold()
        nextHold.set(hold)
        try {
            val withheld = CompletableFuture.supplyAsync { assign("run-h", "PAC-103", "op-21") }
            assertTrue(hold.reached.await(10, TimeUnit.SECONDS), "the reply was never withheld")
            assertFalse(withheld.isDone)
            // The reservation took effect although its reply has not been sent.
            val listed = status("run-h")
            assertEquals(200, listed.status)
            assertEquals(1, list(listed).size)
            hold.resume.countDown()
            assertEquals(200, withheld.get(10, TimeUnit.SECONDS).status)
        } finally {
            hold.resume.countDown()
            nextHold.compareAndSet(hold, null)
        }
        val repeated = assign("run-h", "PAC-103", "op-21")
        assertEquals(200, repeated.status)
        assertEquals(listOf(map(repeated)), list(status("run-h")))
    }

    @Test
    @Tag("SCN-021")
    fun scn_021_a_key_that_ended_in_503_stays_bound_to_its_first_patient() {
        mode("run-m", "fail_twice")
        assertEquals(503, assign("run-m", "PAC-103", "op-21").status)
        for (other in listOf("PAC-104", "PAC-105")) {
            val rejected = assign("run-m", other, "op-21")
            assertEquals(409, rejected.status, other)
            assertEquals(mapOf("code" to "key_conflict"), map(rejected))
        }
        assertEquals(503, assign("run-m", "PAC-103", "op-21").status)
        val owner = assign("run-m", "PAC-103", "op-21")
        assertEquals(200, owner.status)
        assertEquals(409, assign("run-m", "PAC-104", "op-21").status)
        assertEquals(listOf(map(owner)), list(status("run-m")))
    }

    @Test
    @Tag("SCN-021")
    fun scn_021_a_reservation_made_through_the_official_route_is_released_by_key_and_box() {
        val run = "run-n"
        fun release(key: String, visit: String, box: String) = call(
            "POST", "/internal/v1/reservations/$key/release", """{"runId":"$run","visitId":"$visit","box":"$box"}""",
        )

        mode(run, "success")
        val held = assign(run, "PAC-103", "op-51")
        assertEquals(200, held.status)
        val box = map(held)["box"].toString()

        // A downed turn answers 503 on both routes before it looks at the identity of the key, and frees nothing.
        mode(run, "offline")
        assertEquals(503, assign(run, "PAC-104", "op-51").status)
        val refused = release("op-51", "visit-7", box)
        assertEquals(503, refused.status)
        assertEquals(mapOf("code" to "temporary_failure"), map(refused))
        mode(run, "success")
        assertEquals(listOf(map(held)), list(status(run)))

        // The connector holds no visit: the route releases by key and box, whatever visit the caller names.
        assertEquals(409, release("op-51", "visit-7", "BOX-49").status)
        assertEquals(204, release("op-51", "visit-7", box).status)
        assertEquals("[]", status(run).body)
        assertEquals(204, release("op-51", "visit-7", box).status)
        assertEquals(404, release("op-99", "visit-7", box).status)
        val closed = assign(run, "PAC-103", "op-51")
        assertEquals(409, closed.status)
        assertEquals(mapOf("code" to "key_closed"), map(closed))
        val following = assign(run, "PAC-104", "op-52")
        assertEquals(200, following.status)
        assertEquals(box, map(following)["box"])
    }

    @Test
    @Tag("SCN-021")
    fun scn_021_one_key_and_patient_are_one_reservation_through_both_interfaces() {
        val run = "run-o"
        fun reserve(visit: String, key: String, patient: String) = call(
            "POST", "/internal/v1/reservations",
            """{"runId":"$run","visitId":"$visit","operationId":"$key","patientId":"$patient"}""",
            extra = listOf("Idempotency-Key" to key),
        )

        mode(run, "success")
        // Reserved by the extension, repeated by the official route, which cannot name a visit.
        val internal = reserve("visit-1", "op-61", "PAC-161")
        assertEquals(200, internal.status, internal.body)
        val repeated = assign(run, "PAC-161", "op-61")
        assertEquals(200, repeated.status, repeated.body)
        assertEquals(map(internal)["box"], map(repeated)["box"])
        assertEquals(409, assign(run, "PAC-162", "op-61").status)
        assertEquals(409, reserve("visit-2", "op-61", "PAC-161").status)

        // Reserved by the official route, repeated by the extension: the visit it names is the first one for the key.
        val official = assign(run, "PAC-163", "op-62")
        assertEquals(200, official.status, official.body)
        val completed = reserve("visit-3", "op-62", "PAC-163")
        assertEquals(200, completed.status, completed.body)
        assertEquals(map(official)["box"], map(completed)["box"])
        assertEquals(200, assign(run, "PAC-163", "op-62").status)
        assertEquals(409, reserve("visit-4", "op-62", "PAC-163").status)
        assertEquals(2, list(status(run)).size)
    }

    @Test
    @Tag("SCN-020")
    fun scn_020_an_unreadable_content_type_is_judged_after_the_credential_like_any_other_wrong_type() {
        val body = """{"runId":"run-p","mode":"success"}"""
        val routes = listOf("/internal/v1/simulation", "/internal/v1/reservations", "/internal/v1/reservations/op-1/release")
        for (type in listOf("foo", "json", "application/", "application/json;charset=no-such-charset")) {
            for (path in routes) {
                val denied = call("POST", path, body, token = null, type = type)
                assertEquals(403, denied.status, "$path $type")
                assertEquals(mapOf("code" to "forbidden"), map(denied), "$path $type")
                val refused = call("POST", path, body, type = type)
                assertEquals(415, refused.status, "$path $type")
                assertEquals(mapOf("code" to "unsupported_media_type"), map(refused), "$path $type")
            }
            val unauthorized = call("POST", "/asignar", request("PAC-103", "op-1"), "run-p", token = null, type = type)
            assertEquals(403, unauthorized.status, type)
            assertEquals("", unauthorized.body, type)
            val refused = call("POST", "/asignar", request("PAC-103", "op-1"), "run-p", type = type)
            assertEquals(415, refused.status, type)
            assertEquals("", refused.body, type)
        }
        assertEquals("[]", status("run-p").body)
    }

    @Test
    @Tag("SCN-021")
    fun scn_021_the_lack_of_capacity_is_a_409_with_its_own_code_and_not_an_outage() {
        mode("run-i", "no_capacity")
        val refused = assign("run-i", "PAC-103", "op-21")
        assertEquals(409, refused.status)
        assertEquals(mapOf("code" to "no_capacity"), map(refused))
        val listed = status("run-i")
        assertEquals(200, listed.status)
        assertEquals("[]", listed.body)
        mode("run-i", "success")
        assertEquals(200, assign("run-i", "PAC-103", "op-21").status)
    }

    // ------------------------------------------------------------------ extensions: internal controls

    @Test
    @Tag("SCN-020")
    fun scn_020_internal_controls_demand_the_service_credential_and_an_authorized_turn() {
        val valid = """{"runId":"run-j","mode":"success"}"""
        assertEquals(403, call("POST", "/internal/v1/simulation", valid, token = null).status)
        assertEquals(403, call("POST", "/internal/v1/simulation", valid, token = "not-the-credential").status)
        assertEquals(403, call("POST", "/internal/v1/simulation", """{"runId":"run-z","mode":"success"}""").status)
        assertEquals(403, call("POST", "/internal/v1/simulation", valid, run = "run-a").status)
        assertEquals(403, call("POST", "/internal/v1/simulation", "{", token = null).status)
        assertEquals(403, call("GET", "/internal/v1/reservations/op-21?runId=run-j", token = null).status)
        assertEquals(403, call("GET", "/internal/v1/reservations/op-21?runId=run-z").status)
        assertEquals(403, call("POST", "/internal/v1/reservations/op-21/release", """{"runId":"run-z","visitId":"v","box":"BOX-1"}""").status)

        assertEquals(400, call("POST", "/internal/v1/simulation", "{").status)
        assertEquals(422, call("POST", "/internal/v1/simulation", """{"runId":"run-j","mode":"sideways"}""").status)
        assertEquals(422, call("POST", "/internal/v1/simulation", """{"runId":"run-j"}""").status)
        assertEquals(422, call("POST", "/internal/v1/simulation", """{"runId":"run-j","mode":"success","extra":1}""").status)
        assertEquals(422, call("POST", "/internal/v1/simulation", """{"runId":"run-j","mode":"success","operationId":"op-1"}""").status)
        assertEquals(409, call("POST", "/internal/v1/simulation", """{"runId":"run-j","mode":"sealed_absent","operationId":"op-1"}""").status)
        // The media type is judged after the credential, and its refusal follows the Http415 schema.
        val wrongType = call("POST", "/internal/v1/simulation", valid, type = "text/plain")
        assertEquals(415, wrongType.status)
        assertEquals(mapOf("code" to "unsupported_media_type"), map(wrongType))
        val noType = call("POST", "/internal/v1/simulation")
        assertEquals(415, noType.status)
        assertEquals(mapOf("code" to "unsupported_media_type"), map(noType))
        for (path in listOf("/internal/v1/simulation", "/internal/v1/reservations", "/internal/v1/reservations/op-1/release")) {
            val denied = call("POST", path, valid, token = null, type = "text/plain")
            assertEquals(403, denied.status, path)
            assertEquals(mapOf("code" to "forbidden"), map(denied))
        }
        assertEquals(415, call("POST", "/internal/v1/reservations", valid, type = "text/plain").status)
        assertEquals(415, call("POST", "/internal/v1/reservations/op-1/release", valid, type = "text/plain").status)
        mode("run-j", "fail_twice")
        mode("run-j", "normal")
    }

    @Test
    @Tag("SCN-021")
    fun scn_021_the_extension_reserves_by_key_recovers_it_and_releases_only_for_the_holder() {
        val run = "run-k"
        fun reserve(visit: String, key: String = "op-31", patient: String = "PAC-103", header: String? = key) = call(
            "POST", "/internal/v1/reservations",
            """{"runId":"$run","visitId":"$visit","operationId":"$key","patientId":"$patient"}""",
            extra = listOfNotNull(header?.let { "Idempotency-Key" to it }),
        )
        fun find(key: String) = call("GET", "/internal/v1/reservations/$key?runId=$run")
        fun release(key: String, visit: String, box: String) = call(
            "POST", "/internal/v1/reservations/$key/release", """{"runId":"$run","visitId":"$visit","box":"$box"}""",
        )

        mode(run, "fail_twice")
        for (attempt in 1..2) {
            val failed = reserve("visit-1")
            assertEquals(503, failed.status)
            assertEquals(mapOf("code" to "temporary_failure"), map(failed))
        }
        val reserved = reserve("visit-1")
        assertEquals(200, reserved.status, reserved.body)
        val box = map(reserved)["box"].toString()
        assertEquals(setOf("operationId", "box"), map(reserved).keys)
        assertEquals("op-31", map(reserved)["operationId"])
        assertEquals(reserved.body, find("op-31").body)
        assertEquals(reserved.body, reserve("visit-1").body)
        assertEquals(409, reserve("visit-2").status)
        assertEquals(409, reserve("visit-1", patient = "PAC-104").status)
        assertEquals(reserved.body, find("op-31").body)
        assertEquals(listOf(mapOf("paciente_id" to "PAC-103", "box" to box)), list(status(run)))

        assertEquals(422, reserve("visit-1", header = "op-other").status)
        assertEquals(422, reserve("visit-1", header = null).status)
        assertEquals(404, find("op-99").status)
        assertEquals(mapOf("code" to "reservation_not_found"), map(find("op-99")))
        assertEquals(422, call("GET", "/internal/v1/reservations/op-31").status)

        assertEquals(409, release("op-31", "visit-2", box).status)
        assertEquals(409, release("op-31", "visit-1", "BOX-49").status)
        // The box is any text of the schema (1 to 256 characters): a wrong one is not the holder, not a malformed request.
        assertEquals(409, release("op-31", "visit-1", "BOX 9").status)
        assertEquals(404, release("op-99", "visit-1", box).status)
        assertEquals(422, call("POST", "/internal/v1/reservations/op-31/release", """{"runId":"$run","visitId":"visit-1"}""").status)
        assertEquals(204, release("op-31", "visit-1", box).status)
        assertEquals(404, find("op-31").status)
        assertEquals("[]", status(run).body)
        assertEquals(409, reserve("visit-1").status)

        mode(run, "no_capacity")
        val refused = reserve("visit-3", "op-32", "PAC-104")
        assertEquals(200, refused.status)
        assertEquals(mapOf("operationId" to "op-32", "resolution" to "no_capacity"), map(refused))
        mode(run, "offline")
        assertEquals(503, find("op-32").status)
        assertEquals(mapOf("code" to "temporary_failure"), map(reserve("visit-3", "op-32", "PAC-104")))
        mode(run, "success")
    }

    /** A reply withheld by the test: [reached] opens when the simulator holds it, [resume] lets it go. */
    class Hold {
        val reached = CountDownLatch(1)
        val resume = CountDownLatch(1)
    }

    /** The waits of the service stay real unless a test asks to hold the next one. */
    @TestConfiguration(proxyBeanMethods = false)
    class WithheldReplies {
        @Bean
        fun pause(): Pause = Pause { millis ->
            val hold = nextHold.getAndSet(null)
            if (hold == null) {
                Pause.SYSTEM.sleep(millis)
            } else {
                hold.reached.countDown()
                hold.resume.await(10, TimeUnit.SECONDS)
            }
        }
    }

    companion object {
        private val credential = UUID.randomUUID().toString()

        val nextHold = AtomicReference<Hold?>()

        @JvmStatic
        @DynamicPropertySource
        fun setCredential(registry: DynamicPropertyRegistry) {
            registry.add("service.beds-token") { credential }
        }
    }
}
