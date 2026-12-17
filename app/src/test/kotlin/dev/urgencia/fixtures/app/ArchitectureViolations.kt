package dev.urgencia.fixtures.app

import dev.urgencia.app.JdbcSessionStore
import dev.urgencia.app.SessionStore
import jakarta.servlet.http.HttpServletRequest
import java.security.MessageDigest
import java.time.Clock
import java.time.Instant
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.web.bind.annotation.RestController

// Each class breaks exactly one architecture rule of the Urgencia service. They sit outside dev.urgencia.app, so the
// component scan of the service never sees them.

class UsesALibraryOutsideTheStack {
    fun importer(): Any = com.tngtech.archunit.core.importer.ClassFileImporter()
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

class ReachesTheJdbcAdapter(private val store: JdbcSessionStore) {
    fun key(): ByteArray = store.signingKey()
}

@RestController
class ControllerWithTheStore(private val store: SessionStore) {
    fun key(): ByteArray = store.signingKey()
}

class HashesOutsideTheTokens {
    fun hash(text: String): ByteArray = MessageDigest.getInstance("SHA-256").digest(text.toByteArray())
}
