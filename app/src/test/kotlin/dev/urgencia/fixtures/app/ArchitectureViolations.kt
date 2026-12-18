package dev.urgencia.fixtures.app

import dev.urgencia.app.JdbcSessionStore
import dev.urgencia.app.SessionStore
import dev.urgencia.qa.fixtures.foreign.AnotherServiceImplementation
import jakarta.servlet.http.HttpServletRequest
import java.security.MessageDigest
import java.time.Clock
import java.time.Instant
import javax.crypto.Mac
import org.apache.kafka.clients.consumer.ConsumerRecord
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.web.bind.annotation.RestController

// Each class breaks exactly one architecture rule of the Urgencia service, except the positive controls, which follow
// the rule they are named after. They sit outside dev.urgencia.app, so the component scan of the service never sees them.

class UsesALibraryOutsideTheStack {
    fun importer(): Any = com.tngtech.archunit.core.importer.ClassFileImporter()
}

class ReachesAnotherService(private val beds: AnotherServiceImplementation) {
    fun reserve(patient: String): String = beds.reserve(patient)
}

class ReadsKafkaRecordsOutsideTheListener {
    fun key(record: ConsumerRecord<String, String>): String? = record.key()
}

/** Positive control: the adapter named for Kafka may read its records. */
class KafkaAdapter {
    fun key(record: ConsumerRecord<String, String>): String? = record.key()
}

/** Positive control: a rule of the domain computes with plain values. */
class PureRule {
    fun limit(target: Long): Long = 2 * target
}

class RuleThatQueriesAnAdapter(private val store: QueriesOutsideTheAdapter) {
    fun waiting(): Int = store.count() ?: 0
}

class PrintsToTheConsole {
    fun report(text: String) = println(text)
}

class WritesToSystemOut {
    fun report(text: String) = System.out.println(text)
}

class LogsWithJavaUtilLogging {
    fun report(text: String) = java.util.logging.Logger.getLogger("fixture").info(text)
}

class InjectsAField {
    @Autowired
    lateinit var clock: Clock
}

class DrawsWithJavaUtilRandom {
    fun draw(): Int = java.util.Random().nextInt()
}

class DrawsWithKotlinRandom {
    fun draw(): Int = kotlin.random.Random.nextInt()
}

class QueriesOutsideTheAdapter(private val jdbc: JdbcTemplate) {
    fun count(): Int? = jdbc.queryForObject("SELECT 1", Int::class.java)
}

@RestController
class ControllerWithJdbc(private val jdbc: JdbcTemplate) {
    fun rows(): Int? = jdbc.queryForObject("SELECT 1", Int::class.java)
}

class RuleThatReadsTheRequest {
    fun decide(request: HttpServletRequest): Boolean = request.method == "GET"
}

class ReadsTheWallClock {
    fun now(): Instant = Instant.now()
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

class ReachesTheJdbcAdapter(private val store: JdbcSessionStore) {
    fun key(): ByteArray = store.signingKey()
}

@RestController
class ControllerWithTheStore(private val store: SessionStore) {
    fun key(): ByteArray = store.signingKey()
}

class ComparesOutsideTheTokens {
    fun same(expected: String, supplied: String): Boolean = MessageDigest.isEqual(expected.toByteArray(), supplied.toByteArray())
}

class SignsOutsideTheTokens {
    fun mac(): Mac = Mac.getInstance("HmacSHA256")
}

/** Positive control: the fingerprint of a request is a digest, not a secret. */
class FingerprintsARequest {
    fun hash(text: String): ByteArray = MessageDigest.getInstance("SHA-256").digest(text.toByteArray())
}
