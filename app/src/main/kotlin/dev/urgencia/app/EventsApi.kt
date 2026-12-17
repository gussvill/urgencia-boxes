package dev.urgencia.app

import jakarta.servlet.http.HttpServletRequest
import org.springframework.beans.factory.ObjectProvider
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

/** The run a request acts on: the active run of its authenticated session. */
fun interface RunScope {
    fun runOf(request: HttpServletRequest): String?
}

@RestController
@RequestMapping("/api/v1")
class EventsApi(private val processor: EventProcessor, private val scopes: ObjectProvider<RunScope>) {
    @PostMapping("/events")
    fun record(request: HttpServletRequest): ResponseEntity<String> = failure(501, "not_implemented")

    @GetMapping("/history")
    fun history(request: HttpServletRequest): ResponseEntity<Any> =
        ResponseEntity.status(501).contentType(MediaType.APPLICATION_JSON).body(mapOf("code" to "not_implemented"))

    fun storage(error: RuntimeException): ResponseEntity<String> = failure(500, "not_implemented")

    private fun failure(status: Int, code: String): ResponseEntity<String> =
        ResponseEntity.status(status).contentType(MediaType.APPLICATION_JSON).body("""{"code":"$code"}""")
}
