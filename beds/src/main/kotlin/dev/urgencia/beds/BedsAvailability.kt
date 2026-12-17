package dev.urgencia.beds

import java.security.MessageDigest
import org.springframework.beans.factory.annotation.Value
import org.springframework.http.HttpHeaders
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RestController

@RestController
class BedsAvailability(
    @Value("\${beds.scope:}") private val scope: String,
    @Value("\${beds.store:}") private val store: String,
    @Value("\${beds.scenario:}") private val scenario: String,
    @Value("\${beds.test-run-id:}") private val testRun: String,
    @Value("\${service.beds-token:}") private val token: String,
) {
    @GetMapping("/estado")
    fun status(@RequestHeader headers: HttpHeaders): ResponseEntity<List<Map<String, String>>> =
        if (allowed(headers)) ResponseEntity.ok(emptyList()) else ResponseEntity.status(403).build()

    // Until reservations exist, an authorized request cannot create a successful assignment.
    @PostMapping("/asignar")
    fun unavailable(@RequestHeader headers: HttpHeaders): ResponseEntity<Void> =
        ResponseEntity.status(if (allowed(headers)) 503 else 403).build()

    private fun allowed(headers: HttpHeaders): Boolean = when (scope) {
        "shared" -> {
            // The startup probe is opt-in, with no implicit run or fallback to isolated mode.
            val supplied = headers["X-Service-Token"]?.singleOrNull().orEmpty()
            token.isNotBlank() && MessageDigest.isEqual(token.toByteArray(), supplied.toByteArray()) &&
                testRun == "ops-startup" && headers["X-Run-Id"]?.singleOrNull() == testRun
        }
        "isolated" -> store == "ephemeral" && scenario == "success" &&
            token.isEmpty() && testRun.isEmpty() &&
            !headers.containsHeader("X-Service-Token") && !headers.containsHeader("X-Run-Id")
        else -> false
    }
}
