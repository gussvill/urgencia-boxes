package dev.urgencia.app

import java.io.ByteArrayInputStream
import java.net.Socket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpRequest.BodyPublishers
import java.net.http.HttpResponse
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Base64
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertDoesNotThrow
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Primary
import org.springframework.dao.DataAccessResourceFailureException
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

/**
 * Session rules over HTTP with a controlled clock (SCN-029): ownership, CSRF, expiration and quotas at their exact
 * limits. The Compose suite repeats the scenario against PostgreSQL and the proxy.
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "urgency.allowed-origins=http://127.0.0.1:8080,https://urgency.example",
        "spring.autoconfigure.exclude=org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration," +
            "org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration",
    ],
)
@Import(SessionBoundaryTest.Doubles::class)
class SessionBoundaryTest(
    @Value("\${local.server.port}") private val port: Int,
    @Autowired private val store: MemorySessionStore,
    @Autowired private val clock: ManualClock,
    @Autowired private val limits: SessionLimits,
) {
    class ManualClock : Clock() {
        @Volatile
        private var now = Instant.parse("2026-12-16T03:00:00Z")

        override fun getZone(): ZoneId = ZoneOffset.UTC

        override fun withZone(zone: ZoneId): Clock = this

        override fun instant(): Instant = now

        fun advance(seconds: Long) = advance(Duration.ofSeconds(seconds))

        fun advance(time: Duration) {
            now += time
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    class Doubles {
        @Bean
        @Primary
        fun manualClock() = ManualClock()

        @Bean
        @Primary
        fun memorySessionStore() = MemorySessionStore()

        /** This context has no storage for events, so no run keeps evidence and every run reports its identity. */
        @Bean
        @Primary
        @OptIn(RequiresOwnedRun::class)
        fun noEvidence() = RunEvidence { null }
    }

    private data class Session(val cookie: String, val csrf: String, val run: String)

    private val json = JsonMapper()

    @BeforeEach
    fun startWithFreshBudgets() = clock.advance(86_400)

    private fun send(
        method: String,
        path: String,
        status: Int,
        body: HttpRequest.BodyPublisher = BodyPublishers.noBody(),
        headers: Map<String, String?>,
    ): HttpResponse<String> {
        val request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/api/v1/$path"))
            .timeout(Duration.ofSeconds(10)).method(method, body)
        headers.forEach { (name, value) -> value?.let { request.header(name, it) } }
        val response = HttpClient.newHttpClient().use { it.send(request.build(), HttpResponse.BodyHandlers.ofString()) }
        assertEquals(status, response.statusCode(), "$method $path")
        assertEquals("no-store", response.headers().firstValue("Cache-Control").orElse(null))
        if (status >= 400) assertTrue(Regex("""\{"code":"[a-z_]+"}""").matches(response.body()), response.body())
        return response
    }

    private fun assertDeclared(method: String, path: String, status: Int) {
        val operation = "$method /api/v1/" + path.replace(Regex("^runs/[^/]+"), "runs/{runId}")
        if (operation !in PublicContract.operations) return
        assertNotNull(PublicContract.answer(operation, status), "The contract does not declare $status in $operation")
    }

    private fun get(
        path: String,
        status: Int,
        session: Session? = null,
        extra: Map<String, String> = emptyMap(),
    ): HttpResponse<String> {
        assertDeclared("GET", path, status)
        return send("GET", path, status, headers = extra + ("Cookie" to session?.cookie))
    }

    private fun post(
        path: String,
        status: Int,
        session: Session? = null,
        csrf: String? = session?.csrf,
        origin: String? = ORIGIN,
        body: String = "{}",
        type: String = "application/json",
        key: String? = UUID.randomUUID().toString(),
    ): HttpResponse<String> {
        assertDeclared("POST", path, status)
        val headers = mapOf(
            "Cookie" to session?.cookie, "X-CSRF-Token" to csrf, "Origin" to origin, "Content-Type" to type,
            "Idempotency-Key" to key,
        )
        return send("POST", path, status, BodyPublishers.ofString(body), headers)
    }

    private fun scenario(
        session: Session?,
        status: Int = 201,
        csrf: String? = session?.csrf,
        origin: String? = ORIGIN,
        key: String? = UUID.randomUUID().toString(),
        body: String = EMPTY,
        type: String = "application/json",
    ) = post("scenarios", status, session, csrf, origin, body, type, key)

    private fun HttpResponse<String>.retryAfter(): String? = headers().firstValue("Retry-After").orElse(null)

    private fun withoutStorage(requests: () -> Unit) {
        store.available = false
        try {
            requests()
        } finally {
            store.available = true
        }
    }

    private fun HttpResponse<String>.json(): JsonNode = json.readTree(body())

    private fun HttpResponse<String>.text(name: String): String = json().get(name).asString()

    private fun opening(): String = get("bootstrap", 200).text("csrfToken")

    private fun open(token: String = opening(), previous: Session? = null, origin: String = ORIGIN): Session {
        val response = post("sessions", 201, previous, token, origin)
        val cookie = response.headers().firstValue("Set-Cookie").orElseThrow()
        val secure = if (origin.startsWith("https")) "; Secure" else ""
        assertTrue(Regex("URGENCY_SESSION=[A-Za-z0-9_-]{43}; Path=/$secure; HttpOnly; SameSite=Strict").matches(cookie))
        assertEquals(0, response.json().get("revision").asInt())
        return Session(cookie.substringBefore(';'), response.text("csrfToken"), response.text("runId"))
    }

    private fun assertActive(session: Session, run: String = session.run) {
        val state = get("bootstrap", 200, session)
        assertTrue(state.headers().firstValue("Set-Cookie").isEmpty)
        assertEquals(run, state.text("runId"))
        assertEquals(session.csrf, state.text("csrfToken"))
    }

    private fun assertEnded(session: Session) {
        get("runs/${session.run}/evidence", 401, session)
        scenario(session, 401)
        assertFalse(get("bootstrap", 200, session).json().has("runId"))
    }

    @Test
    fun bootstrapWithoutSessionChangesNothing() {
        val before = store.state
        val response = get("bootstrap", 200)
        assertEquals(listOf("csrfToken"), response.json().propertyNames().toList())
        assertTrue(response.headers().firstValue("Set-Cookie").isEmpty)
        assertEquals(before, store.state)
    }

    @Test
    fun requestsWithoutTokenOrWithForeignOwnerHaveNoEffect() {
        val first = open()
        val second = open()
        val before = store.state
        for (csrf in listOf(null, "", second.csrf, first.csrf + "x", opening())) scenario(first, 403, csrf = csrf)
        for (origin in listOf(null, "null", "https://other.invalid")) scenario(first, 403, origin = origin)
        scenario(null, 401)
        scenario(first.copy(cookie = "URGENCY_SESSION=short"), 401)
        scenario(first.copy(cookie = "${first.cookie}; ${second.cookie}"), 401)
        get("queue", 401)
        get("runs/${second.run}/evidence", 401)
        assertEquals(before, store.state)

        val foreign = get("runs/${second.run}/evidence", 404, first).body()
        assertEquals(foreign, get("runs/run-${UUID.randomUUID()}/evidence", 404, first).body())
        val state = """"status":"processing","mode":"live","source":"scenario""""
        val evidence = """{"runId":"${second.run}","revision":0,$state}"""
        assertEquals(evidence, get("runs/${second.run}/evidence", 200, second).body())
        assertEquals(before.runs, store.state.runs)
        assertActive(first)
        assertActive(second)
    }

    @Test
    fun internalIdentityFromOutsideIsIgnored() {
        val first = open()
        val second = open()
        val forged = mapOf("X-Run-Id" to second.run, "X-Session-Id" to second.cookie, "X-Service-Token" to "any")
        assertEquals(first.run, get("bootstrap", 200, first, forged).text("runId"))
        get("runs/${second.run}/evidence", 404, first, forged)
        get("runs/${second.run}/evidence", 401, extra = forged)
    }

    @Test
    fun openingTokenIsSignedShortLivedAndUsedOnce() {
        val used = opening()
        val expiring = opening()
        clock.advance(299)
        open(used)
        for (token in listOf(null, used, expiring + "x", expiring.replace('.', '-'), "1.2.3")) {
            post("sessions", 403, csrf = token)
        }
        clock.advance(1)
        post("sessions", 403, csrf = expiring)
        for (origin in listOf(null, "https://other.invalid")) post("sessions", 403, csrf = opening(), origin = origin)
        post("sessions", 422, csrf = opening(), body = """{"runId":"mine"}""")
    }

    /** What a client can sign by itself: it chooses the cookie, but it never knows the key of the server. */
    private fun signedByClient(cookie: String, content: String): String {
        val mac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(cookie.toByteArray(), "HmacSHA256")) }
        return Base64.getUrlEncoder().withoutPadding().encodeToString(mac.doFinal(content.toByteArray()))
    }

    @Test
    fun openingsWithoutAServerSignatureNeverReachTheStorage() {
        val session = open()
        val expired = opening()
        clock.advance(300)
        val valid = opening()
        val invented = "invented".padEnd(43, '-')
        val before = store.transactions
        fun rejected() {
            for (content in listOf("csrf", "csrf.$invented")) {
                val csrf = signedByClient(invented, content)
                post("sessions", 403, Session("URGENCY_SESSION=$invented", csrf, "none"))
            }
            for (token in listOf(null, "", "1.2.3", valid + "x", expired)) post("sessions", 403, csrf = token)
            post("sessions", 403, session, valid + "x")
            post("sessions", 403, csrf = valid, origin = null)
        }
        withoutStorage { rejected() }
        rejected()
        assertEquals(before, store.transactions)
        withoutStorage { post("sessions", 503, csrf = valid) }
        open(valid)
    }

    @Test
    fun requestsWithoutASessionCookieNeverReachTheStorage() = withoutStorage {
        scenario(null, 401)
        get("queue", 401)
    }

    @Test
    fun openingsWithTheTokenOfAnEndedSessionNeverWaitForTheGate() {
        val idle = open()
        clock.advance(3_599)
        val revoked = open()
        val current = open(revoked.csrf, revoked)
        val used = opening()
        open(used)
        clock.advance(1)
        val before = store.gates
        for (ended in listOf(revoked, idle)) post("sessions", 403, ended)
        // The active session of the cookie only ends with its own token.
        post("sessions", 403, current, opening())
        assertEquals(before, store.gates)
        // A used token still has a valid signature. Only the gate makes its single use exact.
        post("sessions", 403, csrf = used)
        assertEquals(before + 1, store.gates)
        assertActive(current)
    }

    @Test
    fun everyOpeningFailsWithTheStorageUntilTheServerKeyIsRead() {
        val empty = MemorySessionStore().apply { available = false }
        val sessions = Sessions(empty, clock, limits)
        assertThrows(DataAccessResourceFailureException::class.java) { sessions.bootstrap(null) }
        assertThrows(DataAccessResourceFailureException::class.java) { sessions.open(null, "altered") }
        empty.available = true
        val token = sessions.bootstrap(null).csrfToken
        empty.available = false
        assertNotEquals(token, assertDoesNotThrow { sessions.bootstrap(null) }.csrfToken)
        assertEquals(403, assertThrows(ApiFailure::class.java) { sessions.open(null, "altered") }.status)
        empty.available = true
        sessions.open(null, token)
        assertEquals(1, empty.state.sessions.size)
    }

    @Test
    fun openingWithAnActiveSessionReplacesIt() {
        val previous = open()
        scenario(previous)
        post("sessions", 403, previous, opening())
        val current = open(previous.csrf, previous)
        assertNotEquals(previous.run, current.run)
        assertEnded(previous)
        scenario(current, 403, csrf = previous.csrf)
        get("runs/${previous.run}/evidence", 404, current)
        assertActive(current)
    }

    @Test
    fun sessionCookieIsSecureOnHttps() {
        assertActive(open(origin = "https://urgency.example"))
    }

    @Test
    fun sessionEndsAfterOneHourWithoutActivity() {
        val active = open()
        val idle = open()
        clock.advance(3_599)
        assertActive(active)
        clock.advance(1)
        assertActive(active)
        assertEnded(idle)
    }

    @Test
    fun activityDoesNotExtendASessionBeyondFourHours() {
        val session = open()
        repeat(4) {
            clock.advance(3_599)
            get("runs/${session.run}/evidence", 200, session)
        }
        clock.advance(3)
        assertActive(session)
        clock.advance(1)
        assertEnded(session)
    }

    @Test
    fun openingRemovesExpiredSessions() {
        open()
        clock.advance(3_600)
        val current = open()
        assertEquals(listOf(listOf(current.run)), store.state.runs.values.map { runs -> runs.map { it.runId } })
        assertEquals(1, store.state.sessions.size)
        assertEquals(1, store.state.consumed.size)
    }

    @Test
    fun writeBudgetBelongsToOneSessionAndRenewsAfterAMinute() {
        val busy = open()
        val calm = open()
        val key = UUID.randomUUID().toString()
        val run = scenario(busy, key = key).text("runId")
        repeat(limits.writesPerMinute - 1) { scenario(busy, key = key) }
        assertEquals("60", scenario(busy, 429, key = key).retryAfter())
        assertActive(busy, run)
        scenario(calm)
        clock.advance(Duration.ofMillis(20_500))
        assertEquals("40", scenario(busy, 429, key = key).retryAfter())
        clock.advance(Duration.ofMillis(39_499))
        assertEquals("1", scenario(busy, 429, key = key).retryAfter())
        clock.advance(Duration.ofMillis(1))
        scenario(busy, key = key)
    }

    @Test
    fun runsOfASessionAreLimited() {
        val session = open()
        val last = (2..limits.runsPerSession).map { scenario(session).text("runId") }.last()
        val rejected = scenario(session, 429)
        assertEquals("""{"code":"run_quota"}""", rejected.body())
        assertNull(rejected.retryAfter())
        clock.advance(60)
        scenario(session, 429)
        assertActive(session, last)
        get("runs/${session.run}/evidence", 200, session)
    }

    @Test
    fun newSessionsAreLimitedWithoutAffectingTheOpenOnes() {
        val session = open()
        repeat(limits.openingsPerMinute - 1) { open() }
        val token = opening()
        clock.advance(15)
        val rejected = post("sessions", 429, csrf = token)
        assertEquals("""{"code":"session_quota"}""", rejected.body())
        assertEquals("45", rejected.retryAfter())
        scenario(session)
        clock.advance(45)
        open(token)
    }

    @Test
    fun aRetriedActionReturnsItsFirstResult() {
        val first = open()
        val second = open()
        val key = UUID.randomUUID().toString()
        val created = scenario(first, key = key).body()
        val latest = scenario(first).text("runId")
        assertEquals(created, scenario(first, key = key).body())
        scenario(first, 409, key = key, body = """{"scenario":"queue"}""")
        assertNotEquals(created, scenario(second, key = key).body())
        assertActive(first, latest)
    }

    @Test
    fun invalidActionsCreateNothing() {
        val session = open()
        val runs = store.state.runs
        for (key in listOf(null, "", "k".repeat(257))) scenario(session, 400, key = key)
        for (body in listOf("", "{\"scenario\":", "null")) scenario(session, 400, body = body)
        for (body in listOf("{}", """{"scenario":7}""", """{"scenario":"unknown"}""", """{"scenario":"empty","a":1}""")) {
            scenario(session, 422, body = body)
        }
        scenario(session, 415, type = "text/plain")
        val chunked = BodyPublishers.ofInputStream { ByteArrayInputStream(EMPTY.toByteArray()) }
        val headers = mapOf("Cookie" to session.cookie, "X-CSRF-Token" to session.csrf, "Origin" to ORIGIN)
        send("POST", "scenarios", 413, chunked, headers)
        send("DELETE", "scenarios", 405, headers = headers)
        assertEquals("""{"code":"not_found"}""", get("unknown", 404, session).body())
        assertEquals(runs, store.state.runs)
    }

    @Test
    fun theBodyLimitIsExactAndBelongsToTheRoute() {
        val session = open()
        scenario(session, body = EMPTY.padEnd(16_384))
        assertEquals("""{"code":"payload_too_large"}""", scenario(session, 413, body = EMPTY.padEnd(16_385)).body())

        // The bytes are not a file of events: 422 means that the size was accepted and the file was read.
        val request = PublicContract.operations.getValue("POST /api/v1/imports")
        val most = PublicContract.at(request, "requestBody", "content", "application/x-ndjson", "schema", "x-max-bytes")
        val headers = mapOf("Cookie" to session.cookie, "X-CSRF-Token" to session.csrf, "Origin" to ORIGIN)
        for (size in listOf(16_385, most as Int)) {
            val upload = headers + mapOf(
                "Content-Type" to "application/x-ndjson", "Idempotency-Key" to UUID.randomUUID().toString(),
            )
            send("POST", "imports", 422, BodyPublishers.ofByteArray(ByteArray(size)), upload)
        }
        // Only the declared size travels, because the answer does not wait for the body.
        Socket("127.0.0.1", port).use { socket ->
            socket.soTimeout = 10_000
            val lines = listOf("POST /api/v1/imports HTTP/1.1", "Host: 127.0.0.1", "Content-Length: ${most + 1}") +
                headers.map { (name, value) -> "$name: $value" }
            socket.getOutputStream().write(lines.joinToString("\r\n", postfix = "\r\n\r\n").toByteArray())
            assertEquals("HTTP/1.1 413", socket.getInputStream().bufferedReader().readLine().take(12))
        }
    }

    @Test
    fun storageFailureIsReportedWithoutDetails() {
        val session = open()
        withoutStorage {
            assertEquals("""{"code":"storage_unavailable"}""", get("bootstrap", 503, session).body())
            get("runs/${session.run}/evidence", 503, session)
            scenario(session, 503)
        }
    }

    private companion object {
        const val ORIGIN = "http://127.0.0.1:8080"
        const val EMPTY = """{"scenario":"empty"}"""
    }
}

/** Immutable state, so that a failed transaction leaves no trace. The Compose suite covers the PostgreSQL storage. */
class MemorySessionStore : SessionStore {
    data class State(
        val openings: Budget = Budget(Instant.EPOCH, 0),
        val consumed: Map<String, Instant> = emptyMap(),
        val sessions: Map<String, StoredSession> = emptyMap(),
        val runs: Map<String, List<Run>> = emptyMap(),
        val actions: Map<Pair<String, String>, RecordedAction> = emptyMap(),
        val replacements: Map<String, Pair<String, Instant>> = emptyMap(),
    )

    private val key = ByteArray(32) { it.toByte() }

    @Volatile
    var available = true

    @Volatile
    var state = State()
        private set

    /** Transactions asked for, also while the storage is not available. */
    @Volatile
    var transactions = 0
        private set

    /** Times that the gate of the openings was locked. */
    @Volatile
    var gates = 0
        private set

    @Synchronized
    override fun <T> transaction(work: () -> T): T {
        transactions++
        if (!available) throw DataAccessResourceFailureException("Connection to jdbc:postgresql://db:5432 refused")
        val before = state
        return try {
            work()
        } catch (failure: RuntimeException) {
            state = before
            throw failure
        }
    }

    override fun signingKey(): ByteArray = key

    override fun lockOpenings(): Budget = state.openings.also { gates++ }

    override fun saveOpenings(openings: Budget) {
        state = state.copy(openings = openings)
    }

    override fun consume(opening: Opening): Boolean {
        if (opening.nonce in state.consumed) return false
        state = state.copy(consumed = state.consumed + (opening.nonce to opening.expiresAt))
        return true
    }

    override fun findSession(digest: String): StoredSession? = state.sessions[digest]

    override fun lockSession(digest: String): StoredSession? = findSession(digest)

    override fun addSession(session: StoredSession) = saveSession(session)

    override fun saveSession(session: StoredSession) {
        state = state.copy(sessions = state.sessions + (session.digest to session))
    }

    override fun removeSession(digest: String) {
        state = state.copy(
            sessions = state.sessions - digest,
            runs = state.runs - digest,
            actions = state.actions.filterKeys { it.first != digest },
            replacements = state.replacements.filterValues { it.first != digest },
        )
    }

    override fun transfer(previous: String, replacement: String, repeatUntil: Instant) {
        state = state.copy(
            replacements = state.replacements.mapValues { (_, it) -> if (it.first == previous) it.copy(first = replacement) else it } +
                (previous to (replacement to repeatUntil)),
            runs = state.runs + (replacement to state.runs.getValue(previous)),
            actions = state.actions.mapKeys { (key, _) -> if (key.first == previous) replacement to key.second else key },
        )
        removeSession(previous)
    }

    override fun lockReplacement(previous: String, now: Instant): StoredSession? =
        state.replacements[previous]?.takeIf { it.second > now }?.let { lockSession(it.first) }

    override fun removeExpired(lastSeen: Instant, opened: Instant, now: Instant, retainSince: Instant) {
        state.sessions.values.filter {
            (it.lastSeenAt <= lastSeen || it.openedAt <= opened) &&
                (it.lastSeenAt <= retainSince || state.runs[it.digest].orEmpty().none { run -> run.revision > 0 })
        }
            .forEach { removeSession(it.digest) }
        state = state.copy(
            consumed = state.consumed.filterValues { it > now }, replacements = state.replacements.filterValues { it.second > now },
        )
    }

    override fun activeRun(digest: String): Run = state.runs.getValue(digest).maxBy { it.ordinal }

    override fun ownedRun(digest: String, runId: String): Run? = state.runs[digest].orEmpty().find { it.runId == runId }

    override fun addRun(digest: String, run: Run) {
        state = state.copy(runs = state.runs + (digest to state.runs[digest].orEmpty() + run))
    }

    override fun recordedAction(digest: String, key: String): RecordedAction? = state.actions[digest to key]

    override fun recordAction(digest: String, key: String, action: RecordedAction) {
        state = state.copy(actions = state.actions + ((digest to key) to action))
    }
}
