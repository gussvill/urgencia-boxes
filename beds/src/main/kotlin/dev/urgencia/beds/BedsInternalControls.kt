package dev.urgencia.beds

import jakarta.servlet.http.HttpServletRequest
import java.nio.charset.StandardCharsets
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.http.HttpHeaders
import org.springframework.http.InvalidMediaTypeException
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

/**
 * Private extensions of the simulator (`/internal/v1`): they steer the mode of a turn and reserve, recover and
 * release boxes by operation key. They exist only in the shared profile, behind the service credential, and every
 * call names the turn it acts on. In any other profile the routes are not registered, and the credential filter
 * that closes the private prefix answers every method and media type with the same 403.
 */
@RestController
@RequestMapping("/internal/v1")
@ConditionalOnProperty(name = ["beds.scope"], havingValue = "shared")
class BedsInternalControls(
    private val availability: BedsAvailability,
    private val simulator: BedSimulator,
) {
    private class Gate(val run: String?, val fields: Map<String, Any?>?, val denied: ResponseEntity<Any>?)

    @PostMapping("/simulation")
    fun simulate(@RequestHeader headers: HttpHeaders, request: HttpServletRequest): ResponseEntity<Any> =
        guarded(headers, request) { run, fields ->
            val name = fields["mode"] as? String
            val mode = name?.let { SimulationMode.parse(it) }
            when {
                // The simulator cannot certify the absence of a key, so it never closes one.
                name == SEALED_ABSENT && fields.keys == SIMULATION_FIELDS && fields.identifier("operationId") != null ->
                    ResponseEntity.status(409).body(JsonBody.error("closure_unavailable"))
                mode == null || fields.keys != setOf("mode") -> invalid()
                else -> {
                    simulator.configure(run, mode)
                    ResponseEntity.ok(mapOf("mode" to mode.wire))
                }
            }
        }

    @PostMapping("/reservations")
    fun reserve(
        @RequestHeader headers: HttpHeaders,
        @RequestHeader("Idempotency-Key", required = false) idempotencyKey: String?,
        request: HttpServletRequest,
    ): ResponseEntity<Any> = guarded(headers, request) { run, fields ->
        val visit = fields.identifier("visitId")
        val key = fields.identifier("operationId")
        val patient = fields.identifier("patientId")
        if (fields.keys != RESERVATION_FIELDS || visit == null || key == null || patient == null || idempotencyKey != key) {
            return@guarded invalid()
        }
        when (val result = simulator.assign(run, patient, key, visit)) {
            is Assignment.Assigned -> ResponseEntity.ok(mapOf("operationId" to key, "box" to result.box))
            Assignment.Unavailable -> temporaryFailure()
            Assignment.NoCapacity -> ResponseEntity.ok(mapOf("operationId" to key, "resolution" to "no_capacity"))
            is Assignment.Conflict -> ResponseEntity.status(409).body(JsonBody.error(result.reason))
        }
    }

    @GetMapping("/reservations/{operationId}")
    fun find(
        @RequestHeader headers: HttpHeaders,
        @PathVariable("operationId") operationId: String,
        @RequestParam("runId", required = false) runId: String?,
    ): ResponseEntity<Any> {
        if (!availability.hasCredential(headers)) return forbidden()
        if (runId == null || !IDENTIFIER.matches(runId)) return invalid()
        return storeGuard {
            if (!availability.authorizes(headers, runId)) return@storeGuard forbidden()
            if (!IDENTIFIER.matches(operationId)) return@storeGuard invalid()
            if (simulator.mode(runId) == SimulationMode.OFFLINE) return@storeGuard temporaryFailure()
            val held = simulator.find(runId, operationId)
                ?: return@storeGuard ResponseEntity.status(404).body(JsonBody.error("reservation_not_found"))
            ResponseEntity.ok(mapOf("operationId" to operationId, "box" to held.box))
        }
    }

    @PostMapping("/reservations/{operationId}/release")
    fun release(
        @RequestHeader headers: HttpHeaders,
        @PathVariable("operationId") operationId: String,
        request: HttpServletRequest,
    ): ResponseEntity<Any> = guarded(headers, request) { run, fields ->
        val visit = fields.identifier("visitId")
        val box = fields.text("box")
        if (fields.keys != RELEASE_FIELDS || visit == null || box == null || !IDENTIFIER.matches(operationId)) {
            return@guarded invalid()
        }
        when (simulator.release(run, operationId, visit, box)) {
            Release.RELEASED -> ResponseEntity.noContent().build()
            Release.UNKNOWN_KEY -> ResponseEntity.status(404).body(JsonBody.error("reservation_not_found"))
            Release.NOT_HOLDER -> ResponseEntity.status(409).body(JsonBody.error("not_holder"))
            Release.UNAVAILABLE -> temporaryFailure()
        }
    }

    /**
     * Runs [action] for a request that carries the service credential, a JSON content type and a well-formed JSON
     * object whose `runId` is a turn served here. The credential is checked first, so that an unauthorized caller
     * learns nothing from the media type, and a content type that cannot even be read is a wrong media type like
     * any other; then the media type, before the body is read (the body is not read before the credential: it is
     * taken from the request here and not resolved by the framework ahead of the method); the turn comes before its
     * fields. An outage of the store of the turn, or of the list of its session turns, is a 503 like any other
     * simulated outage.
     */
    private fun guarded(
        headers: HttpHeaders,
        request: HttpServletRequest,
        action: (String, Map<String, Any?>) -> ResponseEntity<Any>,
    ): ResponseEntity<Any> = storeGuard {
        val gate = gate(headers, request)
        gate.denied ?: action(gate.run!!, gate.fields!!)
    }

    private fun gate(headers: HttpHeaders, request: HttpServletRequest): Gate {
        if (!availability.hasCredential(headers)) return Gate(null, null, forbidden())
        val type = jsonType(headers)
            ?: return Gate(null, null, ResponseEntity.status(415).body(JsonBody.error("unsupported_media_type")))
        val fields = JsonBody.parseObject(String(request.inputStream.readAllBytes(), type.charset ?: StandardCharsets.UTF_8))
            ?: return Gate(null, null, ResponseEntity.status(400).body(JsonBody.error("malformed_request")))
        val run = fields.identifier("runId") ?: return Gate(null, null, invalid())
        if (!availability.authorizes(headers, run)) return Gate(null, null, forbidden())
        return Gate(run, fields - "runId", null)
    }

    /** The content type when it is `application/json`; null when it is anything else, unreadable ones included. */
    private fun jsonType(headers: HttpHeaders): MediaType? = try {
        headers.contentType?.takeIf { it.type == "application" && it.subtype == "json" }
    } catch (e: InvalidMediaTypeException) {
        null
    }

    private fun storeGuard(action: () -> ResponseEntity<Any>): ResponseEntity<Any> = try {
        action()
    } catch (e: StoreUnavailableException) {
        log.warn("{} ({})", e.message, e.cause?.javaClass?.simpleName)
        temporaryFailure()
    }

    private fun forbidden(): ResponseEntity<Any> = ResponseEntity.status(403).body(JsonBody.error("forbidden"))

    private fun invalid(): ResponseEntity<Any> = ResponseEntity.status(422).body(JsonBody.error("invalid_request"))

    private fun temporaryFailure(): ResponseEntity<Any> = ResponseEntity.status(503).body(JsonBody.error("temporary_failure"))

    private companion object {
        const val SEALED_ABSENT = "sealed_absent"
        val SIMULATION_FIELDS = setOf("mode", "operationId")
        val RESERVATION_FIELDS = setOf("visitId", "operationId", "patientId")
        val RELEASE_FIELDS = setOf("visitId", "box")
        val log: Logger = LoggerFactory.getLogger(BedsInternalControls::class.java)
    }
}
