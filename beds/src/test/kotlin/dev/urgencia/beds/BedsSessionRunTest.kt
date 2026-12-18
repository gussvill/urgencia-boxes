package dev.urgencia.beds

import java.io.IOException
import java.io.UncheckedIOException
import java.lang.reflect.Proxy
import java.sql.ResultSet
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.UUID
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.jdbc.core.JdbcOperations
import org.springframework.jdbc.core.RowMapper
import org.springframework.mock.web.MockHttpServletRequest

/**
 * The turns of real sessions are named by Urgencia when a session opens them, so no deployment can list them. The
 * shared profile serves them too, but only to a caller with the service credential; any other name is refused unless
 * the deployment lists it. An instance gives a limited number of places to the ones in use: a turn keeps its place
 * while it is used, an idle one frees it, and a new one beyond the limit is refused like any turn that is not served.
 */
class BedsSessionRunTest {
    /** The date of the computer, under the control of the test. */
    private class Time(var now: Instant = Instant.parse("2026-12-17T12:00:00Z")) : Clock() {
        override fun getZone(): ZoneId = ZoneOffset.UTC

        override fun withZone(zone: ZoneId): Clock = this

        override fun instant(): Instant = now

        fun pass(time: Duration) {
            now += time
        }
    }

    private val credential = UUID.randomUUID().toString()
    private val body = """{"paciente_id":"PAC-103","clave":"op-21"}"""
    private val session = "run-" + UUID.randomUUID()
    private val time = Time()

    private fun shared(runs: String = "run-a,run-b") = BedsAvailability(
        "shared", "", "", runs, credential,
        BedSimulator(MemoryRunStore(time), Pause {}, 7, true, 10, SimulationMode.SUCCESS),
        clock = time,
    )

    private fun limited(limit: Int, store: RunStore = MemoryRunStore(time), idleMinutes: Long = 60) = BedsAvailability(
        "shared", "", "", "run-a,run-b", credential,
        BedSimulator(store, Pause {}, 7, true, 10, SimulationMode.SUCCESS),
        limit, idleMinutes, time,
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

    // The collection of Camas in the plan names its turn with a bare canonical UUID, without the prefix of a session.

    @Test
    @Tag("SCN-020")
    fun aBareCanonicalUuidIsServedWithTheServiceCredential() {
        for (runs in listOf("run-a,run-b", "")) {
            val beds = shared(runs)
            val bare = UUID.randomUUID().toString()
            val own = headers(bare, credential)
            assertEquals(200, beds.status(own).statusCode.value(), runs)
            assertEquals(200, beds.assign(own, body).statusCode.value(), runs)
            assertEquals(1, (beds.status(own).body as List<*>).size, "the reservation stays in its own turn")
            assertEquals(0, (beds.status(headers("run-$bare", credential)).body as List<*>).size, "run-<UUID> is another turn")
            assertTrue(beds.authorizes(headers(null, credential), bare), "the internal controls serve it too")
            assertTrue(beds.authorizes(headers(bare, credential), bare))
            assertFalse(beds.authorizes(headers(session, credential), bare), "the claimed turn must be the same")
        }
    }

    @Test
    @Tag("SCN-020")
    fun aBareCanonicalUuidWithoutTheServiceCredentialIsRefused() {
        val beds = shared()
        val bare = UUID.randomUUID().toString()
        for (tokens in listOf(emptyArray(), arrayOf(""), arrayOf("another-credential"), arrayOf(credential, credential))) {
            val other = headers(bare, *tokens)
            assertEquals(403, beds.status(other).statusCode.value(), tokens.joinToString())
            assertEquals(403, beds.assign(other, body).statusCode.value(), tokens.joinToString())
            assertEquals(403, beds.unsupportedMediaType(other).statusCode.value(), tokens.joinToString())
            assertFalse(beds.authorizes(headers(null, *tokens), bare), tokens.joinToString())
        }
        assertEquals(0, (beds.status(headers(bare, credential)).body as List<*>).size, "a refusal reserves nothing")
        val isolated = BedsAvailability("isolated", "ephemeral", "success", "", "")
        assertEquals(403, isolated.status(headers(bare, credential)).statusCode.value())
        assertFalse(isolated.authorizes(headers(null, credential), bare))
    }

    @Test
    @Tag("SCN-020")
    fun aUuidThatIsNotCanonicalIsRefusedEvenWithTheServiceCredential() {
        val beds = shared()
        val uuid = UUID.randomUUID().toString()
        val names = listOf(
            uuid.uppercase(), uuid.replaceFirstChar { 'A' }, uuid.replace("-", ""), "{$uuid}", "urn:uuid:$uuid", " $uuid",
            "$uuid ", "$uuid-x", uuid.dropLast(1), uuid + "0", uuid.replaceFirst('-', '_'), uuid.replaceFirstChar { 'g' },
        )
        for (name in names) {
            assertEquals(403, beds.status(headers(name, credential)).statusCode.value(), name)
            assertEquals(403, beds.assign(headers(name, credential), body).statusCode.value(), name)
            assertFalse(beds.authorizes(headers(null, credential), name), name)
        }
    }

    @Test
    @Tag("SCN-020")
    fun aBareCanonicalUuidTakesOneOfThePlacesOfTheSessionTurns() {
        val beds = limited(1)
        val bare = UUID.randomUUID().toString()
        assertEquals(200, served(beds, bare))
        assertEquals(403, served(beds, session()), "the only place is taken")
        assertEquals(200, served(beds, "run-a"), "a listed turn needs no place")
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
    fun theTurnsStoredBeforeARestartKeepTheirPlaceWhileTheyAreInUse() {
        val store = MemoryRunStore(time)
        val (first, second, third) = List(3) { session() }
        val before = limited(2, store)
        for (run in listOf(first, second)) assertEquals(200, before.assign(headers(run, credential), body).statusCode.value())
        time.pass(Duration.ofMinutes(59))
        for (limit in listOf(2, 1)) {
            val after = limited(limit, store)
            assertEquals(403, served(after, third), "limit $limit")
            assertEquals(listOf(1, 1), listOf(first, second).map { (after.status(headers(it, credential)).body as List<*>).size }, "limit $limit")
        }

        // Stored more than the idle time ago: the turns kept their state, not their places.
        time.pass(Duration.ofMinutes(2))
        val after = limited(2, store)
        assertEquals(200, served(after, third))
        assertEquals(1, (after.status(headers(first, credential)).body as List<*>).size, "an idle turn comes back with its state")
        assertEquals(403, served(after, second), "while there is a place")
    }

    /** No restart and no change of the store frees a place: a turn frees it when nobody uses it for the idle time. */
    @Test
    @Tag("SCN-020")
    fun anIdleSessionTurnFreesItsPlaceAndComesBackWhileThereIsOne() {
        val beds = limited(2)
        val (first, second, third) = List(3) { session() }
        assertEquals(200, beds.assign(headers(first, credential), body).statusCode.value())
        assertEquals(200, served(beds, second))
        assertEquals(403, served(beds, third))

        time.pass(Duration.ofMinutes(30))
        assertEquals(200, served(beds, second), "a use keeps the place for another idle time")
        time.pass(Duration.ofMinutes(31))
        assertEquals(200, served(beds, third), "the place of the idle turn is free")
        assertEquals(403, served(beds, first), "the idle turn needs a free place again")
        assertFalse(beds.authorizes(headers(null, credential), first))

        time.pass(Duration.ofMinutes(31))
        assertEquals(200, beds.assign(headers(first, credential), body).statusCode.value(), "the same key gets the same box")
        assertEquals(1, (beds.status(headers(first, credential)).body as List<*>).size)
        assertEquals(403, served(beds, session()))
    }

    /**
     * The stored turns are listed again when a turn needs a place and the last list is more than a minute old, so the
     * turns another instance stored since take their places here too.
     */
    @Test
    @Tag("SCN-020")
    fun theStoredTurnsAreListedAgainWhenTheListIsOld() {
        val store = MemoryRunStore(time)
        val beds = limited(3, store)
        val other = limited(3, store)
        val (first, second) = List(2) { session() }
        assertEquals(200, served(beds, first))
        for (run in List(2) { session() }) assertEquals(200, other.assign(headers(run, credential), body).statusCode.value())

        time.pass(Duration.ofSeconds(59))
        assertEquals(200, served(beds, second), "the list is recent: it does not have the turns of the other instance")
        time.pass(Duration.ofSeconds(2))
        assertEquals(403, served(beds, session()), "the list now has the turns of the other instance")
        assertEquals(listOf(200, 200), listOf(first, second).map { served(beds, it) }, "the turns in use keep their places")
    }

    @Test
    @Tag("SCN-020")
    fun theIdleTimeIsSixHoursByDefaultAndPositive() {
        val beds = BedsAvailability(
            "shared", "", "", "", credential, BedSimulator(MemoryRunStore(time), Pause {}, 7, true, 10, SimulationMode.SUCCESS), 1,
            clock = time,
        )
        assertEquals(200, served(beds, session()))
        time.pass(Duration.ofHours(6))
        assertEquals(403, served(beds, session()))
        time.pass(Duration.ofSeconds(1))
        assertEquals(200, served(beds, session()))
        for (minutes in listOf(0L, -1L)) assertThrows(IllegalArgumentException::class.java) { limited(1, idleMinutes = minutes) }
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

    /**
     * The console can make Asignaciones name a thousand new turns within minutes, through sessions that each open twenty
     * runs and change their simulator. The limit is then reached, and it is freed without a restart when they stop.
     */
    @Test
    @Tag("SCN-020")
    fun byDefaultAThousandSessionTurnsAreServedAndTheirPlacesComeBackWhenTheyAreIdle() {
        val beds = shared()
        repeat(1000) { assertEquals(200, served(beds, session()), "turn ${it + 1}") }
        assertEquals(403, served(beds, session()))
        time.pass(Duration.ofHours(6))
        assertEquals(403, served(beds, session()))
        time.pass(Duration.ofSeconds(1))
        repeat(1000) { assertEquals(200, served(beds, session()), "turn ${it + 1} after the idle time") }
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
        val memory = MemoryRunStore(time)
        var down = false
        val store = object : RunStore {
            override fun load(run: String): String? = memory.load(run)

            override fun save(run: String, state: String) = memory.save(run, state)

            override fun recent(window: Duration): Map<String, Duration> =
                if (down) throw UncheckedIOException(IOException("database down")) else memory.recent(window)
        }
        val known = session()
        assertEquals(200, limited(10, store).assign(headers(known, credential), body).statusCode.value())
        down = true
        val simulator = BedSimulator(store, Pause {}, 7, true, 10, SimulationMode.SUCCESS)
        val beds = BedsAvailability("shared", "", "", "run-a,run-b", credential, simulator, 10, clock = time)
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

    /**
     * The store measures with its own clock how long ago it saved each turn, and the instance counts that time back from
     * its own clock. A store whose clock is behind or ahead of the one of the instance makes no place shorter or longer.
     */
    @Test
    @Tag("SCN-020")
    fun aStoreWithAnotherClockKeepsThePlacesForTheIdleTimeOfTheInstance() {
        val behind = Time(time.now - Duration.ofMinutes(30))
        val late = MemoryRunStore(behind)
        val (kept, refused) = List(2) { session() }
        assertEquals(200, limited(1, late).assign(headers(kept, credential), body).statusCode.value())
        listOf(time, behind).forEach { it.pass(Duration.ofMinutes(50)) }
        val restarted = limited(1, late)
        assertEquals(403, served(restarted, refused), "the turn saved 50 minutes ago keeps its place")
        assertEquals(200, served(restarted, kept))

        val ahead = Time(time.now + Duration.ofMinutes(30))
        val early = MemoryRunStore(ahead)
        val (idle, next) = List(2) { session() }
        assertEquals(200, limited(1, early).assign(headers(idle, credential), body).statusCode.value())
        listOf(time, ahead).forEach { it.pass(Duration.ofMinutes(5)) }
        val again = limited(1, early)
        assertEquals(403, served(again, next), "the turn saved 5 minutes ago keeps its place")
        listOf(time, ahead).forEach { it.pass(Duration.ofMinutes(60)) }
        assertEquals(200, served(again, next), "the turn idle for 65 minutes has freed its place")
    }

    @Test
    @Tag("SCN-020")
    fun theStoresListTheTurnsSavedWithinAWindow() {
        val memory = MemoryRunStore(time)
        memory.save("run-a", "first")
        val saved = time.now + Duration.ofMinutes(50)
        time.now = saved
        memory.save(session, "second")
        time.pass(Duration.ofMinutes(20))
        assertEquals(mapOf(session to Duration.ofMinutes(20)), memory.recent(Duration.ofHours(1)))
        assertEquals(setOf("run-a", session), memory.recent(Duration.ofMinutes(70)).keys)

        val asked = mutableListOf<List<Any?>>()
        val row = Proxy.newProxyInstance(ResultSet::class.java.classLoader, arrayOf(ResultSet::class.java)) { _, method, arguments ->
            when (method.name to arguments?.single()) {
                "getString" to 1 -> session
                "getLong" to 2 -> 1_200_000L
                else -> throw IllegalArgumentException(method.name)
            }
        } as ResultSet
        val jdbc = Proxy.newProxyInstance(JdbcOperations::class.java.classLoader, arrayOf(JdbcOperations::class.java)) { _, method, arguments ->
            // A varargs call reaches the proxy as one array: flatten it back into the arguments of the call.
            asked += listOf(method.name) + arguments.orEmpty().flatMap { if (it is Array<*>) it.toList() else listOf(it) }
            listOf((arguments!![1] as RowMapper<*>).mapRow(row, 0))
        } as JdbcOperations
        assertEquals(mapOf(session to Duration.ofMinutes(20)), JdbcRunStore(jdbc).recent(Duration.ofHours(6)))
        val call = asked.single()
        assertEquals(
            listOf(
                "query",
                "SELECT run_id, CAST(GREATEST(EXTRACT(EPOCH FROM now() - updated_at), 0) * 1000 AS bigint) FROM beds.run_state " +
                    "WHERE updated_at >= now() - make_interval(secs => ?)",
            ),
            call.take(2),
        )
        assertEquals(21_600.0, call.last())
    }
}
