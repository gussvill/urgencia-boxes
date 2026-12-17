package dev.urgencia.app

import jakarta.servlet.http.HttpServletRequest
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.stereotype.Component
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

/**
 * The session a request acts for, which is how it reaches its run: the run is the active one of the session.
 * Identity never comes from the request itself, so without a session the routes answer 401.
 */
fun interface RunScope {
    fun sessionOf(request: HttpServletRequest): String?
}

/** The session that the session guard authenticated before the route runs, identified by its digest. */
@Component
class SessionRunScope : RunScope {
    override fun sessionOf(request: HttpServletRequest): String? =
        (request.getAttribute(SESSION_ATTRIBUTE) as? StoredSession)?.digest
}

/**
 * The event routes. Origin, body size, session, token and quotas are checked by the guards of the public boundary
 * before a route runs, and every refusal leaves as an [ApiFailure], so errors and storage failures have the shape
 * and the contract of the rest of the API.
 */
@RestController
@RequestMapping("/api/v1")
class EventsApi(private val processor: EventProcessor, private val scope: RunScope) {
    @PostMapping("/events")
    fun record(request: HttpServletRequest): ResponseEntity<String> {
        val session = scope.sessionOf(request) ?: throw ApiFailure(401, "session_required")
        if (!isJson(request.contentType)) throw ApiFailure(415, "unsupported_media_type")
        val key = request.single("Idempotency-Key")?.takeIf { it.length in 1..256 }
            ?: throw ApiFailure(400, "idempotency_key_required")
        val fields = utf8(request.inputStream.readAllBytes())?.let(EventInput::fields) ?: throw ApiFailure(400, "malformed_body")
        val event = EventInput.event(fields) ?: throw ApiFailure(422, "invalid_event")
        val reply = processor.record(session, key, event)
        return ResponseEntity.status(reply.status).contentType(MediaType.APPLICATION_JSON).body(reply.body)
    }

    @GetMapping("/history")
    fun history(request: HttpServletRequest): ResponseEntity<Map<String, Any?>> {
        val session = scope.sessionOf(request) ?: throw ApiFailure(401, "session_required")
        val document = processor.history(session) ?: throw ApiFailure(401, "session_required")
        return ResponseEntity.ok(document)
    }

    private fun isJson(contentType: String?): Boolean = contentType != null &&
        runCatching { MediaType.parseMediaType(contentType) }.getOrNull()?.let(MediaType.APPLICATION_JSON::equalsTypeAndSubtype) == true

    private fun utf8(bytes: ByteArray): String? = try {
        Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
    } catch (_: CharacterCodingException) {
        null
    }
}
