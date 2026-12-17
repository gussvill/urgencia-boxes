package dev.urgencia.app

import jakarta.servlet.http.HttpServletRequest
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

/**
 * The queue and the alerts of the run of the session, and the advance of its clock. Origin, body size, session, token
 * and quotas are checked by the guards of the public boundary before a route runs, and every refusal leaves as an
 * [ApiFailure], so errors and storage failures have the shape and the contract of the rest of the API.
 */
@RestController
@RequestMapping("/api/v1")
class QueueApi(private val service: QueueService, private val scope: RunScope) {
    @GetMapping("/queue")
    fun queue(request: HttpServletRequest): ResponseEntity<Map<String, Any?>> =
        ResponseEntity.ok(service.queue(sessionOf(request)) ?: throw ApiFailure(401, "session_required"))

    @GetMapping("/alerts")
    fun alerts(request: HttpServletRequest): ResponseEntity<Map<String, Any?>> =
        ResponseEntity.ok(service.alerts(sessionOf(request)) ?: throw ApiFailure(401, "session_required"))

    /** The checks run in the order the contract lists them: session, media type, key, shape, then the seconds. */
    @PostMapping("/clock/advance")
    fun advance(request: HttpServletRequest): ResponseEntity<String> {
        val session = sessionOf(request)
        if (!isJson(request.contentType)) throw ApiFailure(415, "unsupported_media_type")
        val key = request.single("Idempotency-Key")?.takeIf { it.length in 1..256 }
            ?: throw ApiFailure(400, "idempotency_key_required")
        val fields = utf8(request.inputStream.readAllBytes())?.let(EventInput::fields) ?: throw ApiFailure(400, "malformed_body")
        val reply = service.advance(session, key, seconds(fields))
        return ResponseEntity.status(reply.status).contentType(MediaType.APPLICATION_JSON).body(reply.body)
    }

    private fun sessionOf(request: HttpServletRequest): String = scope.sessionOf(request) ?: throw ApiFailure(401, "session_required")

    // Only a body of exactly one whole number of seconds counts; anything else leaves the service to refuse it.
    private fun seconds(fields: Map<String, Any?>): Long? {
        if (fields.keys != setOf("seconds")) return null
        return when (val value = fields["seconds"]) {
            is Int -> value.toLong()
            is Long -> value
            else -> null
        }
    }

    private fun isJson(contentType: String?): Boolean = contentType != null &&
        runCatching { MediaType.parseMediaType(contentType) }.getOrNull()?.let(MediaType.APPLICATION_JSON::equalsTypeAndSubtype) == true

    private fun utf8(bytes: ByteArray): String? = try {
        Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
    } catch (_: CharacterCodingException) {
        null
    }
}
