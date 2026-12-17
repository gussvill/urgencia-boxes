package dev.urgencia.fixtures.beds

import dev.urgencia.beds.JdbcRunStore
import dev.urgencia.beds.RunState
import jakarta.servlet.http.HttpServletRequest
import java.time.Instant
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

// Each class breaks exactly one architecture rule of the Camas simulator. They sit outside dev.urgencia.beds, so the
// component scan of the service never sees them.

class UsesALibraryOutsideTheStack {
    fun importer(): Any = com.tngtech.archunit.core.importer.ClassFileImporter()
}

class PrintsToTheConsole {
    fun report(text: String) = println(text)
}

class WritesToSystemErr {
    fun report(text: String) = System.err.println(text)
}

class InjectsAField {
    @Autowired
    lateinit var template: JdbcTemplate
}

class DrawsWithJavaUtilRandom {
    fun draw(): Int = java.util.Random(7).nextInt(5)
}

class DrawsWithMathRandom {
    fun draw(): Double = Math.random()
}

class QueriesOutsideTheAdapter(private val jdbc: JdbcTemplate) {
    fun count(): Int? = jdbc.queryForObject("SELECT 1", Int::class.java)
}

@RestController
class ControllerWithJdbc(private val jdbc: JdbcTemplate) {
    fun rows(): Int? = jdbc.queryForObject("SELECT 1", Int::class.java)
}

class SimulatorThatReadsTheRequest {
    fun turn(request: HttpServletRequest): String? = request.getHeader("X-Run-Id")
}

class ReadsTheWallClock {
    fun now(): Instant = Instant.now()
}

class SleepsOutsideThePause {
    fun waitFor(millis: Long) = Thread.sleep(millis)
}

@RestController
@RequestMapping("/internal/v1")
class PrivateControlsInEveryProfile {
    @GetMapping("/fixture")
    fun fixture(): String = "open"
}

class ComparesOutsideTheCredentialChecks {
    fun same(a: String, b: String): Boolean = java.security.MessageDigest.isEqual(a.toByteArray(), b.toByteArray())
}

@RestController
class ControllerThatEditsTheStoredState(private val store: JdbcRunStore) {
    fun reset(run: String) = store.save(run, RunState(dev.urgencia.beds.SimulationMode.SUCCESS).format())
}
