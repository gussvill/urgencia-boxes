package dev.urgencia.fixtures.assignments

import jakarta.servlet.http.HttpServletRequest
import java.time.LocalDateTime
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.web.bind.annotation.RestController

// Each class breaks exactly one architecture rule of the Asignaciones service. They sit outside
// dev.urgencia.assignments, so the component scan of the service never sees them.

class UsesALibraryOutsideTheStack {
    fun importer(): Any = com.tngtech.archunit.core.importer.ClassFileImporter()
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

class EngineThatReadsTheRequest {
    fun operation(request: HttpServletRequest): String? = request.getHeader("Idempotency-Key")
}

class ReadsTheWallClock {
    fun now(): LocalDateTime = LocalDateTime.now()
}

class ReadsTheSystemTime {
    fun now(): Long = System.currentTimeMillis()
}

class HashesOutsideTheCredentialFilter {
    fun hash(text: String): ByteArray = java.security.MessageDigest.getInstance("SHA-256").digest(text.toByteArray())
}
