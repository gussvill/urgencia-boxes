package dev.urgencia.app

import jakarta.servlet.http.HttpServletRequest
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

/**
 * The import of a JSONL day into a new replay run of the session. The evidence of that run is read through the route
 * of the session layer, like the evidence of every run. The guards of the public boundary check the origin, the size
 * of the body, the session, the token and the quotas before the route runs, and every refusal leaves as an
 * [ApiFailure]. The file is checked and read in the same transaction that opens the run, so a file that cannot be
 * imported leaves the active run of the session as it was.
 */
@RestController
@RequestMapping("/api/v1")
class ImportApi(private val service: ReplayService, private val scope: RunScope) {
    @PostMapping("/imports")
    fun import(request: HttpServletRequest): ResponseEntity<String> {
        val session = scope.sessionOf(request) ?: throw ApiFailure(401, "session_required")
        if (!isNdjson(request.contentType)) throw ApiFailure(415, "unsupported_media_type")
        val key = request.single("Idempotency-Key")?.takeIf { it.length in 1..256 }
            ?: throw ApiFailure(400, "idempotency_key_required")
        val reply = service.import(session, key, request.inputStream.readAllBytes())
        return ResponseEntity.status(reply.status).contentType(MediaType.APPLICATION_JSON).body(reply.body)
    }

    private fun isNdjson(contentType: String?): Boolean = contentType != null &&
        runCatching { MediaType.parseMediaType(contentType) }.getOrNull()?.let(NDJSON::equalsTypeAndSubtype) == true

    private companion object {
        val NDJSON = MediaType("application", "x-ndjson")
    }
}
