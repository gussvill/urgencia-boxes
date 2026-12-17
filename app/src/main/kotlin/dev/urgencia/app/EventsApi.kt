package dev.urgencia.app

import jakarta.servlet.http.HttpServletRequest
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.ObjectProvider
import org.springframework.dao.DataAccessException
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.transaction.TransactionException
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

/**
 * The run a request acts on: the active run of its authenticated session. Identity never comes from the request
 * itself, so without a scope the routes answer 401. The session layer provides the only implementation.
 */
fun interface RunScope {
    fun runOf(request: HttpServletRequest): String?
}

@RestController
@RequestMapping("/api/v1")
class EventsApi(private val processor: EventProcessor, private val scopes: ObjectProvider<RunScope>) {
    private val log = LoggerFactory.getLogger(javaClass)

    @PostMapping("/events")
    fun record(request: HttpServletRequest): ResponseEntity<String> {
        val run = runOf(request) ?: return failure(401, "session_required")
        if (!isJson(request.contentType)) return failure(415, "unsupported_media_type")
        val key = request.getHeaders("Idempotency-Key").toList().singleOrNull()?.takeIf { it.length in 1..256 }
            ?: return failure(400, "idempotency_key_required")
        val bytes = request.inputStream.readNBytes(MAX_BODY + 1)
        if (bytes.size > MAX_BODY) return failure(413, "payload_too_large")
        val fields = utf8(bytes)?.let(EventInput::fields) ?: return failure(400, "malformed_body")
        val event = EventInput.event(fields) ?: return failure(422, "invalid_event")
        return reply(processor.record(run, key, event))
    }

    @GetMapping("/history")
    fun history(request: HttpServletRequest): ResponseEntity<Any> {
        val run = runOf(request) ?: return ResponseEntity.status(401).contentType(MediaType.APPLICATION_JSON).body(
            mapOf("code" to "session_required"),
        )
        return ResponseEntity.ok(processor.history(run))
    }

    // The detail of a storage failure can quote data, so it is logged by type only.
    @ExceptionHandler(DataAccessException::class, TransactionException::class)
    fun storage(error: RuntimeException): ResponseEntity<String> {
        log.error("Event storage failed: {}", error.javaClass.simpleName)
        return failure(503, "storage_unavailable")
    }

    private fun runOf(request: HttpServletRequest): String? = scopes.getIfAvailable()?.runOf(request)

    private fun isJson(contentType: String?): Boolean = contentType != null &&
        runCatching { MediaType.parseMediaType(contentType) }.getOrNull()?.let(MediaType.APPLICATION_JSON::equalsTypeAndSubtype) == true

    private fun utf8(bytes: ByteArray): String? = try {
        Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
    } catch (_: CharacterCodingException) {
        null
    }

    private fun reply(reply: Reply): ResponseEntity<String> =
        ResponseEntity.status(reply.status).contentType(MediaType.APPLICATION_JSON).body(reply.body)

    private fun failure(status: Int, code: String): ResponseEntity<String> =
        reply(Reply(status, """{"code":"$code"}"""))

    private companion object {
        const val MAX_BODY = 16 * 1024
    }
}
