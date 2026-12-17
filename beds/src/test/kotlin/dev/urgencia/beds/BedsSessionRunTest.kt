package dev.urgencia.beds

import java.io.IOException
import java.io.UncheckedIOException
import java.lang.reflect.Proxy
import java.util.UUID
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.jdbc.core.JdbcOperations
import org.springframework.mock.web.MockHttpServletRequest

/**
 * The turns of real sessions are named by Urgencia when a session opens them, so no deployment can list them. The
 * shared profile serves them too, but only to a caller with the service credential; any other name is refused unless
 * the deployment lists it. An instance serves a limited number of them: the ones it knows keep being served, and a new
 * one beyond the limit is refused like any turn that is not served.
 */
class BedsSessionRunTest {
    private val credential = "synthetic-credential"
    private val body = """{"paciente_id":"PAC-103","clave":"op-21"}"""
    private val session = "run-" + UUID.randomUUID()

    private fun shared(runs: String = "run-a,run-b") = BedsAvailability(
        "shared", "", "", runs, credential,
        BedSimulator(MemoryRunStore(), Pause {}, 7, true, 10, SimulationMode.SUCCESS),
    )

    private fun limited(limit: Int, store: RunStore = MemoryRunStore()) = BedsAvailability(
        "shared", "", "", "run-a,run-b", credential,
        BedSimulator(store, Pause {}, 7, true, 10, SimulationMode.SUCCESS),
        limit,
    )

    private fun session() = "run-" + UUID.randomUUID()

    private fun served(beds: BedsAvailability, run: String): Int = beds.status(headers(run, credential)).statusCode.value()

    private fun headers(run: String?, vararg tokens: String) = HttpHeaders().apply {
        run?.let { add("X-Run-Id", it) }
        tokens.forEach { add("X-Service-Token", it) }
    }

    @Test
    @Tag("SCN-020")
    fun aTurnOfASessionIsServedWithTheServiceCredential() {
        for (runs in listOf("run-a,run-b", "")) {
            val beds = shared(runs)
            val own = headers(session, credential)
            assertEquals(200, beds.status(own).statusCode.value(), runs)
            assertEquals(200, beds.assign(own, body).statusCode.value(), runs)
            assertEquals(1, (beds.status(own).body as List<*>).size, "the reservation stays in its own turn")
            assertEquals(0, (beds.status(headers("run-" + UUID.randomUUID(), credential)).body as List<*>).size)
            assertTrue(beds.authorizes(headers(null, credential), session), "the internal controls serve it too")
            assertTrue(beds.authorizes(headers(session, credential), session))
            assertFalse(beds.authorizes(headers("run-a", credential), session), "the claimed turn must be the same")
        }
    }

    @Test
    @Tag("SCN-020")
    fun withoutTheServiceCredentialATurnOfASessionIsRefused() {
        val beds = shared()
        for (tokens in listOf(emptyArray(), arrayOf(""), arrayOf("another-credential"), arrayOf(credential, credential))) {
            val other = headers(session, *tokens)
            assertEquals(403, beds.status(other).statusCode.value(), tokens.joinToString())
            assertEquals(403, beds.assign(other, body).statusCode.value(), tokens.joinToString())
            assertEquals(403, beds.unsupportedMediaType(other).statusCode.value(), tokens.joinToString())
            assertFalse(beds.authorizes(headers(null, *tokens), session), tokens.joinToString())
        }
        assertEquals(0, (beds.status(headers(session, credential)).body as List<*>).size, "a refusal reserves nothing")
    }

    @Test
    @Tag("SCN-020")
    fun aNameThatIsNotOfASessionNorListedIsRefused() {
        val beds = shared()
        val uuid = UUID.randomUUID().toString()
        val names = listOf(
            "run-z", "run-123", "run-" + uuid.uppercase(), "run-" + uuid.replace("-", ""), "RUN-$uuid", "session-$uuid",
            "run-$uuid-x", "x-run-$uuid", "run-" + uuid.dropLast(1), "run-" + uuid.replaceFirst('-', '_'),
        )
        for (name in names) {
            assertEquals(403, beds.status(headers(name, credential)).statusCode.value(), name)
            assertEquals(403, beds.assign(headers(name, credential), body).statusCode.value(), name)
            assertFalse(beds.authorizes(headers(null, credential), name), name)
        }
    }

    @Test
    @Tag("SCN-020")
    fun theListedTurnsStillWorkAndTheIsolatedProfileStillTakesNoTurn() {
        val beds = shared()
        assertEquals(200, beds.assign(headers("run-a", credential), body).statusCode.value())
        assertEquals(1, (beds.status(headers("run-a", credential)).body as List<*>).size)
        assertEquals(403, beds.status(headers("run-a")).statusCode.value())
        assertTrue(beds.authorizes(headers(null, credential), "run-b"))

        val isolated = BedsAvailability("isolated", "ephemeral", "success", "", "")
        assertEquals(403, isolated.status(headers(session)).statusCode.value())
        assertEquals(403, isolated.status(headers(session, credential)).statusCode.value())
        assertFalse(isolated.authorizes(headers(null, credential), session))
    }

    @Test
    @Tag("SCN-020")
    fun aNewSessionTurnBeyondTheLimitIsRefusedAndTheKnownOnesStayServed() {
        val beds = limited(2)
        val (first, second, third) = List(3) { session() }
        assertEquals(200, beds.assign(headers(first, credential), body).statusCode.value())
        assertEquals(200, served(beds, second), "a reading takes a place too")
        assertEquals(403, served(beds, third))
        assertEquals(403, beds.assign(headers(third, credential), body).statusCode.value())
        assertEquals(403, beds.unsupportedMediaType(headers(third, credential)).statusCode.value())
        assertFalse(beds.authorizes(headers(null, credential), third))
        assertEquals(1, (beds.status(headers(first, credential)).body as List<*>).size)
        assertEquals(200, beds.assign(headers(second, credential), body).statusCode.value())
        assertTrue(beds.authorizes(headers(null, credential), first))
        assertEquals(200, served(beds, "run-a"), "a listed turn takes no place")
    }

    @Test
    @Tag("SCN-020")
    fun theTurnsStoredBeforeARestartKeepTheirPlace() {
        val store = MemoryRunStore()
        val (first, second, third) = List(3) { session() }
        val before = limited(2, store)
        for (run in listOf(first, second)) assertEquals(200, before.assign(headers(run, credential), body).statusCode.value())
        for (limit in listOf(2, 1)) {
            val after = limited(limit, store)
            assertEquals(403, served(after, third), "limit $limit")
            assertEquals(listOf(1, 1), listOf(first, second).map { (after.status(headers(it, credential)).body as List<*>).size }, "limit $limit")
        }
    }

    @Test
    @Tag("SCN-020")
    fun aCallerWithoutTheCredentialTakesNoPlace() {
        val beds = limited(1)
        val (first, second) = List(2) { session() }
        assertEquals(403, beds.status(headers(first)).statusCode.value())
        assertEquals(403, beds.status(headers(first, "another-credential")).statusCode.value())
        assertFalse(beds.authorizes(headers(null, "another-credential"), first))
        assertFalse(beds.authorizes(headers(second, credential), first), "nor does a request that claims another turn")
        assertEquals(200, served(beds, second))
        assertEquals(403, served(beds, first))
    }

    @Test
    @Tag("SCN-020")
    fun byDefaultAThousandSessionTurnsAreServed() {
        val beds = shared()
        repeat(1000) { assertEquals(200, served(beds, session()), "turn ${it + 1}") }
        assertEquals(403, served(beds, session()))
    }

    /**
     * The instance starts again while the database cannot list the stored turns: whether a session turn has a place is
     * not known, so every route answers the 503 of an outage, which can be repaired, and never the 403 of a turn that
     * is not served. That holds for a turn the store already keeps too.
     */
    @Test
    @Tag("SCN-020")
    fun aStoreThatCannotListItsTurnsIsAnOutageForTheSessionTurns() {
        val memory = MemoryRunStore()
        var down = false
        val store = object : RunStore {
            override fun load(run: String): String? = memory.load(run)

            override fun save(run: String, state: String) = memory.save(run, state)

            override fun runs(): List<String> = if (down) throw UncheckedIOException(IOException("database down")) else memory.runs()
        }
        val known = session()
        assertEquals(200, limited(10, store).assign(headers(known, credential), body).statusCode.value())
        down = true
        val simulator = BedSimulator(store, Pause {}, 7, true, 10, SimulationMode.SUCCESS)
        val beds = BedsAvailability("shared", "", "", "run-a,run-b", credential, simulator, 10)
        val controls = BedsInternalControls(beds, simulator)
        for (run in listOf(known, session())) {
            assertEquals(503, served(beds, run), run)
            assertEquals(503, beds.assign(headers(run, credential), body).statusCode.value(), run)
            assertEquals(503, beds.unsupportedMediaType(headers(run, credential)).statusCode.value(), run)
            assertEquals(503, controls.find(headers(null, credential), "op-21", run).statusCode.value(), run)
            val change = MockHttpServletRequest("POST", "/internal/v1/simulation").apply {
                contentType = "application/json"
                setContent("{\"runId\":\"$run\",\"mode\":\"offline\"}".toByteArray())
            }
            val json = headers(null, credential).apply { contentType = MediaType.APPLICATION_JSON }
            assertEquals(503, controls.simulate(json, change).statusCode.value(), run)
        }
        assertEquals(403, beds.status(headers(known)).statusCode.value(), "without the credential nothing is listed")
        assertEquals(200, beds.assign(headers("run-a", credential), body).statusCode.value(), "a listed turn needs no list")

        down = false
        assertEquals(1, (beds.status(headers(known, credential)).body as List<*>).size, "the known turn is served again")
        assertEquals(SimulationMode.SUCCESS, simulator.mode(known), "the outage changed nothing")
    }

    @Test
    @Tag("SCN-020")
    fun theStoresListTheTurnsTheyKeep() {
        val memory = MemoryRunStore()
        memory.save("run-a", "first")
        memory.save(session, "second")
        assertEquals(setOf("run-a", session), memory.runs().toSet())

        val asked = mutableListOf<List<Any?>>()
        val jdbc = Proxy.newProxyInstance(JdbcOperations::class.java.classLoader, arrayOf(JdbcOperations::class.java)) { _, method, arguments ->
            asked += listOf(method.name) + arguments.orEmpty()
            listOf("run-a", session)
        } as JdbcOperations
        assertEquals(listOf("run-a", session), JdbcRunStore(jdbc).runs())
        assertEquals(listOf(listOf("queryForList", "SELECT run_id FROM beds.run_state", String::class.java)), asked)
    }
}
