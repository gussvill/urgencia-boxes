package dev.urgencia.app

import org.slf4j.LoggerFactory
import org.springframework.dao.DataAccessException
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.http.converter.HttpMessageNotReadableException
import org.springframework.transaction.TransactionException
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.RestControllerAdvice

/** Clients get a code only. Any failure not listed here ends in [ErrorResponses] with the same shape. */
@RestControllerAdvice
class ApiErrors {
    private val log = LoggerFactory.getLogger(javaClass)

    @ExceptionHandler
    fun rejected(failure: ApiFailure): ResponseEntity<Map<String, String>> {
        val response = ResponseEntity.status(failure.status).contentType(MediaType.APPLICATION_JSON)
        failure.retryAfter?.let { response.header("Retry-After", it.seconds.toString()) }
        return response.body(mapOf("code" to failure.code))
    }

    // Handled here because the default handler logs the parser message, which can quote the input.
    @ExceptionHandler(HttpMessageNotReadableException::class)
    fun unreadable(): ResponseEntity<Map<String, String>> = rejected(ApiFailure(400, "malformed_body"))

    @ExceptionHandler(DataAccessException::class, TransactionException::class)
    fun storage(failure: RuntimeException): ResponseEntity<Map<String, String>> {
        log.error("Session storage failed", failure)
        return rejected(ApiFailure(503, "storage_unavailable"))
    }
}
