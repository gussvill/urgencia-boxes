package dev.urgencia.beds

import java.security.MessageDigest
import java.time.Clock
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Value
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RestController

@RestController
class BedsAvailability @Autowired constructor(
    @Value("\${beds.scope:}") private val scope: String,
    @Value("\${beds.store:}") private val store: String,
    @Value("\${beds.scenario:}") private val scenario: String,
    @Value("\${beds.test-run-id:}") private val testRun: String,
    @Value("\${service.beds-token:}") private val token: String,
    private val simulator: BedSimulator,
    @Value("\${beds.session-runs:$DEFAULT_SESSION_RUNS}") private val sessionRuns: Int = DEFAULT_SESSION_RUNS,
    @Value("\${beds.session-idle-minutes:$DEFAULT_SESSION_IDLE_MINUTES}") sessionIdleMinutes: Long = DEFAULT_SESSION_IDLE_MINUTES,
    private val clock: Clock = Clock.systemUTC(),
) {
    constructor(scope: String, store: String, scenario: String, testRun: String, token: String) : this(
        scope, store, scenario, testRun, token,
        BedSimulator(
            MemoryRunStore(), Pause.SYSTEM, BedSimulator.DEFAULT_SEED, true, DEFAULT_CAPACITY,
            SimulationMode.parse(scenario) ?: SimulationMode.NORMAL,
        ),
    )

    /** The turns this instance serves in the shared profile: a comma separated list of well-formed names. */
    private val turns: Set<String> = testRun.split(',').map { it.trim() }.filter { IDENTIFIER.matches(it) }.toSet()

    /** The session turns served here: the stored ones, read at the first request of a session turn, and those taken since. */
    private var sessions: MutableSet<String>? = null
    private val admission = Any()

    init {
        require(sessionRuns >= 0) { "beds.session-runs cannot be negative" }
    }

    /**
     * Whether the shared profile serves [run]: a listed turn, or the turn of a session, which Urgencia names when the
     * session opens it and no deployment can list. Callers check the service credential before, so only a caller with
     * it can take one of the [sessionRuns] places.
     */
    private fun served(run: String): Boolean = run in turns || SESSION_RUN.matches(run) && admits(run)

    /**
     * A session turn already served here keeps its place; a new one takes a free place or is refused. When the stored
     * turns cannot be listed, whether the turn has a place is not known: the [StoreUnavailableException] reaches the
     * route, which answers the 503 of an outage and never the 403 of a turn that is not served.
     */
    private fun admits(run: String): Boolean = synchronized(admission) {
        val known = sessions ?: simulator.runs().filterTo(HashSet()) { SESSION_RUN.matches(it) }.also { sessions = it }
        run in known || known.size < sessionRuns && known.add(run)
    }

    @GetMapping("/estado")
    fun status(@RequestHeader headers: HttpHeaders): ResponseEntity<List<Map<String, String>>> {
        val run = try {
            turn(headers)
        } catch (e: StoreUnavailableException) {
            return storeDown(e)
        } ?: return ResponseEntity.status(403).build()
        val holdings = try {
            simulator.status(run)
        } catch (e: StoreUnavailableException) {
            return storeDown(e)
        }
        if (holdings == null) return ResponseEntity.status(503).build()
        return ResponseEntity.ok(holdings.map { mapOf("paciente_id" to it.patient, "box" to it.box) })
    }

    /**
     * Reserves a box for the patient under the key of the request. Repeating the key returns the same box.
     * Failures follow the mode of the turn: 503 for an outage, 409 for a conflict or for the lack of capacity.
     * Patient and key are any non-empty text of the official schema, up to [MAX_TEXT] characters.
     */
    @PostMapping("/asignar", consumes = [MediaType.APPLICATION_JSON_VALUE])
    fun assign(@RequestHeader headers: HttpHeaders, @RequestBody body: String?): ResponseEntity<Any> {
        val run = try {
            turn(headers)
        } catch (e: StoreUnavailableException) {
            return storeDown(e)
        } ?: return ResponseEntity.status(403).build()
        val fields = JsonBody.parseObject(body)
            ?: return ResponseEntity.status(400).body(JsonBody.error("malformed_request"))
        val patient = fields.text("paciente_id")
        val key = fields.text("clave")
        if (fields.keys != setOf("paciente_id", "clave") || patient == null || key == null) {
            return ResponseEntity.status(422).body(JsonBody.error("invalid_request"))
        }
        val result = try {
            simulator.assign(run, patient, key)
        } catch (e: StoreUnavailableException) {
            return storeDown(e)
        }
        return when (result) {
            is Assignment.Assigned -> ResponseEntity.ok(mapOf("paciente_id" to result.patient, "box" to result.box))
            Assignment.Unavailable -> ResponseEntity.status(503).build()
            Assignment.NoCapacity -> ResponseEntity.status(409).body(JsonBody.error("no_capacity"))
            is Assignment.Conflict -> ResponseEntity.status(409).body(JsonBody.error(result.reason))
        }
    }

    /**
     * A request that is not JSON identifies no reservation: it is a client error and it never reaches the simulator,
     * so it neither reserves nor consumes a draw of the turn. An unauthorized caller still gets a 403.
     */
    @PostMapping("/asignar")
    fun unsupportedMediaType(@RequestHeader headers: HttpHeaders): ResponseEntity<Void> = try {
        ResponseEntity.status(if (turn(headers) != null) 415 else 403).build()
    } catch (e: StoreUnavailableException) {
        storeDown(e)
    }

    /** The store of the turn is down: an outage of the simulator, reported without any detail of the store. */
    private fun <T : Any> storeDown(failure: StoreUnavailableException): ResponseEntity<T> {
        log.warn("{} ({})", failure.message, failure.cause?.javaClass?.simpleName)
        return ResponseEntity.status(503).build()
    }

    /** The service credential of a shared deployment, supplied exactly once. */
    internal fun hasCredential(headers: HttpHeaders): Boolean {
        if (scope != "shared") return false
        val supplied = headers["X-Service-Token"]?.singleOrNull().orEmpty()
        return token.isNotBlank() && MessageDigest.isEqual(token.toByteArray(), supplied.toByteArray())
    }

    /**
     * Whether the credential is valid and [run] is one of the turns served here, as the request headers claim. Throws
     * [StoreUnavailableException] when a session turn may have a place that the store cannot tell.
     */
    internal fun authorizes(headers: HttpHeaders, run: String): Boolean {
        if (!hasCredential(headers)) return false
        val claimed = headers["X-Run-Id"]
        return (claimed == null || claimed.singleOrNull() == run) && served(run)
    }

    /** The turn a request belongs to, or null when it is not allowed to use the public routes. */
    private fun turn(headers: HttpHeaders): String? = when (scope) {
        "shared" -> headers["X-Run-Id"]?.singleOrNull()?.takeIf { hasCredential(headers) && served(it) }
        // The package profile: one scenario per instance, on a private network, with no internal headers.
        "isolated" -> if (store == "ephemeral" && SimulationMode.parse(scenario) != null &&
            token.isEmpty() && testRun.isEmpty() &&
            !headers.containsHeader("X-Service-Token") && !headers.containsHeader("X-Run-Id")
        ) {
            ""
        } else {
            null
        }
        else -> null
    }

    private companion object {
        const val DEFAULT_CAPACITY = 10

        /** Session turns an instance serves unless `beds.session-runs` says otherwise. */
        const val DEFAULT_SESSION_RUNS = 1000

        /** Minutes without any use after which a session turn frees its place, unless `beds.session-idle-minutes` says otherwise. */
        const val DEFAULT_SESSION_IDLE_MINUTES = 360L
        val log: Logger = LoggerFactory.getLogger(BedsAvailability::class.java)

        /** The name a session gives to its turn: `run-` and a random UUID in its canonical lowercase form. */
        val SESSION_RUN = Regex("^run-[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")
    }
}
