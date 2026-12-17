package dev.urgencia.beds

import java.io.IOException
import java.io.UncheckedIOException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.http.HttpHeaders
import org.springframework.http.ResponseEntity

/**
 * URG-004 scenarios and restarts at the controller boundary, without a network: every isolated instance owns one
 * scenario, and a restarted shared instance keeps the turns apart and keeps checking the internal headers.
 */
class BedsScenarioContractTest {
    private val credential = "synthetic-credential"
    private val waits = mutableListOf<Long>()
    private val body = """{"paciente_id":"PAC-103","clave":"op-21"}"""

    private fun isolated(scenario: String) = BedsAvailability(
        "isolated", "ephemeral", scenario, "", "",
        BedSimulator(MemoryRunStore(), Pause { waits.add(it) }, 7, true, 10, SimulationMode.parse(scenario)!!),
    )

    private fun shared(store: RunStore, runs: String = "run-a,run-b") = BedsAvailability(
        "shared", "", "", runs, credential,
        BedSimulator(store, Pause { waits.add(it) }, 7, true, 10, SimulationMode.SUCCESS),
    )

    private fun headers(run: String? = null, token: String? = null) = HttpHeaders().apply {
        run?.let { add("X-Run-Id", it) }
        token?.let { add("X-Service-Token", it) }
    }

    private fun answer(response: ResponseEntity<*>): Pair<Int, Any?> = response.statusCode.value() to response.body

    private fun count(response: ResponseEntity<*>) = (response.body as Collection<*>).size

    @Test
    @Tag("SCN-021")
    fun scn_021_each_isolated_scenario_fails_on_its_own_and_leaves_the_others_untouched() {
        val success = isolated("success")
        val lost = isolated("lost_reply")
        val noCapacity = isolated("no_capacity")
        val offline = isolated("offline")
        val twice = isolated("fail_twice")
        val none = HttpHeaders()

        assertEquals(200, lost.assign(none, body).statusCode.value())
        assertEquals(listOf(6000L / 10), waits) // the reply of the reservation is withheld, the effect stands
        assertEquals(1, count(lost.status(none)))
        assertEquals(200, lost.assign(none, body).statusCode.value())
        assertEquals(1, count(lost.status(none)))

        assertEquals(409 to mapOf("code" to "no_capacity"), answer(noCapacity.assign(none, body)))
        assertEquals(0, count(noCapacity.status(none)))

        assertEquals(503, offline.assign(none, body).statusCode.value())
        assertEquals(503, offline.status(none).statusCode.value())

        assertEquals(listOf(503, 503, 200), (1..3).map { twice.assign(none, body).statusCode.value() })

        assertEquals(0, count(success.status(none)))
        assertEquals(200, success.assign(none, body).statusCode.value())
        assertEquals(1, count(success.status(none)))
    }

    @Test
    @Tag("SCN-020")
    fun scn_020_an_unknown_scenario_is_not_served_by_the_isolated_profile() {
        for (scenario in listOf("", "chaos", "SUCCESS", "sealed_absent")) {
            val unknown = BedsAvailability("isolated", "ephemeral", scenario, "", "")
            assertEquals(403, unknown.status(HttpHeaders()).statusCode.value(), scenario)
            assertEquals(403, unknown.assign(HttpHeaders(), body).statusCode.value(), scenario)
        }
        for (scenario in listOf("success", "normal", "fail_twice", "offline", "lost_reply", "no_capacity")) {
            val expected = if (scenario == "offline") 503 else 200
            val service = BedsAvailability("isolated", "ephemeral", scenario, "", "")
            assertEquals(expected, service.status(HttpHeaders()).statusCode.value(), scenario)
        }
    }

    @Test
    @Tag("SCN-020")
    fun scn_020_a_restarted_shared_instance_keeps_the_turns_apart_and_keeps_verifying_the_headers() {
        val store = MemoryRunStore()
        val before = shared(store)
        val valid = headers("run-a", credential)
        val first = before.assign(valid, body)
        assertEquals(200, first.statusCode.value())
        assertEquals(200, before.assign(headers("run-b", credential), body).statusCode.value())

        val after = shared(store) // a new process over the same durable store
        assertEquals(first.body, after.assign(valid, body).body)
        assertEquals(1, count(after.status(valid)))
        assertEquals(1, count(after.status(headers("run-b", credential))))
        assertEquals(0, count(shared(store, "run-a,run-b,run-c").status(headers("run-c", credential))))

        for (denied in listOf(
            HttpHeaders(),
            headers("run-a"),
            headers(token = credential),
            headers("run-a", "other"),
            headers("run-c", credential),
            HttpHeaders().apply { addAll(valid); add("X-Run-Id", "run-a") },
            HttpHeaders().apply { addAll(valid); add("X-Service-Token", credential) },
        )) {
            assertEquals(403, after.status(denied).statusCode.value())
            assertEquals(403, after.assign(denied, body).statusCode.value())
            assertEquals(null, after.status(denied).body)
            assertEquals(null, after.assign(denied, body).body)
        }
    }

    @Test
    @Tag("SCN-020")
    fun scn_020_a_store_that_fails_or_holds_a_corrupt_state_answers_503_instead_of_a_server_error() {
        val valid = headers("run-a", credential)
        val down = object : RunStore {
            override fun load(run: String): String? {
                throw UncheckedIOException(IOException("database down"))
            }

            override fun save(run: String, state: String) {
                throw UncheckedIOException(IOException("database down"))
            }
        }
        val corrupt = MemoryRunStore().also { it.save("run-a", "not a stored state") }
        for (store in listOf<RunStore>(down, corrupt)) {
            val service = shared(store)
            assertEquals(503, service.status(valid).statusCode.value())
            assertEquals(null, service.status(valid).body)
            assertEquals(503, service.assign(valid, body).statusCode.value())
            assertEquals(null, service.assign(valid, body).body)
        }

        // A store that reads but cannot write: the reservation is not acknowledged, and nothing was stored.
        val unwritable = object : RunStore {
            override fun load(run: String): String? = null

            override fun save(run: String, state: String) {
                throw UncheckedIOException(IOException("read only"))
            }
        }
        val service = shared(unwritable)
        assertEquals(200, service.status(valid).statusCode.value())
        assertEquals(503, service.assign(valid, body).statusCode.value())
        assertEquals(null, service.assign(valid, body).body)
    }

    @Test
    @Tag("SCN-020")
    fun scn_020_a_patient_or_key_is_any_text_that_the_stored_state_can_keep() {
        fun read(value: Any?) = mapOf<String, Any?>("clave" to value).text("clave")
        assertEquals("PAC-201:1", read("PAC-201:1"))
        assertEquals("ñandú \u0001 ~ % +", read("ñandú \u0001 ~ % +"))
        assertEquals("pair \ud83d\ude00 kept", read("pair \ud83d\ude00 kept"))
        assertEquals("k".repeat(256), read("k".repeat(256)))
        // The limit of the schema counts characters, not UTF-16 units: a supplementary character is one of them.
        val smile = "\ud83d\ude00"
        assertEquals(smile.repeat(256), read(smile.repeat(256)))
        assertEquals(null, read(smile.repeat(257)))
        assertEquals(null, read(""))
        assertEquals(null, read("k".repeat(257)))
        assertEquals(null, read("lone \ud800 surrogate"))
        assertEquals(null, read(5))
        assertEquals(null, read(null))
        assertEquals(null, mapOf<String, Any?>().text("clave"))
    }

    @Test
    @Tag("SCN-020")
    fun scn_020_a_run_list_accepts_only_well_formed_turn_names() {
        val service = shared(MemoryRunStore(), "run-a, run-b ,bad run,,x")
        assertEquals(200, service.status(headers("run-a", credential)).statusCode.value())
        assertEquals(200, service.status(headers("run-b", credential)).statusCode.value())
        assertEquals(200, service.status(headers("x", credential)).statusCode.value())
        assertEquals(403, service.status(headers("bad run", credential)).statusCode.value())
        assertEquals(403, service.status(headers("", credential)).statusCode.value())
        assertTrue(waits.isEmpty())
    }
}
