package dev.urgencia.beds

import java.util.UUID
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.http.HttpHeaders

/**
 * The turns of real sessions are named by Urgencia when a session opens them, so no deployment can list them. The
 * shared profile serves them too, but only to a caller with the service credential; any other name is refused unless
 * the deployment lists it.
 */
class BedsSessionRunTest {
    private val credential = "synthetic-credential"
    private val body = """{"paciente_id":"PAC-103","clave":"op-21"}"""
    private val session = "run-" + UUID.randomUUID()

    private fun shared(runs: String = "run-a,run-b") = BedsAvailability(
        "shared", "", "", runs, credential,
        BedSimulator(MemoryRunStore(), Pause {}, 7, true, 10, SimulationMode.SUCCESS),
    )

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
}
