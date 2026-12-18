package dev.urgencia.fixtures.assignments

import dev.urgencia.assignments.AssignmentStore
import dev.urgencia.assignments.JdbcAssignmentStore
import dev.urgencia.qa.fixtures.foreign.AnotherServiceImplementation
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig
import jakarta.servlet.http.HttpServletRequest
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.security.MessageDigest
import java.time.Clock
import java.time.Instant
import java.time.LocalDateTime
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.web.bind.annotation.RestController

// Each class breaks exactly one architecture rule of the Asignaciones service, except the positive controls, which
// follow the rule they are named after. They sit outside dev.urgencia.assignments, so the component scan of the
// service never sees them.

class UsesALibraryOutsideTheStack {
    fun importer(): Any = com.tngtech.archunit.core.importer.ClassFileImporter()
}

class ReachesAnotherService(private val beds: AnotherServiceImplementation) {
    fun reserve(patient: String): String = beds.reserve(patient)
}

class BreaksCircuitsOutsideTheAdapter {
    fun settings(): CircuitBreakerConfig = CircuitBreakerConfig.custom().build()
}

/** Positive control: the adapter named for Resilience4j may build its settings. */
class CircuitAdapter {
    fun settings(): CircuitBreakerConfig = CircuitBreakerConfig.custom().build()
}

class CallsCamasOutsideTheGateway {
    fun request(): HttpRequest = HttpRequest.newBuilder(URI.create("http://beds:8081/estado")).build()
}

/** Positive control: the gateway named for HTTP may call the bed system. */
class HttpGateway(private val client: HttpClient) {
    fun client(): HttpClient = client
}

/** Positive control: a rule of the domain counts with plain values. */
class PureRule {
    fun retries(attempts: Int): Int = maxOf(0, attempts - 1)
}

class RuleThatQueriesAnAdapter(private val store: QueriesOutsideAnAdapter) {
    fun pending(): Int = store.count() ?: 0
}

class PrintsToTheConsole {
    fun report(text: String) = print(text)
}

class InjectsAField {
    @Autowired
    lateinit var template: JdbcTemplate
}

class DrawsWithKotlinRandom {
    fun draw(): Long = kotlin.random.Random.nextLong()
}

class QueriesOutsideAnAdapter(private val jdbc: JdbcTemplate) {
    fun count(): Int? = jdbc.queryForObject("SELECT 1", Int::class.java)
}

@RestController
class ControllerWithJdbc(private val jdbc: JdbcTemplate) {
    fun rows(): Int? = jdbc.queryForObject("SELECT 1", Int::class.java)
}

@RestController
class ControllerWithTheStore(private val store: AssignmentStore) {
    fun store(): Any = store
}

class ReachesTheJdbcAdapter(private val store: JdbcAssignmentStore) {
    fun store(): Any = store
}

class EngineThatReadsTheRequest {
    fun operation(request: HttpServletRequest): String? = request.getHeader("Idempotency-Key")
}

class ReadsTheWallClock {
    fun now(): LocalDateTime = LocalDateTime.now()
}

class ReadsTheSystemTime {
    fun now(): Long = System.currentTimeMillis()
}

class UsesASystemClockAfterItIsBuilt {
    fun now(): Instant = Clock.systemUTC().instant()
}

class ReadsTheMonotonicClock {
    fun elapsed(since: Long): Long = System.nanoTime() - since
}

/** Positive control: the clock is injected and only defaults to the system clock when the class is built. */
class InjectsTheClockWithASystemDefault(private val clock: Clock = Clock.systemUTC()) {
    fun now(): Instant = clock.instant()
}

class ComparesOutsideTheCredentialFilter {
    fun same(expected: String, supplied: String): Boolean = MessageDigest.isEqual(expected.toByteArray(), supplied.toByteArray())
}

/** Positive control: the fingerprint of an operation is a digest, not a secret. */
class FingerprintsAnOperation {
    fun hash(text: String): ByteArray = MessageDigest.getInstance("SHA-256").digest(text.toByteArray())
}
