package dev.urgencia.assignments

import jakarta.servlet.http.HttpServletRequest
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.ObjectProvider
import org.springframework.dao.DataAccessException
import org.springframework.http.CacheControl
import org.springframework.http.InvalidMediaTypeException
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.transaction.TransactionException
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

/**
 * The private routes of the orders. Only Urgencia calls them, with the credential of this service, which the filter
 * checks before any of them. The answers carry codes and never the text of a failure.
 */
@RestController
@RequestMapping("/internal/v1")
class AssignmentsApi(private val services: ObjectProvider<Assignments>) {
    /** A request that ends here with its answer. */
    private class Refusal(val status: Int, val code: String) : RuntimeException(code, null, false, false)

    @PostMapping("/assignments")
    fun request(request: HttpServletRequest): ResponseEntity<Any> = answer {
        val fields = body(request, setOf("runId", "visitId", "operationId", "patientId"))
        val key = request.getHeaders("Idempotency-Key").toList().singleOrNull() ?: throw Refusal(400, "idempotency_key_required")
        val identity = Identity(fields.id("runId"), fields.id("operationId"), fields.id("visitId"), fields.id("patientId"))
        if (key != identity.operationId) throw invalid()
        when (val admission = service().admit(identity)) {
            is Admitted -> reply(202, document(admission.operation))
            is Conflict -> throw Refusal(409, admission.code)
            Unverified -> throw Refusal(503, "urgency_unavailable")
        }
    }

    @GetMapping("/assignments/{operationId}")
    fun state(
        @PathVariable("operationId") operationId: String,
        @RequestParam("runId", required = false) runId: String?,
    ): ResponseEntity<Any> = answer {
        val run = identifier(runId) ?: throw Refusal(400, "invalid_request")
        val operation = identifier(operationId) ?: throw Refusal(400, "invalid_request")
        reply(200, document(service().find(Key(run, operation)) ?: throw missing()))
    }

    @PostMapping("/assignments/{operationId}/reconcile")
    fun reconcile(@PathVariable("operationId") operationId: String, request: HttpServletRequest): ResponseEntity<Any> = answer {
        val run = body(request, setOf("runId")).id("runId")
        val operation = identifier(operationId) ?: throw invalid()
        when (val result = service().reconcile(Key(run, operation))) {
            is Reconciled -> reply(200, document(result.operation).apply { if (result.probed) put("probePerformed", true) })
            is TooSoon -> reply(409, mapOf("code" to "probe_not_due", "retryAfterSeconds" to result.seconds))
            ProbeLost -> reply(503, mapOf("code" to "probe_failed", "probePerformed" to true, "operationId" to operation))
            Missing -> throw missing()
            ProbeRunning -> throw Refusal(409, "probe_in_progress")
            NoReading -> throw Refusal(503, "beds_unavailable")
            CircuitOpen -> throw Refusal(409, "circuit_open")
        }
    }

    @PostMapping("/assignments/{operationId}/release")
    fun release(@PathVariable("operationId") operationId: String, request: HttpServletRequest): ResponseEntity<Any> = answer {
        val fields = body(request, setOf("runId", "visitId", "box"))
        val key = Key(fields.id("runId"), identifier(operationId) ?: throw invalid())
        when (service().release(key, fields.id("visitId"), box(fields["box"]) ?: throw invalid())) {
            Command.DONE -> ResponseEntity.noContent().build()
            Command.REFUSED -> throw Refusal(409, "not_holder")
            Command.UNAVAILABLE -> throw Refusal(503, "beds_unavailable")
            null -> throw missing()
        }
    }

    @PostMapping("/simulation")
    fun simulation(request: HttpServletRequest): ResponseEntity<Any> = answer {
        val fields = body(request, setOf("runId", "mode", "operationId"))
        val run = fields.id("runId")
        if (fields["mode"] == "sealed_absent") {
            fields.id("operationId")
            // The contract has this mode for a bed system that can close a key for good. This one cannot.
            throw Refusal(409, "closure_unavailable")
        }
        val mode = Mode.entries.find { it.wire == fields["mode"] } ?: throw invalid()
        if ("operationId" in fields) throw invalid()
        when (service().simulate(run, mode)) {
            Command.DONE -> reply(200, mapOf("mode" to mode.wire))
            Command.REFUSED -> throw Refusal(409, "simulation_refused")
            Command.UNAVAILABLE -> throw Refusal(503, "beds_unavailable")
        }
    }

    /** The database does not answer, or another transaction keeps the run too long. */
    @ExceptionHandler(DataAccessException::class, TransactionException::class)
    fun storage(failure: Exception): ResponseEntity<Any> {
        log.warn("storage_unavailable {}", failure.javaClass.simpleName)
        return reply(503, mapOf("code" to "storage_unavailable"))
    }

    private fun service(): Assignments = services.getIfAvailable() ?: throw Refusal(503, "service_unavailable")

    private fun body(request: HttpServletRequest, names: Set<String>): Map<*, *> {
        if (!isJson(request.contentType)) throw Refusal(415, "unsupported_media_type")
        val bytes = request.inputStream.readNBytes(LARGEST_BODY + 1)
        if (bytes.size > LARGEST_BODY) throw Refusal(413, "payload_too_large")
        val fields = JsonText.read(bytes) as? Map<*, *> ?: throw Refusal(400, "malformed_body")
        if (!names.containsAll(fields.keys)) throw invalid()
        return fields
    }

    private fun isJson(type: String?): Boolean = try {
        type != null && MediaType.parseMediaType(type).let { it.type == "application" && it.subtype == "json" }
    } catch (_: InvalidMediaTypeException) {
        false
    }

    private fun Map<*, *>.id(name: String): String = identifier(this[name]) ?: throw invalid()

    private fun document(operation: Operation): LinkedHashMap<String, Any?> =
        LinkedHashMap<String, Any?>().apply { put("operationId", operation.identity.operationId); putAll(operation.state()) }

    private fun invalid() = Refusal(422, "invalid_request")

    private fun missing() = Refusal(404, "not_found")

    private fun answer(work: () -> ResponseEntity<Any>): ResponseEntity<Any> = try {
        work()
    } catch (refusal: Refusal) {
        reply(refusal.status, mapOf("code" to refusal.code))
    }

    private fun reply(status: Int, body: Any): ResponseEntity<Any> =
        ResponseEntity.status(status).contentType(MediaType.APPLICATION_JSON).cacheControl(CacheControl.noStore()).body(body)

    private companion object {
        const val LARGEST_BODY = 16 * 1024
        val log: Logger = LoggerFactory.getLogger(AssignmentsApi::class.java)
    }
}
