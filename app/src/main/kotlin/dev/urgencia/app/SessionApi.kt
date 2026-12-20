package dev.urgencia.app

import jakarta.servlet.http.HttpServletRequest
import java.util.stream.Stream
import org.springframework.beans.factory.ObjectProvider
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseCookie
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestAttribute
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController

@RestController
@RequestMapping("/api/v1")
class SessionApi(
    private val sessions: Sessions,
    private val evidence: ObjectProvider<RunEvidence>,
    private val orders: ObjectProvider<OrderScenarios>,
) {
    @GetMapping("/bootstrap")
    fun bootstrap(request: HttpServletRequest): Map<String, Any> = document(sessions.bootstrap(request.sessionCookie()))

    @PostMapping("/sessions")
    fun open(request: HttpServletRequest, @RequestBody body: Map<String, Any?>): ResponseEntity<Map<String, Any>> {
        if (body.isNotEmpty()) throw ApiFailure(422, "invalid_body")
        val recoveryName = "URGENCY_RECOVERY"
        val proof = request.cookies.orEmpty().filter { it.name == recoveryName }.singleOrNull()?.value
        val opened = sessions.open(request.sessionCookie(), request.single("X-CSRF-Token"), proof)
        fun cookie(name: String, value: String, path: String) =
            ResponseCookie.from(name, value).path(path).httpOnly(true).sameSite("Strict")
                .secure(request.single("Origin").orEmpty().startsWith("https://")).build().toString()
        return ResponseEntity.status(HttpStatus.CREATED)
            .header(HttpHeaders.SET_COOKIE, cookie(SESSION_COOKIE, opened.cookie, "/"), cookie(recoveryName, opened.recovery, "/api/v1/sessions"))
            .body(document(opened.access))
    }

    @PostMapping("/scenarios")
    @ResponseStatus(HttpStatus.CREATED)
    fun scenario(
        request: HttpServletRequest,
        @RequestAttribute(SESSION_ATTRIBUTE) session: StoredSession,
        @RequestBody body: Map<String, Any?>,
    ): Map<String, Any> {
        val scenario = body["scenario"] as? String
        if (scenario == null || body.size != 1) throw ApiFailure(422, "invalid_body")
        val run = sessions.startScenario(session, request.single("Idempotency-Key"), scenario)
        // The scenarios of the orders set Camas for their run after it is open; until then the same key goes on from here.
        if (orders.getIfAvailable()?.prepare(session.digest, run.runId, scenario) == false) throw ApiFailure(503, "assignments_unavailable")
        return document(run)
    }

    /**
     * The evidence of any run of the session, the previous ones too. A run that keeps evidence, as a replay does,
     * reports it. Any other run reports its identity alone, without a result.
     */
    @GetMapping("/runs/{runId}/evidence")
    @OptIn(RequiresOwnedRun::class)
    fun evidence(
        @RequestAttribute(SESSION_ATTRIBUTE) session: StoredSession,
        @PathVariable runId: String,
    ): Map<String, Any?> {
        val run = sessions.ownedRun(session, runId)
        // A bean marked as primary answers alone. Otherwise each service that keeps evidence answers for its own
        // runs and the others answer null.
        val keepers = evidence.getIfUnique()?.let { Stream.of(it) } ?: evidence.orderedStream()
        return keepers.map { it.of(run.runId) }.filter { it != null }.findFirst().orElse(null)
            ?: (document(run) + mapOf("status" to "processing", "mode" to "live", "source" to "scenario"))
    }

    private fun document(access: Access): Map<String, Any> =
        mapOf("csrfToken" to access.csrfToken) + access.run?.let { document(it) }.orEmpty()

    private fun document(run: Run): Map<String, Any> = mapOf("runId" to run.runId, "revision" to run.revision)
}
