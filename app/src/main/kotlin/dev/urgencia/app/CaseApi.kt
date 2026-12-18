package dev.urgencia.app

import jakarta.servlet.http.HttpServletRequest
import org.slf4j.LoggerFactory
import org.springframework.dao.DataAccessException
import org.springframework.http.ResponseEntity
import org.springframework.transaction.TransactionException
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

/**
 * The route of the explicit cases. The checks run in the order the contract lists them: session, media type, key, size,
 * body, shape, case. The guards of the public boundary check origin, token and quotas before it, and a session that
 * used its runs gets the refusal of the session layer.
 */
@RestController
@RequestMapping("/api/v1")
class CaseApi(private val service: CaseService, private val scope: RunScope) {
    private val log = LoggerFactory.getLogger(javaClass)

    @PostMapping("/cases/{caseId}")
    fun start(@PathVariable("caseId") caseId: String, request: HttpServletRequest): ResponseEntity<String> {
        val session = scope.sessionOf(request) ?: return OrderRoutes.failure(401, "session_required")
        if (!OrderRoutes.isJson(request.contentType)) return OrderRoutes.failure(415, "unsupported_media_type")
        val key = OrderRoutes.key(request) ?: return OrderRoutes.failure(400, "idempotency_key_required")
        val bytes = OrderRoutes.body(request) ?: return OrderRoutes.failure(413, "payload_too_large")
        val fields = OrderRoutes.fields(bytes) ?: return OrderRoutes.failure(400, "malformed_body")
        if (fields.isNotEmpty()) return OrderRoutes.failure(422, "invalid_request")
        return OrderRoutes.reply(service.run(session, key, caseId))
    }

    // The detail of a storage failure can quote data, so it is logged by type only.
    @ExceptionHandler(DataAccessException::class, TransactionException::class)
    fun storage(error: RuntimeException): ResponseEntity<String> {
        log.error("Case storage failed: {}", error.javaClass.simpleName)
        return OrderRoutes.failure(503, "storage_unavailable")
    }
}
