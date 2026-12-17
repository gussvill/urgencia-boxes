package dev.urgencia.app

import jakarta.servlet.http.HttpServletRequest
import org.springframework.beans.factory.ObjectProvider
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

/** The queue and the alerts of the run of the session, and the advance of its clock. */
@RestController
@RequestMapping("/api/v1")
class QueueApi(private val service: QueueService, private val scopes: ObjectProvider<RunScope>) {
    @GetMapping("/queue")
    fun queue(request: HttpServletRequest): ResponseEntity<Any> = ResponseEntity.status(501).build()

    @GetMapping("/alerts")
    fun alerts(request: HttpServletRequest): ResponseEntity<Any> = ResponseEntity.status(501).build()

    @PostMapping("/clock/advance")
    fun advance(request: HttpServletRequest): ResponseEntity<String> = ResponseEntity.status(501).build()
}
