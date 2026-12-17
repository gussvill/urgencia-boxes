package dev.urgencia.app

import jakarta.servlet.http.HttpServletRequest
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.ObjectProvider
import org.springframework.dao.DataAccessException
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.transaction.TransactionException
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

/**
 * Opens a new run for the session and makes it the active one. The session layer provides the only implementation,
 * and answers null when the request has no session.
 */
fun interface RunOpening {
    fun open(request: HttpServletRequest): String?
}

/** The import of a JSONL day into a new replay run, and the evidence of the run of the session. */
@RestController
@RequestMapping("/api/v1")
class ImportApi(
    private val service: ReplayService,
    private val scopes: ObjectProvider<RunScope>,
    private val openings: ObjectProvider<RunOpening>,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    /**
     * The whole file is checked before any run is opened, so a file that cannot be imported leaves the active run
     * of the session as it was.
     */
    @PostMapping("/imports")
    fun import(request: HttpServletRequest): ResponseEntity<String> {
        scopes.getIfAvailable()?.runOf(request) ?: return failure(401, "session_required")
        if (!isNdjson(request.contentType)) return failure(415, "unsupported_media_type")
        request.getHeaders("Idempotency-Key").toList().singleOrNull()?.takeIf { it.length in 1..256 }
            ?: return failure(400, "idempotency_key_required")
        val bytes = request.inputStream.readNBytes(MAX_BODY + 1)
        service.check(bytes)?.let { return reply(it) }
        val run = openings.getIfAvailable()?.open(request) ?: return failure(401, "session_required")
        return reply(service.import(run, bytes))
    }

    /** Only the run the session has active can be read, and only through its own identifier. */
    @GetMapping("/runs/{runId}/evidence")
    fun evidence(@PathVariable runId: String, request: HttpServletRequest): ResponseEntity<String> {
        val active = scopes.getIfAvailable()?.runOf(request) ?: return failure(401, "session_required")
        if (runId != active || !identifier.matches(runId)) return failure(404, "evidence_not_found")
        return reply(service.evidence(runId))
    }

    // The detail of a storage failure can quote data, so it is logged by type only.
    @ExceptionHandler(DataAccessException::class, TransactionException::class)
    fun storage(error: RuntimeException): ResponseEntity<String> {
        log.error("Import storage failed: {}", error.javaClass.simpleName)
        return failure(503, "storage_unavailable")
    }

    private fun isNdjson(contentType: String?): Boolean = contentType != null &&
        runCatching { MediaType.parseMediaType(contentType) }.getOrNull()?.let(NDJSON::equalsTypeAndSubtype) == true

    private fun reply(reply: Reply): ResponseEntity<String> =
        ResponseEntity.status(reply.status).contentType(MediaType.APPLICATION_JSON).body(reply.body)

    private fun failure(status: Int, code: String): ResponseEntity<String> =
        reply(Reply(status, """{"code":"$code"}"""))

    private companion object {
        const val MAX_BODY = 2 * 1024 * 1024
        val NDJSON = MediaType("application", "x-ndjson")
        val identifier = Regex("[A-Za-z0-9_-]+")
    }
}
