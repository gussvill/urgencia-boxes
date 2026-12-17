package dev.urgencia.app

import jakarta.servlet.http.HttpServletRequest
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import org.slf4j.LoggerFactory
import org.springframework.dao.DataAccessException
import org.springframework.http.CacheControl
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.transaction.TransactionException
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

/** What every route of the orders shares: the reading of a body and the shape of an answer. */
internal object OrderRoutes {
    private const val MAX_BODY = 16 * 1024
    private val identifier = Regex("[A-Za-z0-9_-]{1,128}")

    fun identifier(value: Any?): String? = (value as? String)?.takeIf(identifier::matches)

    fun isJson(contentType: String?): Boolean = contentType != null &&
        runCatching { MediaType.parseMediaType(contentType) }.getOrNull()?.let(MediaType.APPLICATION_JSON::equalsTypeAndSubtype) == true

    /** The single key of the action, or null when there is none, more than one or one out of its limits. */
    fun key(request: HttpServletRequest): String? =
        request.getHeaders("Idempotency-Key").toList().singleOrNull()?.takeIf { it.length in 1..256 }

    /** The body, or null when it is longer than any valid request. */
    fun body(request: HttpServletRequest): ByteArray? = request.inputStream.readNBytes(MAX_BODY + 1).takeIf { it.size <= MAX_BODY }

    /** One JSON object without repeated keys, or null. */
    fun fields(bytes: ByteArray): Map<String, Any?>? = try {
        EventInput.fields(Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString())
    } catch (_: CharacterCodingException) {
        null
    }

    fun reply(reply: Reply): ResponseEntity<String> = ResponseEntity.status(reply.status).cacheControl(CacheControl.noStore()).let {
        if (reply.body.isEmpty()) it.build() else it.contentType(MediaType.APPLICATION_JSON).body(reply.body)
    }

    fun failure(status: Int, code: String): ResponseEntity<String> = reply(Reply(status, "{\"code\":\"$code\"}"))
}

/**
 * The orders of the run of the session and the controls of a person. The checks run in the order the contract lists
 * them: session, media type, key, size, body, shape. Nothing of the request names the run: it is the one of the session.
 */
@RestController
@RequestMapping("/api/v1")
class OrdersApi(private val service: OrderService, private val scope: RunScope) {
    private val log = LoggerFactory.getLogger(javaClass)

    @PostMapping("/dispatches")
    fun dispatch(request: HttpServletRequest): ResponseEntity<String> = write(request) { session, key, fields ->
        val expectedRunId = OrderRoutes.identifier(fields["expectedRunId"])
        val expectedRevision = when (val value = fields["expectedRevision"]) {
            is Int -> value.toLong()
            is Long -> value
            else -> null
        }
        val valid = fields.keys == setOf("expectedRunId", "expectedRevision") && expectedRunId != null &&
            expectedRevision != null && expectedRevision >= 0
        if (valid) service.dispatch(session, key, requireNotNull(expectedRunId), requireNotNull(expectedRevision)) else null
    }

    @GetMapping("/dispatches/{operationId}")
    fun order(@PathVariable("operationId") operationId: String, request: HttpServletRequest): ResponseEntity<String> {
        val session = sessionOf(request) ?: return OrderRoutes.failure(401, "session_required")
        val known = OrderRoutes.identifier(operationId) ?: return OrderRoutes.failure(404, "not_found")
        return OrderRoutes.reply(service.order(session, known))
    }

    /** A reauthorization names its order and its closure; any other action names neither. */
    @PostMapping("/control")
    fun control(request: HttpServletRequest): ResponseEntity<String> = write(request) { session, key, fields ->
        val action = fields["action"] as? String
        val operationId = OrderRoutes.identifier(fields["operationId"])
        val closureId = OrderRoutes.identifier(fields["closureId"])
        val valid = when (action) {
            "reauthorize" -> fields.keys == setOf("action", "operationId", "closureId") && operationId != null && closureId != null
            in ACTIONS -> fields.keys == setOf("action")
            else -> false
        }
        if (valid) service.control(session, key, requireNotNull(action), operationId, closureId) else null
    }

    /** The mode that closes a key names its order; any other mode names none. */
    @PostMapping("/simulation")
    fun simulation(request: HttpServletRequest): ResponseEntity<String> = write(request) { session, key, fields ->
        val mode = fields["mode"] as? String
        val operationId = OrderRoutes.identifier(fields["operationId"])
        val valid = when (mode) {
            CLOSURE -> fields.keys == setOf("mode", "operationId") && operationId != null
            in MODES -> fields.keys == setOf("mode")
            else -> false
        }
        if (valid) service.simulate(session, key, requireNotNull(mode), operationId) else null
    }

    /** Runs the checks every write shares. [act] returns null when the body does not have the shape of its route. */
    private fun write(request: HttpServletRequest, act: (String, String, Map<String, Any?>) -> Reply?): ResponseEntity<String> {
        val session = sessionOf(request) ?: return OrderRoutes.failure(401, "session_required")
        if (!OrderRoutes.isJson(request.contentType)) return OrderRoutes.failure(415, "unsupported_media_type")
        val key = OrderRoutes.key(request) ?: return OrderRoutes.failure(400, "idempotency_key_required")
        val bytes = OrderRoutes.body(request) ?: return OrderRoutes.failure(413, "payload_too_large")
        val fields = OrderRoutes.fields(bytes) ?: return OrderRoutes.failure(400, "malformed_body")
        return act(session, key, fields)?.let(OrderRoutes::reply) ?: OrderRoutes.failure(422, "invalid_request")
    }

    // The detail of a storage failure can quote data, so it is logged by type only.
    @ExceptionHandler(DataAccessException::class, TransactionException::class)
    fun storage(error: RuntimeException): ResponseEntity<String> {
        log.error("Order storage failed: {}", error.javaClass.simpleName)
        return OrderRoutes.failure(503, "storage_unavailable")
    }

    private fun sessionOf(request: HttpServletRequest): String? = scope.sessionOf(request)

    private companion object {
        val ACTIONS = setOf("pause", "resume", "outage", "restore", "reconcile")
        const val CLOSURE = "sealed_absent"
        val MODES = setOf("success", "fail_twice", "offline", "lost_reply", "normal", "no_capacity")
    }
}

/**
 * The private routes that Asignaciones calls. The credential of the service is checked before routing, so only
 * Asignaciones reaches them; they still check everything else.
 */
@RestController
@RequestMapping("/internal/v1/operations/{operationId}")
class OperationsApi(private val service: OrderService) {
    private val log = LoggerFactory.getLogger(javaClass)

    /** Whether Asignaciones may send this order now. The run comes exactly once in the query. */
    @GetMapping("/eligibility")
    fun eligibility(@PathVariable("operationId") operationId: String, request: HttpServletRequest): ResponseEntity<String> {
        val run = request.getParameterValues("runId")?.singleOrNull()?.let(OrderRoutes::identifier)
            ?: return OrderRoutes.failure(400, "invalid_request")
        val known = OrderRoutes.identifier(operationId) ?: return OrderRoutes.failure(404, "not_found")
        return OrderRoutes.reply(service.eligibility(run, known))
    }

    @PostMapping("/results")
    fun results(@PathVariable("operationId") operationId: String, request: HttpServletRequest): ResponseEntity<String> {
        if (!OrderRoutes.isJson(request.contentType)) return OrderRoutes.failure(415, "unsupported_media_type")
        val bytes = OrderRoutes.body(request) ?: return OrderRoutes.failure(413, "payload_too_large")
        val fields = OrderRoutes.fields(bytes) ?: return OrderRoutes.failure(400, "malformed_body")
        val known = OrderRoutes.identifier(operationId) ?: return OrderRoutes.failure(404, "not_found")
        return OrderRoutes.reply(service.result(known, fields))
    }

    // The detail of a storage failure can quote data, so it is logged by type only.
    @ExceptionHandler(DataAccessException::class, TransactionException::class)
    fun storage(error: RuntimeException): ResponseEntity<String> {
        log.error("Order storage failed: {}", error.javaClass.simpleName)
        return OrderRoutes.failure(503, "storage_unavailable")
    }
}
