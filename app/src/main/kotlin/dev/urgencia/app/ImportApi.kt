package dev.urgencia.app

import jakarta.servlet.http.HttpServletRequest
import org.springframework.beans.factory.ObjectProvider
import org.springframework.http.ResponseEntity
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
    @PostMapping("/imports")
    fun import(request: HttpServletRequest): ResponseEntity<String> = ResponseEntity.status(501).build()

    @GetMapping("/runs/{runId}/evidence")
    fun evidence(@PathVariable runId: String, request: HttpServletRequest): ResponseEntity<String> =
        ResponseEntity.status(501).build()
}
